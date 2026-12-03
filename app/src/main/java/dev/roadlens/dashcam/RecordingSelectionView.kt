package dev.roadlens.dashcam

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import kotlin.math.roundToInt

class RecordingSelectionView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RecyclerView(context, attrs, defStyleAttr) {
    var onDragRange: ((IntRange) -> Unit)? = null
    var rangeSelectionEnabled = false
    private var pointerDown = false
    private var dragging = false
    private var canceledChildTouch = false
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downPosition = NO_POSITION
    private var lastPosition = NO_POSITION
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density

    private val edgeScroll = object : Runnable {
        override fun run() {
            if (!dragging || !canceledChildTouch || height <= 0) return
            val edge = minOf(48f * density, height / 3f)
            val strength = when {
                lastY < edge -> (lastY - edge) / edge
                lastY > height - edge -> (lastY - (height - edge)) / edge
                else -> return
            }.coerceIn(-1f, 1f)
            val delta = (strength * 16 * density).roundToInt()
            if (delta == 0 || !canScrollVertically(delta)) return
            scrollBy(0, delta)
            extendRange(lastX, lastY.coerceIn(0f, height - 1f))
            postOnAnimation(this)
        }
    }

    fun beginDragSelection() {
        if (!pointerDown || dragging || downPosition == NO_POSITION) return
        dragging = true
        lastPosition = downPosition
        stopScroll()
        parent?.requestDisallowInterceptTouchEvent(true)
        onDragRange?.invoke(downPosition..downPosition)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            finishDrag()
            pointerDown = true
            downX = event.x
            downY = event.y
            downPosition = positionAt(downX, downY)
        } else if (action == MotionEvent.ACTION_MOVE && rangeSelectionEnabled &&
            maxOf(abs(event.x - downX), abs(event.y - downY)) > touchSlop
        ) {
            beginDragSelection()
        }
        if (!dragging) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL ||
                action == MotionEvent.ACTION_POINTER_DOWN
            ) pointerDown = false
            return super.dispatchTouchEvent(event)
        }
        if (!canceledChildTouch) {
            // Cancel the original card press before consuming the rest of the drag.
            val cancel = MotionEvent.obtain(event)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            canceledChildTouch = true
        }
        when (action) {
            MotionEvent.ACTION_MOVE -> {
                extendRange(event.x, event.y)
                removeCallbacks(edgeScroll)
                postOnAnimation(edgeScroll)
            }
            MotionEvent.ACTION_UP -> {
                extendRange(event.x, event.y)
                finishDrag()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> finishDrag()
        }
        return true
    }

    private fun extendRange(x: Float, y: Float) {
        lastX = x
        lastY = y
        val position = positionAt(x, y)
        if (position == NO_POSITION || position == lastPosition) return
        onDragRange?.invoke(minOf(lastPosition, position)..maxOf(lastPosition, position))
        lastPosition = position
    }

    private fun positionAt(x: Float, y: Float): Int =
        findChildViewUnder(x, y)?.let(::getChildAdapterPosition) ?: NO_POSITION

    private fun finishDrag() {
        removeCallbacks(edgeScroll)
        if (dragging) parent?.requestDisallowInterceptTouchEvent(false)
        pointerDown = false
        dragging = false
        canceledChildTouch = false
    }

    override fun onDetachedFromWindow() {
        finishDrag()
        super.onDetachedFromWindow()
    }
}
