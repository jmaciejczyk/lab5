package com.example.lab5

import android.opengl.GLSurfaceView
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sin

/* Implementation of a renderer - a painter on a canvas */

class MyRenderer(
    private val onEdgeHit: ((impactIntensity: Float) -> Unit)? = null,
    private val onBallPositionChanged: ((centerXPx: Float, centerYPx: Float, radiusPx: Float) -> Unit)? = null,
) : GLSurfaceView.Renderer {
    companion object {
        private const val CIRCLE_SEGMENTS = 64
        private const val BALL_RADIUS_RATIO = 0.10f // 10% of the longer screen edge
        private const val TILT_DEADZONE_RAD = 0.09f // ~5 deg neutral zone (handles camera bump when flat)
        private const val MAX_EFFECTIVE_TILT_RAD = 0.60f // ~34 deg reaches full acceleration
        private const val MAX_ACCEL_SCREEN_WIDTHS_PER_SEC2 = 1.8f
        private const val FRICTION = 2.4f // smooth rolling drag; gives consistent terminal speed per tilt angle
        private const val MAX_SPEED_SCREEN_WIDTHS_PER_SEC = 0.75f
        private const val STOP_VELOCITY_THRESHOLD = 0.02f
        private const val EDGE_RELEASE_MARGIN = 0.01f
        private const val MAX_DELTA_TIME_SEC = 0.05f
    }

    private val circleVertexCount = CIRCLE_SEGMENTS + 2 // center + perimeter + closing vertex
    private val circleVerticesBuffer: FloatBuffer

    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var halfWidth = 1.0f
    private var halfHeight = 1.0f
    private var ballRadius = 0.2f

    // Ball starts stationary at screen center (0, 0)
    private var ballX = 0.0f
    private var ballY = 0.0f
    private var velocityX = 0.0f
    private var velocityY = 0.0f

    // Track edge contact so impact triggers once per collision rather than continuously while resting
    private var touchingLeft = false
    private var touchingRight = false
    private var touchingTop = false
    private var touchingBottom = false

    // Latest integrated gyroscope tilt angles mapped to screen X/Y (written on main thread, read on GL thread)
    @Volatile
    private var tiltX = 0.0f

    @Volatile
    private var tiltY = 0.0f

    private var lastFrameTimeNs = 0L

    init {
        circleVerticesBuffer = createUnitCircleBuffer()
    }

    fun setTiltInput(tx: Float, ty: Float) {
        tiltX = tx
        tiltY = ty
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
        if (gl == null || (width <= 0) || (height <= 0)) return

        surfaceWidth = width
        surfaceHeight = height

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

        // Keep ball inside bounds if surface size changes
        val maxX = max(0.0f, halfWidth - ballRadius)
        val maxY = max(0.0f, halfHeight - ballRadius)
        ballX = ballX.coerceIn(-maxX, maxX)
        ballY = ballY.coerceIn(-maxY, maxY)
        notifyBallPosition()
    }

    override fun onDrawFrame(gl: GL10?) {
        if (gl == null) return

        updatePhysics()
        notifyBallPosition()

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

    private fun notifyBallPosition() {
        val callback = onBallPositionChanged ?: return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return

        val centerXPx = ((ballX + halfWidth) / (2.0f * halfWidth)) * surfaceWidth
        val centerYPx = ((halfHeight - ballY) / (2.0f * halfHeight)) * surfaceHeight
        val radiusPx = (ballRadius / (2.0f * halfHeight)) * surfaceHeight
        callback(centerXPx, centerYPx, radiusPx)
    }

    private fun normalizeTilt(tiltRad: Float): Float {
        val magnitude = abs(tiltRad)
        if (magnitude <= TILT_DEADZONE_RAD) return 0.0f
        val normalized = ((magnitude - TILT_DEADZONE_RAD) / (MAX_EFFECTIVE_TILT_RAD - TILT_DEADZONE_RAD))
            .coerceIn(0.0f, 1.0f)
        return if (tiltRad >= 0.0f) normalized else -normalized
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

        val normX = normalizeTilt(tiltX)
        val normY = normalizeTilt(tiltY)

        val worldWidth = 2.0f * halfWidth
        val maxAccel = MAX_ACCEL_SCREEN_WIDTHS_PER_SEC2 * worldWidth
        val maxSpeed = MAX_SPEED_SCREEN_WIDTHS_PER_SEC * worldWidth

        // Acceleration proportional to device tilt (derived from gyroscope integration)
        velocityX += normX * maxAccel * deltaSec
        velocityY += normY * maxAccel * deltaSec

        // Smooth rolling drag so speed is predictable and settles cleanly when held flat
        val damping = exp(-FRICTION * deltaSec)
        velocityX *= damping
        velocityY *= damping

        if (normX == 0.0f && abs(velocityX) < STOP_VELOCITY_THRESHOLD) {
            velocityX = 0.0f
        }
        if (normY == 0.0f && abs(velocityY) < STOP_VELOCITY_THRESHOLD) {
            velocityY = 0.0f
        }

        velocityX = velocityX.coerceIn(-maxSpeed, maxSpeed)
        velocityY = velocityY.coerceIn(-maxSpeed, maxSpeed)

        ballX += velocityX * deltaSec
        ballY += velocityY * deltaSec

        val maxX = max(0.0f, halfWidth - ballRadius)
        val maxY = max(0.0f, halfHeight - ballRadius)

        // Task 2 & 3: Ball stops at screen edges (no bounce) and triggers impact vibration on hit
        var impactSpeed = 0.0f

        if (ballX >= maxX) {
            ballX = maxX
            if (!touchingRight && velocityX > 0.0f) {
                impactSpeed = max(impactSpeed, abs(velocityX))
                touchingRight = true
            }
            if (velocityX > 0.0f) velocityX = 0.0f
        } else if (ballX < maxX - EDGE_RELEASE_MARGIN) {
            touchingRight = false
        }

        if (ballX <= -maxX) {
            ballX = -maxX
            if (!touchingLeft && velocityX < 0.0f) {
                impactSpeed = max(impactSpeed, abs(velocityX))
                touchingLeft = true
            }
            if (velocityX < 0.0f) velocityX = 0.0f
        } else if (ballX > -maxX + EDGE_RELEASE_MARGIN) {
            touchingLeft = false
        }

        if (ballY >= maxY) {
            ballY = maxY
            if (!touchingTop && velocityY > 0.0f) {
                impactSpeed = max(impactSpeed, abs(velocityY))
                touchingTop = true
            }
            if (velocityY > 0.0f) velocityY = 0.0f
        } else if (ballY < maxY - EDGE_RELEASE_MARGIN) {
            touchingTop = false
        }

        if (ballY <= -maxY) {
            ballY = -maxY
            if (!touchingBottom && velocityY < 0.0f) {
                impactSpeed = max(impactSpeed, abs(velocityY))
                touchingBottom = true
            }
            if (velocityY < 0.0f) velocityY = 0.0f
        } else if (ballY > -maxY + EDGE_RELEASE_MARGIN) {
            touchingBottom = false
        }

        if (impactSpeed > 0.0f && maxSpeed > 0.0f) {
            val intensity = (impactSpeed / maxSpeed).coerceIn(0.25f, 1.0f)
            onEdgeHit?.invoke(intensity)
        }
    }
}