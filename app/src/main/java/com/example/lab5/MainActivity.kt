package com.example.lab5

import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot
import kotlin.math.max

class MainActivity : AppCompatActivity() {
    companion object {
        private const val COUNTER_EDGE_MARGIN_DP = 16f
        private const val COUNTER_DODGE_PADDING_DP = 24f
        private const val COUNTER_MOVE_DURATION_MS = 140L
    }

    private lateinit var glSurfaceView: MyGLSurfaceView
    private lateinit var glContainer: FrameLayout
    private lateinit var counterLabel: TextView
    private lateinit var mySensor: MySensor
    private lateinit var myVibrator: MyVibrator
    private lateinit var mySoundPlayer: MySoundPlayer

    private val hitCount = AtomicInteger(0)

    @Volatile
    private var latestBallX = 0f

    @Volatile
    private var latestBallY = 0f

    @Volatile
    private var latestBallRadius = 0f

    private val dodgeUpdateScheduled = AtomicBoolean(false)
    private var counterPositionInitialized = false
    private var counterTargetX = 0f
    private var counterTargetY = 0f

    private val updateCounterPositionRunnable = Runnable {
        dodgeUpdateScheduled.set(false)
        ensureCounterAvoidsBall(latestBallX, latestBallY, latestBallRadius)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        glContainer = findViewById(R.id.glContainer)
        counterLabel = findViewById(R.id.counterLabel)

        // Reset hit counter to 0 on game start
        hitCount.set(0)
        counterLabel.text = getString(R.string.hit_counter_format, 0)

        myVibrator = MyVibrator(applicationContext)
        mySoundPlayer = MySoundPlayer(applicationContext)

        glSurfaceView = MyGLSurfaceView(
            context = applicationContext,
            onEdgeHit = { impactIntensity -> handleEdgeHit(impactIntensity) },
            onBallPositionChanged = { centerXPx, centerYPx, radiusPx ->
                latestBallX = centerXPx
                latestBallY = centerYPx
                latestBallRadius = radiusPx
                if (dodgeUpdateScheduled.compareAndSet(false, true)) {
                    counterLabel.post(updateCounterPositionRunnable)
                }
            },
        )
        glContainer.addView(
            glSurfaceView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // Place counter initially in the top-left corner (away from the centered ball)
        counterLabel.post {
            val marginPx = dpToPx(COUNTER_EDGE_MARGIN_DP)
            counterTargetX = marginPx
            counterTargetY = marginPx
            counterLabel.x = counterTargetX
            counterLabel.y = counterTargetY
            counterPositionInitialized = true
            if (latestBallRadius > 0f) {
                ensureCounterAvoidsBall(latestBallX, latestBallY, latestBallRadius)
            }
        }

        mySensor = MySensor(this) { tiltX, tiltY ->
            glSurfaceView.updateTilt(tiltX, tiltY)
        }
    }

    private fun handleEdgeHit(impactIntensity: Float) {
        myVibrator.vibrateImpact(impactIntensity)

        val currentHits = hitCount.incrementAndGet()
        if ((currentHits % 10) == 0) {
            mySoundPlayer.playCelebration()
        } else if (!mySoundPlayer.isCelebrationPlaying()) {
            mySoundPlayer.playHit(impactIntensity)
        }

        runOnUiThread {
            counterLabel.text = getString(R.string.hit_counter_format, currentHits)
            counterLabel.post {
                if (latestBallRadius > 0f) {
                    ensureCounterAvoidsBall(latestBallX, latestBallY, latestBallRadius)
                }
            }
        }
    }

    private fun ensureCounterAvoidsBall(ballX: Float, ballY: Float, ballRadius: Float) {
        if (!counterPositionInitialized) return

        val containerW = glContainer.width.toFloat()
        val containerH = glContainer.height.toFloat()
        val labelW = counterLabel.width.toFloat()
        val labelH = counterLabel.height.toFloat()
        if (containerW <= 0f || containerH <= 0f || labelW <= 0f || labelH <= 0f) return

        val marginPx = dpToPx(COUNTER_EDGE_MARGIN_DP)
        val dodgePaddingPx = dpToPx(COUNTER_DODGE_PADDING_DP)

        val maxLeft = max(marginPx, containerW - labelW - marginPx)
        val maxTop = max(marginPx, containerH - labelH - marginPx)

        // Clamp current target inside bounds in case label width grew (e.g. 9 -> 10)
        val clampedTargetX = counterTargetX.coerceIn(marginPx, maxLeft)
        val clampedTargetY = counterTargetY.coerceIn(marginPx, maxTop)
        if (clampedTargetX != counterTargetX || clampedTargetY != counterTargetY) {
            counterTargetX = clampedTargetX
            counterTargetY = clampedTargetY
            counterLabel.x = clampedTargetX
            counterLabel.y = clampedTargetY
        }

        // Check if ball overlaps or comes too close to the counter's bounding box
        if (!isCircleNearRect(
                cx = ballX,
                cy = ballY,
                radius = ballRadius + dodgePaddingPx,
                left = counterTargetX,
                top = counterTargetY,
                right = counterTargetX + labelW,
                bottom = counterTargetY + labelH,
            )
        ) {
            return
        }

        // Pick the corner farthest from the ball so the counter always yields space cleanly
        val candidates = arrayOf(
            marginPx to marginPx,
            maxLeft to marginPx,
            marginPx to maxTop,
            maxLeft to maxTop,
        )

        var bestX = counterTargetX
        var bestY = counterTargetY
        var bestDistance = -1f

        for ((candX, candY) in candidates) {
            val candCenterX = candX + labelW * 0.5f
            val candCenterY = candY + labelH * 0.5f
            val dist = hypot(candCenterX - ballX, candCenterY - ballY)
            if (dist > bestDistance) {
                bestDistance = dist
                bestX = candX
                bestY = candY
            }
        }

        if (bestX != counterTargetX || bestY != counterTargetY) {
            counterTargetX = bestX
            counterTargetY = bestY
            counterLabel.animate()
                .x(bestX)
                .y(bestY)
                .setDuration(COUNTER_MOVE_DURATION_MS)
                .start()
        }
    }

    private fun isCircleNearRect(
        cx: Float,
        cy: Float,
        radius: Float,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): Boolean {
        val closestX = cx.coerceIn(left, right)
        val closestY = cy.coerceIn(top, bottom)
        val dx = cx - closestX
        val dy = cy - closestY
        return (dx * dx) + (dy * dy) <= (radius * radius)
    }

    private fun dpToPx(dp: Float): Float {
        return dp * resources.displayMetrics.density
    }

    override fun onResume() {
        super.onResume()
        glSurfaceView.onResume()
        mySensor.start()
    }

    override fun onPause() {
        super.onPause()
        mySensor.stop()
        myVibrator.cancel()
        mySoundPlayer.pause()
        glSurfaceView.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        mySoundPlayer.release()
    }
}