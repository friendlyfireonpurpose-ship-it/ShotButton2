package com.example.shotbutton

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.ImageView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.hypot

/**
 * 画面上にフローティングボタンを出し、タップで端末標準のスクリーンショットを撮るサービス。
 *
 * - タップ      : スクリーンショット
 * - ドラッグ    : ボタンを移動（位置は記憶）
 * - 長押し      : 撮影方式の切り替え
 *                 標準方式  = performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
 *                 API方式   = takeScreenshot() で撮って Pictures/Screenshots に保存（Android 11以上）
 */
class ShotService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("shotbutton", MODE_PRIVATE) }

    private lateinit var wm: WindowManager
    private lateinit var params: WindowManager.LayoutParams
    private var button: ImageView? = null
    private var busy = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        addButton()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val b = button ?: return
        clamp()
        wm.updateViewLayout(b, params)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        removeButton()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        removeButton()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- ボタン

    @SuppressLint("ClickableViewAccessibility")
    private fun addButton() {
        if (button != null) return
        val size = dp(56)
        val v = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_menu_camera)
            setColorFilter(Color.WHITE)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xAA202020.toInt())
                setStroke(dp(2), 0xCCFFFFFF.toInt())
            }
            contentDescription = "スクリーンショット"
        }
        val dm = resources.displayMetrics
        params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", dm.widthPixels - size - dp(8))
            y = prefs.getInt("y", dm.heightPixels / 2)
        }
        clamp()
        v.setOnTouchListener(touch)
        wm.addView(v, params)
        button = v
    }

    private fun removeButton() {
        handler.removeCallbacksAndMessages(null)
        button?.let {
            try {
                wm.removeView(it)
            } catch (_: Exception) {
            }
        }
        button = null
        busy = false
    }

    /** 画面外に出ないように位置を補正する。 */
    private fun clamp() {
        val dm = resources.displayMetrics
        params.x = params.x.coerceIn(0, (dm.widthPixels - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (dm.heightPixels - params.height).coerceAtLeast(0))
    }

    private val touch = object : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var slop = 0
        private var moved = false
        private var longPressed = false
        private val longPress = Runnable {
            longPressed = true
            toggleMode()
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = params.x
                    startY = params.y
                    slop = ViewConfiguration.get(this@ShotService).scaledTouchSlop
                    moved = false
                    longPressed = false
                    handler.postDelayed(longPress, 700)
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!moved && hypot(dx, dy) > slop) {
                        moved = true
                        handler.removeCallbacks(longPress)
                    }
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        clamp()
                        wm.updateViewLayout(v, params)
                    }
                }

                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    if (moved) {
                        prefs.edit().putInt("x", params.x).putInt("y", params.y).apply()
                    } else if (!longPressed) {
                        shoot()
                    }
                }

                MotionEvent.ACTION_CANCEL -> handler.removeCallbacks(longPress)
            }
            return true
        }
    }

    // ---------------------------------------------------------------- 撮影

    private fun shoot() {
        if (busy) return
        busy = true
        // ボタンが写り込まないよう、一瞬だけ非表示にしてから撮る
        button?.visibility = View.INVISIBLE
        handler.postDelayed({ capture() }, 250)
    }

    private fun capture() {
        if (!prefs.getBoolean("fallback", false)) {
            if (performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)) {
                handler.postDelayed({ finishShot() }, 1200)
                return
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            captureByApi()
        } else {
            toast("この端末では撮影できませんでした")
            finishShot()
        }
    }

    @TargetApi(30)
    private fun captureByApi() {
        takeScreenshot(Display.DEFAULT_DISPLAY, bg, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                try {
                    val buffer = result.hardwareBuffer
                    val hw = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                    val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    buffer.close()
                    if (bmp != null && save(bmp)) {
                        toast("スクリーンショットを保存しました")
                    } else {
                        toast("保存に失敗しました")
                    }
                } catch (t: Throwable) {
                    toast("保存に失敗しました: ${t.message}")
                } finally {
                    handler.post { finishShot() }
                }
            }

            override fun onFailure(errorCode: Int) {
                toast("撮影に失敗しました (code $errorCode)")
                handler.post { finishShot() }
            }
        })
    }

    /** Pictures/Screenshots/ に PNG で保存する（Android 10以上、権限不要）。 */
    private fun save(bmp: Bitmap): Boolean {
        val name = "Screenshot_" +
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".png"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/Screenshots"
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false
        return try {
            contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            true
        } catch (t: Throwable) {
            contentResolver.delete(uri, null, null)
            false
        }
    }

    private fun finishShot() {
        busy = false
        button?.visibility = View.VISIBLE
    }

    private fun toggleMode() {
        val fallback = !prefs.getBoolean("fallback", false)
        prefs.edit().putBoolean("fallback", fallback).apply()
        toast(if (fallback) "方式: takeScreenshot()（アプリが保存）" else "方式: 標準スクショ")
    }

    // ---------------------------------------------------------------- 補助

    private fun toast(msg: String) {
        handler.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
