package com.example.lab5

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

/* Implementation of a renderer - a painter on a canvas */

class MyRenderer(
    private val context: Context,
    private val onEdgeHit: ((impactIntensity: Float) -> Unit)? = null,
    private val onBallPositionChanged: ((centerXPx: Float, centerYPx: Float, radiusPx: Float) -> Unit)? = null,
) : GLSurfaceView.Renderer {
    companion object {
        private const val CIRCLE_SEGMENTS = 64
        private const val BALL_RADIUS_RATIO = 0.10f // 10% of the longer screen edge
        private const val TILT_DEADZONE_RAD = 0.09f // ~5 deg neutral zone (handles camera bump when flat)
        private const val MAX_EFFECTIVE_TILT_RAD = 0.60f // ~34 deg reaches full acceleration
        private const val MAX_ACCEL_SCREEN_WIDTHS_PER_SEC2 = 1.5f
        private const val FRICTION = 1.8f // smooth rolling drag; lets rebounds travel visibly after impact
        private const val MAX_SPEED_SCREEN_WIDTHS_PER_SEC = 0.75f
        private const val BOUNCE_RESTITUTION = 0.5f // Newton's 3rd law with 50% energy loss on edge impact
        private const val MIN_BOUNCE_SPEED_RATIO = 0.10f // settle cleanly below 10% of maxSpeed to avoid micro-jitter
        private const val HORIZONTAL_SPIN_DOMINANCE = 0.35f // only switch CW/CCW when horizontal motion is clear
        private const val SPIN_RESPONSE_RATE = 10.0f // smooth angular inertia so spin never snaps harshly
        private const val STOP_VELOCITY_THRESHOLD = 0.02f
        private const val EDGE_RELEASE_MARGIN = 0.01f
        private const val MAX_DELTA_TIME_SEC = 0.05f
    }

    private val circleVertexCount = CIRCLE_SEGMENTS + 2 // center + perimeter + closing vertex
    private val circleVerticesBuffer: FloatBuffer
    private val circleTexCoordsBuffer: FloatBuffer
    private val bgVerticesBuffer: FloatBuffer
    private val bgTexCoordsBuffer: FloatBuffer

    private var grassTextureId = 0
    private var ballTextureId = 0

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
    private var ballRotationDeg = 0.0f
    private var angularVelocityDegPerSec = 0.0f
    private var preferredSpinSign = -1.0f // -1 (CW), +1 (CCW)
    private var lastOpenVxSign = 0.0f
    private var wasSpinningAtWall = false
    private var wasBallStopped = true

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
        val (circleVerts, circleUvs) = createUnitCircleBuffers()
        circleVerticesBuffer = circleVerts
        circleTexCoordsBuffer = circleUvs

        // Unit quad [-1..1] scaled to [-halfWidth..halfWidth, -halfHeight..halfHeight] during draw
        bgVerticesBuffer = createFloatBuffer(
            floatArrayOf(
                -1.0f, -1.0f, 0.0f,
                1.0f, -1.0f, 0.0f,
                -1.0f, 1.0f, 0.0f,
                1.0f, 1.0f, 0.0f,
            ),
        )
        bgTexCoordsBuffer = createFloatBuffer(
            floatArrayOf(
                0.0f, 1.0f,
                1.0f, 1.0f,
                0.0f, 0.0f,
                1.0f, 0.0f,
            ),
        )
    }

    fun setTiltInput(tx: Float, ty: Float) {
        tiltX = tx
        tiltY = ty
    }

    private fun createFloatBuffer(values: FloatArray): FloatBuffer {
        val buffer = ByteBuffer.allocateDirect(values.size * 4)
        buffer.order(ByteOrder.nativeOrder())
        return buffer.asFloatBuffer().apply {
            put(values)
            position(0)
        }
    }

    private fun createUnitCircleBuffers(): Pair<FloatBuffer, FloatBuffer> {
        val vertBuffer = ByteBuffer.allocateDirect(circleVertexCount * 3 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        val uvBuffer = ByteBuffer.allocateDirect(circleVertexCount * 2 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        // Center of the circle
        vertBuffer.put(0.0f)
        vertBuffer.put(0.0f)
        vertBuffer.put(0.0f)
        uvBuffer.put(0.5f)
        uvBuffer.put(0.5f)

        // Perimeter vertices + corresponding UV coordinates for GL_TRIANGLE_FAN
        for (i in 0..CIRCLE_SEGMENTS) {
            val angle = (2.0 * PI * i) / CIRCLE_SEGMENTS
            val x = cos(angle).toFloat()
            val y = sin(angle).toFloat()
            vertBuffer.put(x)
            vertBuffer.put(y)
            vertBuffer.put(0.0f)
            uvBuffer.put(0.5f + (0.5f * x))
            uvBuffer.put(0.5f - (0.5f * y))
        }

        vertBuffer.position(0)
        uvBuffer.position(0)
        return vertBuffer to uvBuffer
    }

    private fun loadTexture(gl: GL10, drawableResId: Int, potWidth: Int, potHeight: Int): Int {
        val options = BitmapFactory.Options().apply { inScaled = false }
        val rawBitmap = BitmapFactory.decodeResource(context.resources, drawableResId, options)
            ?: return 0

        // Scale to power-of-two dimensions for guaranteed OpenGL ES 1.0 texture compatibility
        val uploadBitmap = if (rawBitmap.width != potWidth || rawBitmap.height != potHeight) {
            Bitmap.createScaledBitmap(rawBitmap, potWidth, potHeight, true).also {
                rawBitmap.recycle()
            }
        } else {
            rawBitmap
        }

        val textureIds = IntArray(1)
        gl.glGenTextures(1, textureIds, 0)
        val textureId = textureIds[0]

        gl.glBindTexture(GL10.GL_TEXTURE_2D, textureId)
        gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_MIN_FILTER, GL10.GL_LINEAR.toFloat())
        gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_MAG_FILTER, GL10.GL_LINEAR.toFloat())
        gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_WRAP_S, GL10.GL_CLAMP_TO_EDGE.toFloat())
        gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_WRAP_T, GL10.GL_CLAMP_TO_EDGE.toFloat())

        GLUtils.texImage2D(GL10.GL_TEXTURE_2D, 0, uploadBitmap, 0)
        uploadBitmap.recycle()

        return textureId
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        if (gl == null) return
        gl.glClearColor(0.0f, 0.5f, 0.0f, 1.0f)
        gl.glEnable(GL10.GL_TEXTURE_2D)
        gl.glTexEnvf(GL10.GL_TEXTURE_ENV, GL10.GL_TEXTURE_ENV_MODE, GL10.GL_REPLACE.toFloat())

        grassTextureId = loadTexture(gl, R.drawable.tekstura_murawa, 512, 256)
        ballTextureId = loadTexture(gl, R.drawable.tekstura_pilka, 256, 256)

        lastFrameTimeNs = 0L
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        if ((gl == null) || (width <= 0) || (height <= 0)) return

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
        gl.glColor4f(1.0f, 1.0f, 1.0f, 1.0f)

        gl.glEnable(GL10.GL_TEXTURE_2D)
        gl.glEnableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glEnableClientState(GL10.GL_TEXTURE_COORD_ARRAY)

        // Draw grass field background
        if (grassTextureId != 0) {
            gl.glLoadIdentity()
            gl.glScalef(halfWidth, halfHeight, 1.0f)
            gl.glBindTexture(GL10.GL_TEXTURE_2D, grassTextureId)
            gl.glVertexPointer(3, GL10.GL_FLOAT, 0, bgVerticesBuffer)
            gl.glTexCoordPointer(2, GL10.GL_FLOAT, 0, bgTexCoordsBuffer)
            gl.glDrawArrays(GL10.GL_TRIANGLE_STRIP, 0, 4)
        }

        // Draw textured ball rotated proportionally to its movement speed
        gl.glLoadIdentity()
        gl.glTranslatef(ballX, ballY, 0.0f)
        gl.glRotatef(ballRotationDeg, 0.0f, 0.0f, 1.0f)
        gl.glScalef(ballRadius, ballRadius, 1.0f)
        if (ballTextureId != 0) {
            gl.glBindTexture(GL10.GL_TEXTURE_2D, ballTextureId)
            gl.glVertexPointer(3, GL10.GL_FLOAT, 0, circleVerticesBuffer)
            gl.glTexCoordPointer(2, GL10.GL_FLOAT, 0, circleTexCoordsBuffer)
            gl.glDrawArrays(GL10.GL_TRIANGLE_FAN, 0, circleVertexCount)
        } else {
            gl.glDisable(GL10.GL_TEXTURE_2D)
            gl.glDisableClientState(GL10.GL_TEXTURE_COORD_ARRAY)
            gl.glColor4f(0.0f, 0.0f, 1.0f, 1.0f)
            gl.glVertexPointer(3, GL10.GL_FLOAT, 0, circleVerticesBuffer)
            gl.glDrawArrays(GL10.GL_TRIANGLE_FAN, 0, circleVertexCount)
        }

        gl.glDisableClientState(GL10.GL_TEXTURE_COORD_ARRAY)
        gl.glDisableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glDisable(GL10.GL_TEXTURE_2D)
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

        val prevBallX = ballX
        val prevBallY = ballY

        ballX += velocityX * deltaSec
        ballY += velocityY * deltaSec

        val maxX = max(0.0f, halfWidth - ballRadius)
        val maxY = max(0.0f, halfHeight - ballRadius)

        // Task 6: Newton's 3rd law bounce with half the impact speed (energy absorption by edge)
        val minBounceSpeed = MIN_BOUNCE_SPEED_RATIO * maxSpeed
        var impactSpeed = 0.0f

        if (ballX >= maxX) {
            ballX = maxX
            if (velocityX > 0.0f) {
                val hitSpeed = velocityX
                if (hitSpeed >= minBounceSpeed) {
                    velocityX = -hitSpeed * BOUNCE_RESTITUTION
                    impactSpeed = max(impactSpeed, hitSpeed)
                    touchingRight = false
                } else {
                    if (!touchingRight && hitSpeed >= STOP_VELOCITY_THRESHOLD) {
                        impactSpeed = max(impactSpeed, hitSpeed)
                    }
                    touchingRight = true
                    velocityX = 0.0f
                }
            }
        } else if (ballX < maxX - EDGE_RELEASE_MARGIN) {
            touchingRight = false
        }

        if (ballX <= -maxX) {
            ballX = -maxX
            if (velocityX < 0.0f) {
                val hitSpeed = -velocityX
                if (hitSpeed >= minBounceSpeed) {
                    velocityX = hitSpeed * BOUNCE_RESTITUTION
                    impactSpeed = max(impactSpeed, hitSpeed)
                    touchingLeft = false
                } else {
                    if (!touchingLeft && hitSpeed >= STOP_VELOCITY_THRESHOLD) {
                        impactSpeed = max(impactSpeed, hitSpeed)
                    }
                    touchingLeft = true
                    velocityX = 0.0f
                }
            }
        } else if (ballX > -maxX + EDGE_RELEASE_MARGIN) {
            touchingLeft = false
        }

        if (ballY >= maxY) {
            ballY = maxY
            if (velocityY > 0.0f) {
                val hitSpeed = velocityY
                if (hitSpeed >= minBounceSpeed) {
                    velocityY = -hitSpeed * BOUNCE_RESTITUTION
                    impactSpeed = max(impactSpeed, hitSpeed)
                    touchingTop = false
                } else {
                    if (!touchingTop && hitSpeed >= STOP_VELOCITY_THRESHOLD) {
                        impactSpeed = max(impactSpeed, hitSpeed)
                    }
                    touchingTop = true
                    velocityY = 0.0f
                }
            }
        } else if (ballY < maxY - EDGE_RELEASE_MARGIN) {
            touchingTop = false
        }

        if (ballY <= -maxY) {
            ballY = -maxY
            if (velocityY < 0.0f) {
                val hitSpeed = -velocityY
                if (hitSpeed >= minBounceSpeed) {
                    velocityY = hitSpeed * BOUNCE_RESTITUTION
                    impactSpeed = max(impactSpeed, hitSpeed)
                    touchingBottom = false
                } else {
                    if (!touchingBottom && hitSpeed >= STOP_VELOCITY_THRESHOLD) {
                        impactSpeed = max(impactSpeed, hitSpeed)
                    }
                    touchingBottom = true
                    velocityY = 0.0f
                }
            }
        } else if (ballY > -maxY + EDGE_RELEASE_MARGIN) {
            touchingBottom = false
        }

        // Task 7: Smooth rotation proportional to speed with no-slip rolling on walls and momentum preservation on detach
        if (deltaSec > 0.0f && ballRadius > 0.0f) {
            val actualVx = (ballX - prevBallX) / deltaSec
            val actualVy = (ballY - prevBallY) / deltaSec
            val actualSpeed = hypot(actualVx, actualVy)

            if (actualSpeed >= STOP_VELOCITY_THRESHOLD) {
                val nearTop = ballY >= maxY - EDGE_RELEASE_MARGIN
                val nearBottom = ballY <= -maxY + EDGE_RELEASE_MARGIN
                val nearLeft = ballX <= -maxX + EDGE_RELEASE_MARGIN
                val nearRight = ballX >= maxX - EDGE_RELEASE_MARGIN

                val horizontalDominant = abs(actualVx) > HORIZONTAL_SPIN_DOMINANCE * actualSpeed
                val verticalDominant = abs(actualVy) > HORIZONTAL_SPIN_DOMINANCE * actualSpeed

                val wallRollingSign: Float? = when {
                    nearTop && horizontalDominant -> if (actualVx >= 0.0f) 1.0f else -1.0f
                    nearBottom && horizontalDominant -> if (actualVx >= 0.0f) -1.0f else 1.0f
                    nearLeft && verticalDominant -> if (actualVy >= 0.0f) 1.0f else -1.0f
                    nearRight && verticalDominant -> if (actualVy >= 0.0f) -1.0f else 1.0f
                    else -> null
                }

                if (wallRollingSign != null) {
                    preferredSpinSign = wallRollingSign
                    wasSpinningAtWall = true
                    if (horizontalDominant) {
                        lastOpenVxSign = if (actualVx >= 0.0f) 1.0f else -1.0f
                    }
                } else if (horizontalDominant) {
                    val currentVxSign = if (actualVx >= 0.0f) 1.0f else -1.0f
                    if (wasBallStopped) {
                        preferredSpinSign = -currentVxSign
                    } else if (!wasSpinningAtWall && lastOpenVxSign != 0.0f && currentVxSign != lastOpenVxSign) {
                        preferredSpinSign = -preferredSpinSign
                    }
                    // On wall detach (wasSpinningAtWall == true), preserve current spin angular momentum
                    lastOpenVxSign = currentVxSign
                    wasSpinningAtWall = false
                }

                wasBallStopped = false

                val targetAngularVel =
                    preferredSpinSign * Math.toDegrees((actualSpeed / ballRadius).toDouble()).toFloat()
                val blend = 1.0f - exp(-SPIN_RESPONSE_RATE * deltaSec)
                angularVelocityDegPerSec += (targetAngularVel - angularVelocityDegPerSec) * blend
            } else {
                // Stop rotation promptly when the ball comes to rest
                val stopBlend = 1.0f - exp(-(SPIN_RESPONSE_RATE * 2.0f) * deltaSec)
                angularVelocityDegPerSec *= (1.0f - stopBlend)
                if (abs(angularVelocityDegPerSec) < 2.0f) {
                    angularVelocityDegPerSec = 0.0f
                }
                wasBallStopped = true
                wasSpinningAtWall = false
                lastOpenVxSign = 0.0f
            }

            ballRotationDeg = (ballRotationDeg + (angularVelocityDegPerSec * deltaSec)) % 360.0f
        }

        if (impactSpeed > 0.0f && maxSpeed > 0.0f) {
            val intensity = (impactSpeed / maxSpeed).coerceIn(0.25f, 1.0f)
            onEdgeHit?.invoke(intensity)
        }
    }
}
