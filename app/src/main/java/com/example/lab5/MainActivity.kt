package com.example.lab5

import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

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
    private var pitchFullToast: Toast? = null

    @Volatile
    private var latestBallCentersPx = FloatArray(0)

    @Volatile
    private var latestBallRadius = 0f

    private val dodgeUpdateScheduled = AtomicBoolean(false)
    private var counterPositionInitialized = false
    private var counterTargetX = 0f
    private var counterTargetY = 0f

    private val updateCounterPositionRunnable = Runnable {
        dodgeUpdateScheduled.set(false)
        ensureCounterAvoidsBalls(latestBallCentersPx, latestBallRadius)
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
            onBallsPositionsChanged = { centersPx, radiusPx ->
                latestBallCentersPx = centersPx
                latestBallRadius = radiusPx
                if (dodgeUpdateScheduled.compareAndSet(false, true)) {
                    counterLabel.post(updateCounterPositionRunnable)
                }
            },
            onPitchFull = {
                runOnUiThread {
                    pitchFullToast?.cancel()
                    pitchFullToast = Toast.makeText(
                        this,
                        R.string.pitch_full_message,
                        Toast.LENGTH_SHORT,
                    ).also { it.show() }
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
                ensureCounterAvoidsBalls(latestBallCentersPx, latestBallRadius)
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
                    ensureCounterAvoidsBalls(latestBallCentersPx, latestBallRadius)
                }
            }
        }
    }

    private fun ensureCounterAvoidsBalls(centersPx: FloatArray, ballRadius: Float) {
        if (!counterPositionInitialized || centersPx.size < 2) return

        val containerW = glContainer.width.toFloat()
        val containerH = glContainer.height.toFloat()
        val labelW = counterLabel.width.toFloat()
        val labelH = counterLabel.height.toFloat()
        if (containerW <= 0f || containerH <= 0f || labelW <= 0f || labelH <= 0f) return

        val marginPx = dpToPx(COUNTER_EDGE_MARGIN_DP)
        val dodgePaddingPx = dpToPx(COUNTER_DODGE_PADDING_DP)

        val maxLeft = max(marginPx, containerW - labelW - marginPx)
        val maxTop = max(marginPx, containerH - labelH - marginPx)
        val centerLeft = ((containerW - labelW) * 0.5f).coerceIn(marginPx, maxLeft)

        val clampedTargetX = counterTargetX.coerceIn(marginPx, maxLeft)
        val clampedTargetY = counterTargetY.coerceIn(marginPx, maxTop)
        if (clampedTargetX != counterTargetX || clampedTargetY != counterTargetY) {
            counterTargetX = clampedTargetX
            counterTargetY = clampedTargetY
            counterLabel.x = clampedTargetX
            counterLabel.y = clampedTargetY
        }

        val currentClearance = minClearanceToBalls(
            left = counterTargetX,
            top = counterTargetY,
            right = counterTargetX + labelW,
            bottom = counterTargetY + labelH,
            centersPx = centersPx,
            ballRadius = ballRadius,
        )
        if (currentClearance > dodgePaddingPx) {
            return
        }

        // Evaluate 4 corners + top/bottom centers and pick the spot with maximum clearance from all balls
        val candidates = arrayOf(
            marginPx to marginPx,
            maxLeft to marginPx,
            marginPx to maxTop,
            maxLeft to maxTop,
            centerLeft to marginPx,
            centerLeft to maxTop,
        )

        var bestX = counterTargetX
        var bestY = counterTargetY
        var bestClearance = currentClearance

        for ((candX, candY) in candidates) {
            val clearance = minClearanceToBalls(
                left = candX,
                top = candY,
                right = candX + labelW,
                bottom = candY + labelH,
                centersPx = centersPx,
                ballRadius = ballRadius,
            )
            if (clearance > bestClearance + 4f) {
                bestClearance = clearance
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

    private fun minClearanceToBalls(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        centersPx: FloatArray,
        ballRadius: Float,
    ): Float {
        var minClearance = Float.MAX_VALUE
        var i = 0
        while (i + 1 < centersPx.size) {
            val cx = centersPx[i]
            val cy = centersPx[i + 1]
            val closestX = cx.coerceIn(left, right)
            val closestY = cy.coerceIn(top, bottom)
            val distToRect = hypot(cx - closestX, cy - closestY)
            minClearance = min(minClearance, distToRect - ballRadius)
            i += 2
        }
        return minClearance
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
        pitchFullToast?.cancel()
        mySoundPlayer.release()
    }
}
