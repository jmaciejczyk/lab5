package com.example.lab5

import android.opengl.GLSurfaceView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/* Implementation of a renderer - a painter on a canvas */

class MyRenderer : GLSurfaceView.Renderer {
    companion object {
        private const val CIRCLE_SEGMENTS = 64
        private const val BALL_RADIUS_RATIO = 0.10f // 10% of the longer screen edge
        private const val SPEED_SCREEN_WIDTHS_PER_SEC = 0.40f
        private const val MAX_DELTA_TIME_SEC = 0.05f
    }

    private val circleVertexCount = CIRCLE_SEGMENTS + 2 // center + perimeter + closing vertex
    private val circleVerticesBuffer: FloatBuffer

    private var halfWidth = 1.0f
    private var halfHeight = 1.0f
    private var ballRadius = 0.2f

    // Ball starts at screen center (0, 0) moving right (+1)
    private var ballX = 0.0f
    private var ballY = 0.0f
    private var velocityDirection = 1.0f
    private var speed = 1.0f

    private var lastFrameTimeNs = 0L

    init {
        circleVerticesBuffer = createUnitCircleBuffer()
    }

    private fun createUnitCircleBuffer(): FloatBuffer {
        // 3 coordinates (x, y, z) per vertex, 4 bytes per float
        val buffer = ByteBuffer.allocateDirect(circleVertexCount * 3 * 4)
        buffer.order(ByteOrder.nativeOrder())
        val floatBuffer = buffer.asFloatBuffer()

        // Center of the circle
        floatBuffer.put(0.0f)
        floatBuffer.put(0.0f)
        floatBuffer.put(0.0f)

        // Perimeter vertices for GL_TRIANGLE_FAN
        for (i in 0..CIRCLE_SEGMENTS) {
            val angle = (2.0 * PI * i) / CIRCLE_SEGMENTS
            floatBuffer.put(cos(angle).toFloat())
            floatBuffer.put(sin(angle).toFloat())
            floatBuffer.put(0.0f)
        }

        floatBuffer.position(0)
        return floatBuffer
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // Green background
        gl?.glClearColor(0.0f, 0.7f, 0.0f, 1.0f)
        lastFrameTimeNs = 0L
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        if (gl == null || width <= 0 || height <= 0) return

        gl.glViewport(0, 0, width, height)

        // Use orthographic projection scaled by aspect ratio so 1 unit in X == 1 unit in Y
        val aspectRatio = width.toFloat() / height.toFloat()
        halfWidth = aspectRatio
        halfHeight = 1.0f

        gl.glMatrixMode(GL10.GL_PROJECTION)
        gl.glLoadIdentity()
        gl.glOrthof(-halfWidth, halfWidth, -halfHeight, halfHeight, -1.0f, 1.0f)

        gl.glMatrixMode(GL10.GL_MODELVIEW)
        gl.glLoadIdentity()

        val worldWidth = 2.0f * halfWidth
        val worldHeight = 2.0f * halfHeight
        val longerEdge = max(worldWidth, worldHeight)

        // Radius = 10% of the longer edge of the screen
        ballRadius = BALL_RADIUS_RATIO * longerEdge
        speed = SPEED_SCREEN_WIDTHS_PER_SEC * worldWidth

        // Keep ball inside bounds if surface size changes
        val maxX = max(0.0f, halfWidth - ballRadius)
        ballX = ballX.coerceIn(-maxX, maxX)
        ballY = 0.0f
    }

    override fun onDrawFrame(gl: GL10?) {
        if (gl == null) return

        updatePhysics()

        gl.glClear(GL10.GL_COLOR_BUFFER_BIT or GL10.GL_DEPTH_BUFFER_BIT)

        gl.glMatrixMode(GL10.GL_MODELVIEW)
        gl.glLoadIdentity()

        // Position and scale the unit circle to the ball's position and radius
        gl.glTranslatef(ballX, ballY, 0.0f)
        gl.glScalef(ballRadius, ballRadius, 1.0f)

        // Blue ball
        gl.glColor4f(0.0f, 0.0f, 1.0f, 1.0f)

        gl.glEnableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glVertexPointer(3, GL10.GL_FLOAT, 0, circleVerticesBuffer)
        gl.glDrawArrays(GL10.GL_TRIANGLE_FAN, 0, circleVertexCount)
        gl.glDisableClientState(GL10.GL_VERTEX_ARRAY)
    }

    private fun updatePhysics() {
        val nowNs = System.nanoTime()
        if (lastFrameTimeNs == 0L) {
            lastFrameTimeNs = nowNs
            return
        }

        val deltaSec = ((nowNs - lastFrameTimeNs) / 1_000_000_000.0f)
            .coerceIn(0.0f, MAX_DELTA_TIME_SEC)
        lastFrameTimeNs = nowNs

        // Uniform rectilinear motion along the horizontal centerline
        ballX += velocityDirection * speed * deltaSec

        val maxX = max(0.0f, halfWidth - ballRadius)
        if (ballX >= maxX) {
            ballX = maxX
            velocityDirection = -1.0f
        } else if (ballX <= -maxX) {
            ballX = -maxX
            velocityDirection = 1.0f
        }
    }
}