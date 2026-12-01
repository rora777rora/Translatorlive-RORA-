package com.example.traductor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView

class Overlay(private val context: Context) {

    private val main = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(WindowManager::class.java)
    private var view: TextView? = null

    @SuppressLint("ClickableViewAccessibility")
    fun create(initial: String) {
        val tv = TextView(context).apply {
            text = initial
            textSize = 18f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.argb(190, 0, 0, 0))
            setPadding(28, 20, 28, 20)
            ellipsize = TextUtils.TruncateAt.END
        }
        val screenW = context.resources.displayMetrics.widthPixels
        val screenH = context.resources.displayMetrics.heightPixels
        tv.maxLines = ((screenH / 4 - 40) / tv.lineHeight).coerceAtLeast(1)
        val width = (screenW * 0.92f).toInt()
        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - width) / 2
            y = (screenH * 0.6f).toInt()
        }
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        tv.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = e.rawX
                    touchY = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (e.rawX - touchX).toInt()
                    params.y = startY + (e.rawY - touchY).toInt()
                    wm.updateViewLayout(tv, params)
                }
            }
            true
        }
        wm.addView(tv, params)
        view = tv
    }

    fun show(text: String) {
        main.post { view?.text = text }
    }

    fun remove() {
        view?.let {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
        view = null
    }
}
