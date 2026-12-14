package com.example.lab5

import android.content.Context
import android.opengl.GLSurfaceView

/* Canvas implementation */

class MyGLSurfaceView @JvmOverloads constructor(
    context: Context,
    onEdgeHit: ((impactIntensity: Float) -> Unit)? = null,
    onBallPositionChanged: ((centerXPx: Float, centerYPx: Float, radiusPx: Float) -> Unit)? = null,
) : GLSurfaceView(context) {
    private val renderer = MyRenderer(context.applicationContext, onEdgeHit, onBallPositionChanged)

    init {
        // Setting the renderer (painter) in the body of the base constructor
        setRenderer(renderer)
    }

    fun updateTilt(tiltX: Float, tiltY: Float) {
        renderer.setTiltInput(tiltX, tiltY)
    }
}