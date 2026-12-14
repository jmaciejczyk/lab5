package com.example.lab5

import android.content.Context
import android.opengl.GLSurfaceView
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent

/* Canvas implementation with tap-to-spawn and long-press-to-clear gestures */

class MyGLSurfaceView @JvmOverloads constructor(
    context: Context,
    onEdgeHit: ((impactIntensity: Float) -> Unit)? = null,
    onBallsPositionsChanged: ((centersPx: FloatArray, radiusPx: Float) -> Unit)? = null,
    onPitchFull: (() -> Unit)? = null,
) : GLSurfaceView(context) {
    private val renderer = MyRenderer(
        context = context.applicationContext,
        onEdgeHit = onEdgeHit,
        onBallsPositionsChanged = onBallsPositionsChanged,
        onPitchFull = onPitchFull,
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val tapX = e.x
                val tapY = e.y
                queueEvent { renderer.tryAddBallAtPixel(tapX, tapY) }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                queueEvent { renderer.resetToSingleBall() }
            }
        },
    ).apply {
        setIsLongpressEnabled(true)
    }

    init {
        // Ensure full color + 16-bit depth buffer for 3D sphere rendering
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        setRenderer(renderer)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = gestureDetector.onTouchEvent(event)
        if (handled && event.actionMasked == MotionEvent.ACTION_UP) {
            performClick()
        }
        return handled || super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    fun updateTilt(tiltX: Float, tiltY: Float) {
        renderer.setTiltInput(tiltX, tiltY)
    }
}
