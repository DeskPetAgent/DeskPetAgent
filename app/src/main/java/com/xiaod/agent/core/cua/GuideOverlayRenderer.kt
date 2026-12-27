package com.xiaod.agent.core.cua

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * 屏上落点高亮覆盖层。
 *
 * 强约束：
 * - **必须**直接使用 `AccessibilityService` 自身 Context 获取 `WindowManager`
 *   （`applicationContext` 不携带无障碍窗口 token，添加 `TYPE_ACCESSIBILITY_OVERLAY` 会抛 BadTokenException）；
 * - 只允许使用 [WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY] +
 *   [WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE] + [WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE] +
 *   [WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN]；
 * - **全仓绝对禁止任何 SYSTEM_ALERT_WINDOW / TYPE_APPLICATION_OVERLAY 引用**；
 * - [clearImmediately] 线程安全且幂等，统一在主线程执行 `removeViewImmediate`，杜绝跨线程异常与 WindowLeaked。
 */
class GuideOverlayRenderer(
    private val serviceContext: Context,
    private val highlightDurationMs: Long = DEFAULT_HIGHLIGHT_MS,
) : CuaGuideRenderer {
    private val windowManager = serviceContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var attachedView: View? = null
    private var pendingRemove: Runnable? = null
    /** F6-1：高亮展示序号；clearImmediately 递增使队列中尚未执行的旧 addView 直接作废。 */
    private var showSeq: Long = 0L

    override fun showHighlight(bounds: IntBounds, label: String) {
        if (bounds.isEmpty) return
        val mySeq = synchronized(lock) { ++showSeq }
        runOnMain {
            synchronized(lock) {
                // F6-1：排队期间若已被 clearImmediately/新的 showHighlight 取代，直接丢弃，不再把圆环加回屏幕。
                if (mySeq != showSeq) return@runOnMain
                detachOnMainLocked()
                val density = serviceContext.resources.displayMetrics.density
                val container = FrameLayout(serviceContext)
                val ring = HighlightView(serviceContext, bounds)
                container.addView(
                    ring,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
                val tag = TextView(serviceContext).apply {
                    text = label
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    setBackgroundColor(Color.argb(216, 20, 20, 20))
                    val padH = (8 * density).toInt()
                    val padV = (4 * density).toInt()
                    setPadding(padH, padV, padH, padV)
                }
                container.addView(
                    tag,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        leftMargin = bounds.left.coerceAtLeast((8 * density).toInt())
                        topMargin = (bounds.top - (28 * density).toInt()).coerceAtLeast((8 * density).toInt())
                    },
                )
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                )
                val added = runCatching { windowManager.addView(container, params) }.isSuccess
                if (!added) return@runOnMain
                attachedView = container
                val remove = Runnable { clearImmediately() }
                pendingRemove = remove
                mainHandler.postDelayed(remove, highlightDurationMs)
            }
        }
    }

    override fun clearImmediately() {
        val viewToRemove: View?
        synchronized(lock) {
            showSeq += 1L
            pendingRemove?.let { mainHandler.removeCallbacks(it) }
            pendingRemove = null
            viewToRemove = attachedView
            attachedView = null
        }
        if (viewToRemove != null) {
            runOnMain {
                runCatching { windowManager.removeViewImmediate(viewToRemove) }
            }
        }
    }

    private fun detachOnMainLocked() {
        pendingRemove?.let { mainHandler.removeCallbacks(it) }
        pendingRemove = null
        val view = attachedView ?: return
        attachedView = null
        runCatching { windowManager.removeViewImmediate(view) }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    /** 高对比黑白双描边落点框（深色外晕 + 纯白内框），浅色与暗色第三方 App 上均清晰可辨。 */
    private class HighlightView(context: Context, private val bounds: IntBounds) : View(context) {
        private val density = resources.displayMetrics.density
        private val cornerRadius = 8f * density
        private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.5f * density
            color = Color.argb(204, 18, 18, 18)
        }
        private val innerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.0f * density
            color = Color.WHITE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val l = bounds.left.toFloat()
            val t = bounds.top.toFloat()
            val r = bounds.right.toFloat()
            val b = bounds.bottom.toFloat()
            canvas.drawRoundRect(l, t, r, b, cornerRadius, cornerRadius, outerHaloPaint)
            canvas.drawRoundRect(l, t, r, b, cornerRadius, cornerRadius, innerStrokePaint)
        }
    }

    companion object {
        const val DEFAULT_HIGHLIGHT_MS = 400L
    }
}
