package com.example.lab5

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.graphics.set
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/* Implementation of a renderer - multi-ball seamless 3D soccer balls with collisions and 4 corner floodlights */

class MyRenderer(
    private val context: Context,
    private val onEdgeHit: ((impactIntensity: Float) -> Unit)? = null,
    private val onBallsPositionsChanged: ((centersPx: FloatArray, radiusPx: Float) -> Unit)? = null,
    private val onPitchFull: (() -> Unit)? = null,
) : GLSurfaceView.Renderer {
    companion object {
        // Radial subdivision per panel triangle for a perfectly smooth 3D sphere
        private const val PANEL_SUBDIVISIONS = 3

        // Exact UV centers & radii of one clean black panel and one clean white panel inside tekstura_pilka.jpg (160x160)
        private const val BLACK_PANEL_CENTER_U = 45.0f / 160.0f
        private const val BLACK_PANEL_CENTER_V = 22.0f / 160.0f
        private const val BLACK_PANEL_UV_RADIUS = 9.5f / 160.0f

        private const val WHITE_PANEL_CENTER_U = 68.0f / 160.0f
        private const val WHITE_PANEL_CENTER_V = 20.5f / 160.0f
        private const val WHITE_PANEL_UV_RADIUS = 12.6f / 160.0f

        private const val BALL_RADIUS_RATIO = 0.10f // 10% of the longer screen edge
        private const val TILT_DEADZONE_RAD = 0.09f // ~5 deg neutral zone (handles camera bump when flat)
        private const val MAX_EFFECTIVE_TILT_RAD = 0.60f // ~34 deg reaches full acceleration
        private const val MAX_ACCEL_SCREEN_WIDTHS_PER_SEC2 = 1.5f
        private const val FRICTION = 1.8f // smooth rolling drag; lets rebounds travel visibly after impact
        private const val MAX_SPEED_SCREEN_WIDTHS_PER_SEC = 0.75f
        private const val BOUNCE_RESTITUTION = 0.5f // Newton's 3rd law with 50% energy loss on edge impact
        private const val BALL_BALL_RESTITUTION = 0.80f // lively ball-to-ball collision bounce
        private const val BALL_BALL_TANGENTIAL_FRICTION = 0.10f // subtle spin/deflection on glancing ball hits
        private const val PHYSICS_SUBSTEPS = 3
        private const val COLLISION_SOLVER_ITERATIONS = 5
        private const val MIN_BOUNCE_SPEED_RATIO = 0.10f // settle cleanly below 10% of maxSpeed to avoid micro-jitter
        private const val BALL_RESTITUTION_THRESHOLD_RATIO = 0.05f // avoid micro-jitter on resting ball-to-ball stacks
        private const val TOPPLING_CONTACT_FACTOR = 2.04f // distance (in radii) within which stacked balls topple
        private const val TURF_CURL_STRENGTH = 0.065f // gentle spatial turf unevenness so balls don't move like twins
        private const val STOP_VELOCITY_THRESHOLD = 0.02f
        private const val EDGE_RELEASE_MARGIN = 0.01f
        private const val SPAWN_CLEARANCE_FACTOR = 2.04f // minimum center distance (in ball radii) for spawning
        private const val MAX_DELTA_TIME_SEC = 0.05f

        // Stadium floodlights mounted in the 4 corners of the pitch
        private const val FLOODLIGHT_CORNER_OFFSET_RATIO = 0.55f
        private const val FLOODLIGHT_HEIGHT_RATIO = 3.2f
        private const val SHADOW_SOFT_EDGE_SCALE = 1.12f
    }

    private class Ball(
        var x: Float = 0.0f,
        var y: Float = 0.0f,
        val mass: Float = 1.0f,
        val accelScale: Float = 1.0f,
        val frictionScale: Float = 1.0f,
        val edgeRestitution: Float = BOUNCE_RESTITUTION,
        val toppleBias: Float = 1.0f,
        val turfPhase: Float = 0.0f,
    ) {
        val invMass = 1.0f / mass
        var vx = 0.0f
        var vy = 0.0f
        var prevX = x
        var prevY = y
        var frameMaxImpactSpeed = 0.0f

        // True 3D orientation stored as a unit quaternion (x, y, z, w)
        var qx = 0.0f
        var qy = 0.0f
        var qz = 0.0f
        var qw = 1.0f
        val rotationMatrix = FloatArray(16)

        // Track edge contact per ball so each edge hit triggers once per collision
        var touchingLeft = false
        var touchingRight = false
        var touchingTop = false
        var touchingBottom = false

        init {
            updateRotationMatrix()
        }

        fun applyRollingRotation3D(dx: Float, dy: Float, radius: Float) {
            val distance = hypot(dx, dy)
            if (distance <= 1e-6f || radius <= 0.0f) return

            val axisX = -dy / distance
            val axisY = dx / distance
            val halfAngle = (distance / radius) * 0.5f
            val s = sin(halfAngle)
            val c = cos(halfAngle)

            val dqx = axisX * s
            val dqy = axisY * s
            val dqw = c

            val nx = (dqw * qx) + (dqx * qw) + (dqy * qz)
            val ny = (dqw * qy) - (dqx * qz) + (dqy * qw)
            val nz = (dqw * qz) + (dqx * qy) - (dqy * qx)
            val nw = (dqw * qw) - (dqx * qx) - (dqy * qy)

            val norm = sqrt((nx * nx) + (ny * ny) + (nz * nz) + (nw * nw))
            if (norm > 1e-6f) {
                qx = nx / norm
                qy = ny / norm
                qz = nz / norm
                qw = nw / norm
                updateRotationMatrix()
            }
        }

        fun updateRotationMatrix() {
            val xx = qx * qx
            val yy = qy * qy
            val zz = qz * qz
            val xy = qx * qy
            val xz = qx * qz
            val yz = qy * qz
            val wx = qw * qx
            val wy = qw * qy
            val wz = qw * qz

            rotationMatrix[0] = 1.0f - (2.0f * (yy + zz))
            rotationMatrix[1] = 2.0f * (xy + wz)
            rotationMatrix[2] = 2.0f * (xz - wy)
            rotationMatrix[3] = 0.0f

            rotationMatrix[4] = 2.0f * (xy - wz)
            rotationMatrix[5] = 1.0f - (2.0f * (xx + zz))
            rotationMatrix[6] = 2.0f * (yz + wx)
            rotationMatrix[7] = 0.0f

            rotationMatrix[8] = 2.0f * (xz + wy)
            rotationMatrix[9] = 2.0f * (yz - wx)
            rotationMatrix[10] = 1.0f - (2.0f * (xx + yy))
            rotationMatrix[11] = 0.0f

            rotationMatrix[12] = 0.0f
            rotationMatrix[13] = 0.0f
            rotationMatrix[14] = 0.0f
            rotationMatrix[15] = 1.0f
        }
    }

    // Seamless 3D truncated-icosahedron sphere mesh buffers
    private val sphereVerticesBuffer: FloatBuffer
    private val sphereNormalsBuffer: FloatBuffer
    private val sphereTexCoordsBuffer: FloatBuffer
    private val sphereIndicesBuffer: ShortBuffer
    private val sphereIndexCount: Int

    // Unit quad buffers reused for grass background, shadows, and corner floodlight glows
    private val quadVerticesBuffer: FloatBuffer
    private val quadTexCoordsBuffer: FloatBuffer

    // OpenGL textures
    private var grassTextureId = 0
    private var ballTextureId = 0
    private var shadowDiscTextureId = 0
    private var floodlightGlowTextureId = 0

    // OpenGL lighting constants for 4 corner stadium floodlights
    private val lightIds = intArrayOf(GL10.GL_LIGHT0, GL10.GL_LIGHT1, GL10.GL_LIGHT2, GL10.GL_LIGHT3)
    private val globalAmbient = floatArrayOf(0.28f, 0.28f, 0.30f, 1.0f)
    private val lightAmbient = floatArrayOf(0.05f, 0.05f, 0.05f, 1.0f)
    private val lightDiffuse = floatArrayOf(0.95f, 0.95f, 0.90f, 1.0f)
    private val lightSpecular = floatArrayOf(0.45f, 0.45f, 0.42f, 1.0f)
    private val ballMatAmbient = floatArrayOf(0.90f, 0.90f, 0.90f, 1.0f)
    private val ballMatDiffuse = floatArrayOf(1.0f, 1.0f, 1.0f, 1.0f)
    private val ballMatSpecular = floatArrayOf(0.35f, 0.35f, 0.35f, 1.0f)
    private val lightPosBuffer = FloatArray(4)

    // Reusable per-frame floodlight arrays to avoid allocations in onDrawFrame
    private val floodlightX = FloatArray(4)
    private val floodlightY = FloatArray(4)
    private val floodlightWeight = FloatArray(4)

    // Surface & world dimensions
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var halfWidth = 1.0f
    private var halfHeight = 1.0f
    private var ballRadius = 0.2f

    // Active balls on the pitch (always at least 1, starting at center)
    private val balls = ArrayList<Ball>().apply { add(Ball(0.0f, 0.0f)) }
    private var spawnCounter = 0

    // Latest integrated gyroscope tilt angles mapped to screen X/Y (written on main thread, read on GL thread)
    @Volatile
    private var tiltX = 0.0f

    @Volatile
    private var tiltY = 0.0f

    private var lastFrameTimeNs = 0L

    init {
        val sphereMesh = createSoccerBallSphereMesh()
        sphereVerticesBuffer = sphereMesh.vertices
        sphereNormalsBuffer = sphereMesh.normals
        sphereTexCoordsBuffer = sphereMesh.texCoords
        sphereIndicesBuffer = sphereMesh.indices
        sphereIndexCount = sphereMesh.indexCount

        quadVerticesBuffer = createFloatBuffer(
            floatArrayOf(
                -1.0f, -1.0f, 0.0f,
                1.0f, -1.0f, 0.0f,
                -1.0f, 1.0f, 0.0f,
                1.0f, 1.0f, 0.0f,
            ),
        )
        quadTexCoordsBuffer = createFloatBuffer(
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

    /**
     * Called on the GL thread when the user taps the grass.
     * Spawns a new ball at the tapped location (or closest nearby free spot) if room exists on the pitch.
     */
    fun tryAddBallAtPixel(px: Float, py: Float) {
        if (surfaceWidth <= 0 || surfaceHeight <= 0 || ballRadius <= 0.0f) return

        val worldX = (((px / surfaceWidth) * 2.0f) - 1.0f) * halfWidth
        val worldY = (1.0f - ((py / surfaceHeight) * 2.0f)) * halfHeight

        // Ignore taps directly inside an existing ball (must tap grass)
        for (ball in balls) {
            if (hypot(worldX - ball.x, worldY - ball.y) < ballRadius) {
                return
            }
        }

        val maxX = max(0.0f, halfWidth - ballRadius)
        val maxY = max(0.0f, halfHeight - ballRadius)
        val clampedX = worldX.coerceIn(-maxX, maxX)
        val clampedY = worldY.coerceIn(-maxY, maxY)

        val minCenterDist = ballRadius * SPAWN_CLEARANCE_FACTOR

        // Hard area-based capacity guard against overcrowding the pitch
        val pitchArea = (2.0f * halfWidth) * (2.0f * halfHeight)
        val ballFootprint = (PI.toFloat() * ballRadius * ballRadius) / 0.62f
        val maxReasonableBalls = max(1, (pitchArea / ballFootprint).toInt())
        if (balls.size >= maxReasonableBalls) {
            onPitchFull?.invoke()
            return
        }

        // 1. Try exact tapped spot
        if (isSpotFree(clampedX, clampedY, maxX, maxY, minCenterDist)) {
            balls.add(createSpawnedBall(clampedX, clampedY))
            notifyBallsPositions()
            return
        }

        // 2. Try nudging slightly around the tapped point (handles tapping close to an edge or another ball)
        val searchRadii = floatArrayOf(
            ballRadius * 0.45f,
            ballRadius * 0.90f,
            ballRadius * 1.35f,
            ballRadius * 1.85f,
            ballRadius * 2.35f,
        )
        val angleSteps = 16
        for (radius in searchRadii) {
            for (step in 0 until angleSteps) {
                val angle = (2.0 * PI * step) / angleSteps
                val candX = (clampedX + (radius * cos(angle).toFloat())).coerceIn(-maxX, maxX)
                val candY = (clampedY + (radius * sin(angle).toFloat())).coerceIn(-maxY, maxY)
                if (isSpotFree(candX, candY, maxX, maxY, minCenterDist)) {
                    balls.add(createSpawnedBall(candX, candY))
                    notifyBallsPositions()
                    return
                }
            }
        }

        // 3. Scan the pitch to verify if ANY space remains; if not, inform user safely
        if (!hasAnyFreeSpaceOnPitch(maxX, maxY, minCenterDist)) {
            onPitchFull?.invoke()
        }
    }

    private fun createSpawnedBall(x: Float, y: Float): Ball {
        // Subtle per-ball physical individuality so balls roll and bounce organically instead of like twins
        val mass = 0.88f + (Random.nextFloat() * 0.26f)
        val accelScale = 0.90f + (Random.nextFloat() * 0.22f)
        val frictionScale = 0.82f + (Random.nextFloat() * 0.36f)
        val edgeRestitution = 0.44f + (Random.nextFloat() * 0.14f)
        val toppleBias = if (spawnCounter++ % 2 == 0) 1.0f else -1.0f
        val turfPhase = Random.nextFloat() * (2.0f * PI.toFloat())

        val ball = Ball(
            x = x,
            y = y,
            mass = mass,
            accelScale = accelScale,
            frictionScale = frictionScale,
            edgeRestitution = edgeRestitution,
            toppleBias = toppleBias,
            turfPhase = turfPhase,
        )

        // Random initial 3D orientation so spawned balls look visually distinct right away
        val u1 = Random.nextFloat()
        val u2 = Random.nextFloat() * (2.0f * PI.toFloat())
        val u3 = Random.nextFloat() * (2.0f * PI.toFloat())
        val sqrt1MinusU1 = sqrt(1.0f - u1)
        val sqrtU1 = sqrt(u1)
        ball.qx = sqrt1MinusU1 * sin(u2)
        ball.qy = sqrt1MinusU1 * cos(u2)
        ball.qz = sqrtU1 * sin(u3)
        ball.qw = sqrtU1 * cos(u3)
        ball.updateRotationMatrix()
        return ball
    }

    /**
     * Called on the GL thread on long-press: removes all balls except one.
     */
    fun resetToSingleBall() {
        if (balls.size <= 1) return
        val kept = balls[0]
        balls.clear()
        balls.add(kept)
        notifyBallsPositions()
    }

    private fun isSpotFree(
        x: Float,
        y: Float,
        maxX: Float,
        maxY: Float,
        minCenterDist: Float,
    ): Boolean {
        if (x < -maxX || x > maxX || y < -maxY || y > maxY) return false
        val minDistSq = minCenterDist * minCenterDist
        for (ball in balls) {
            val dx = x - ball.x
            val dy = y - ball.y
            if (((dx * dx) + (dy * dy)) < minDistSq) {
                return false
            }
        }
        return true
    }

    private fun hasAnyFreeSpaceOnPitch(maxX: Float, maxY: Float, minCenterDist: Float): Boolean {
        val step = max(0.05f, ballRadius * 0.35f)
        var y = -maxY
        while (y <= maxY) {
            var x = -maxX
            while (x <= maxX) {
                if (isSpotFree(x, y, maxX, maxY, minCenterDist)) {
                    return true
                }
                x += step
            }
            y += step
        }
        return false
    }

    private class Vec3(val x: Float, val y: Float, val z: Float) {
        fun normalized(): Vec3 {
            val len = sqrt((x * x) + (y * y) + (z * z))
            return if (len > 1e-6f) Vec3(x / len, y / len, z / len) else Vec3(0f, 0f, 1f)
        }

        fun dot(o: Vec3): Float = (x * o.x) + (y * o.y) + (z * o.z)

        fun cross(o: Vec3): Vec3 = Vec3(
            (y * o.z) - (z * o.y),
            (z * o.x) - (x * o.z),
            (x * o.y) - (y * o.x),
        )

        fun distanceTo(o: Vec3): Float {
            val dx = x - o.x
            val dy = y - o.y
            val dz = z - o.z
            return sqrt((dx * dx) + (dy * dy) + (dz * dz))
        }

        fun lerpNormalized(o: Vec3, t: Float): Vec3 = Vec3(
            x + ((o.x - x) * t),
            y + ((o.y - y) * t),
            z + ((o.z - z) * t),
        ).normalized()
    }

    private class SphereMesh(
        val vertices: FloatBuffer,
        val normals: FloatBuffer,
        val texCoords: FloatBuffer,
        val indices: ShortBuffer,
        val indexCount: Int,
    )

    /**
     * Builds a seamless 3D truncated icosahedron (12 black pentagons + 20 white hexagons) projected smoothly
     * onto the unit sphere. Every panel maps directly onto a real panel in tekstura_pilka.jpg, giving
     * uniform segment sizes on every side with zero seams or polar pinching.
     */
    private fun createSoccerBallSphereMesh(): SphereMesh {
        val phi = ((1.0 + sqrt(5.0)) * 0.5).toFloat()
        val icoVertices = arrayOf(
            Vec3(-1f, phi, 0f).normalized(),
            Vec3(1f, phi, 0f).normalized(),
            Vec3(-1f, -phi, 0f).normalized(),
            Vec3(1f, -phi, 0f).normalized(),
            Vec3(0f, -1f, phi).normalized(),
            Vec3(0f, 1f, phi).normalized(),
            Vec3(0f, -1f, -phi).normalized(),
            Vec3(0f, 1f, -phi).normalized(),
            Vec3(phi, 0f, -1f).normalized(),
            Vec3(phi, 0f, 1f).normalized(),
            Vec3(-phi, 0f, -1f).normalized(),
            Vec3(-phi, 0f, 1f).normalized(),
        )

        val edgeThreshold = 1.2f
        val neighbors = Array(12) { ArrayList<Int>(5) }
        for (i in 0 until 12) {
            for (j in 0 until 12) {
                if (i != j && icoVertices[i].distanceTo(icoVertices[j]) < edgeThreshold) {
                    neighbors[i].add(j)
                }
            }
        }

        val icoFaces = ArrayList<IntArray>(20)
        for (i in 0 until 12) {
            for (j in i + 1 until 12) {
                if (icoVertices[i].distanceTo(icoVertices[j]) >= edgeThreshold) continue
                for (k in j + 1 until 12) {
                    if (icoVertices[i].distanceTo(icoVertices[k]) < edgeThreshold &&
                        icoVertices[j].distanceTo(icoVertices[k]) < edgeThreshold
                    ) {
                        val a = icoVertices[i]
                        val b = icoVertices[j]
                        val c = icoVertices[k]
                        val ab = Vec3(b.x - a.x, b.y - a.y, b.z - a.z)
                        val ac = Vec3(c.x - a.x, c.y - a.y, c.z - a.z)
                        val normal = ab.cross(ac)
                        if (normal.dot(a) >= 0f) {
                            icoFaces.add(intArrayOf(i, j, k))
                        } else {
                            icoFaces.add(intArrayOf(i, k, j))
                        }
                    }
                }
            }
        }

        val vertsList = ArrayList<Float>(12000)
        val uvsList = ArrayList<Float>(8000)
        val idxList = ArrayList<Short>(6000)

        fun addSubdividedPanel(
            center: Vec3,
            corners: List<Vec3>,
            uvCenterU: Float,
            uvCenterV: Float,
            uvRadius: Float,
            uvStartAngleRad: Double,
        ) {
            val sides = corners.size
            val cornerU = FloatArray(sides)
            val cornerV = FloatArray(sides)
            for (s in 0 until sides) {
                val angle = uvStartAngleRad + ((2.0 * PI * s) / sides)
                cornerU[s] = uvCenterU + (uvRadius * cos(angle).toFloat())
                cornerV[s] = uvCenterV + (uvRadius * sin(angle).toFloat())
            }

            val n = PANEL_SUBDIVISIONS
            for (s in 0 until sides) {
                val next = (s + 1) % sides
                val c0 = corners[s]
                val c1 = corners[next]
                val u0 = cornerU[s]
                val v0 = cornerV[s]
                val u1 = cornerU[next]
                val v1 = cornerV[next]

                val rowStarts = IntArray(n + 1)
                for (row in 0..n) {
                    rowStarts[row] = vertsList.size / 3
                    val radialT = row.toFloat() / n
                    val cols = row + 1
                    for (col in 0 until cols) {
                        val edgeT = if (row == 0) 0.0f else col.toFloat() / row
                        val wCenter = 1.0f - radialT
                        val w0 = radialT * (1.0f - edgeT)
                        val w1 = radialT * edgeT

                        val px = (wCenter * center.x) + (w0 * c0.x) + (w1 * c1.x)
                        val py = (wCenter * center.y) + (w0 * c0.y) + (w1 * c1.y)
                        val pz = (wCenter * center.z) + (w0 * c0.z) + (w1 * c1.z)
                        val p = Vec3(px, py, pz).normalized()

                        vertsList.add(p.x)
                        vertsList.add(p.y)
                        vertsList.add(p.z)

                        uvsList.add((wCenter * uvCenterU) + (w0 * u0) + (w1 * u1))
                        uvsList.add((wCenter * uvCenterV) + (w0 * v0) + (w1 * v1))
                    }
                }

                for (row in 0 until n) {
                    val topStart = rowStarts[row]
                    val botStart = rowStarts[row + 1]
                    for (col in 0..row) {
                        val t0 = (topStart + col).toShort()
                        val b0 = (botStart + col).toShort()
                        val b1 = (botStart + col + 1).toShort()
                        idxList.add(t0)
                        idxList.add(b0)
                        idxList.add(b1)

                        if (col < row) {
                            val t1 = (topStart + col + 1).toShort()
                            idxList.add(t0)
                            idxList.add(b1)
                            idxList.add(t1)
                        }
                    }
                }
            }
        }

        // 12 black pentagons
        for (i in 0 until 12) {
            val center = icoVertices[i]
            val nbrs = neighbors[i]
            val ref = if (abs(center.y) < 0.9f) Vec3(0f, 1f, 0f) else Vec3(1f, 0f, 0f)
            val tangentX = ref.cross(center).normalized()
            val tangentY = center.cross(tangentX).normalized()

            val sortedNbrs = nbrs.sortedBy { nIdx ->
                val v = icoVertices[nIdx]
                atan2(v.dot(tangentY).toDouble(), v.dot(tangentX).toDouble())
            }

            val pentagonCorners = sortedNbrs.map { nIdx ->
                center.lerpNormalized(icoVertices[nIdx], 1.0f / 3.0f)
            }

            addSubdividedPanel(
                center = center,
                corners = pentagonCorners,
                uvCenterU = BLACK_PANEL_CENTER_U,
                uvCenterV = BLACK_PANEL_CENTER_V,
                uvRadius = BLACK_PANEL_UV_RADIUS,
                uvStartAngleRad = -PI / 2.0,
            )
        }

        // 20 white hexagons
        for (face in icoFaces) {
            val a = icoVertices[face[0]]
            val b = icoVertices[face[1]]
            val c = icoVertices[face[2]]
            val center = Vec3(a.x + b.x + c.x, a.y + b.y + c.y, a.z + b.z + c.z).normalized()

            val hexCorners = listOf(
                a.lerpNormalized(b, 1.0f / 3.0f),
                a.lerpNormalized(b, 2.0f / 3.0f),
                b.lerpNormalized(c, 1.0f / 3.0f),
                b.lerpNormalized(c, 2.0f / 3.0f),
                c.lerpNormalized(a, 1.0f / 3.0f),
                c.lerpNormalized(a, 2.0f / 3.0f),
            )

            addSubdividedPanel(
                center = center,
                corners = hexCorners,
                uvCenterU = WHITE_PANEL_CENTER_U,
                uvCenterV = WHITE_PANEL_CENTER_V,
                uvRadius = WHITE_PANEL_UV_RADIUS,
                uvStartAngleRad = -PI / 2.0,
            )
        }

        val vertsArray = FloatArray(vertsList.size) { vertsList[it] }
        val uvsArray = FloatArray(uvsList.size) { uvsList[it] }
        val indicesArray = ShortArray(idxList.size) { idxList[it] }

        val verticesBuffer = createFloatBuffer(vertsArray)
        val normalsBuffer = createFloatBuffer(vertsArray)
        val texCoordsBuffer = createFloatBuffer(uvsArray)
        val indicesBuffer = ByteBuffer.allocateDirect(indicesArray.size * 2)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .apply {
                put(indicesArray)
                position(0)
            }

        return SphereMesh(verticesBuffer, normalsBuffer, texCoordsBuffer, indicesBuffer, indicesArray.size)
    }

    private fun createFloatBuffer(values: FloatArray): FloatBuffer {
        val buffer = ByteBuffer.allocateDirect(values.size * 4)
        buffer.order(ByteOrder.nativeOrder())
        return buffer.asFloatBuffer().apply {
            put(values)
            position(0)
        }
    }

    private fun loadTexture(
        gl: GL10,
        drawableResId: Int,
        potWidth: Int,
        potHeight: Int,
        wrapS: Int = GL10.GL_CLAMP_TO_EDGE,
        wrapT: Int = GL10.GL_CLAMP_TO_EDGE,
    ): Int {
        val options = BitmapFactory.Options().apply { inScaled = false }
        val rawBitmap = BitmapFactory.decodeResource(context.resources, drawableResId, options)
            ?: return 0

        val uploadBitmap = if (rawBitmap.width != potWidth || rawBitmap.height != potHeight) {
            rawBitmap.scale(potWidth, potHeight, filter = true).also {
                rawBitmap.recycle()
            }
        } else {
            rawBitmap
        }

        val textureId = uploadBitmapAsTexture(gl, uploadBitmap, wrapS, wrapT)
        uploadBitmap.recycle()
        return textureId
    }

    private fun createSoftDiscTexture(gl: GL10, coreRadius: Float, power: Float): Int {
        val size = 64
        val bitmap = createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val half = size * 0.5f

        for (y in 0 until size) {
            val dy = ((y + 0.5f) - half) / half
            for (x in 0 until size) {
                val dx = ((x + 0.5f) - half) / half
                val r = hypot(dx, dy)
                val alphaFactor = when {
                    r >= 1.0f -> 0.0f
                    r <= coreRadius -> 1.0f
                    else -> {
                        val t = ((r - coreRadius) / (1.0f - coreRadius)).coerceIn(0.0f, 1.0f)
                        val smooth = 1.0f - (t * t * (3.0f - (2.0f * t)))
                        if (power == 1.0f) smooth else smooth * smooth
                    }
                }
                val alpha = (alphaFactor * 255.0f).roundToInt().coerceIn(0, 255)
                bitmap[x, y] = Color.argb(alpha, 255, 255, 255)
            }
        }

        val textureId = uploadBitmapAsTexture(
            gl,
            bitmap,
            GL10.GL_CLAMP_TO_EDGE,
            GL10.GL_CLAMP_TO_EDGE,
        )
        bitmap.recycle()
        return textureId
    }

    private fun uploadBitmapAsTexture(
        gl: GL10,
        bitmap: Bitmap,
        wrapS: Int,
        wrapT: Int,
    ): Int {
        val textureIds = IntArray(1)
        gl.glGenTextures(1, textureIds, 0)
        val textureId = textureIds[0]

        gl.glBindTexture(GL10.GL_TEXTURE_2D, textureId)
        gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_MIN_FILTER, GL10.GL_LINEAR.toFloat())
        gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_MAG_FILTER, GL10.GL_LINEAR.toFloat())
        gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_WRAP_S, wrapS.toFloat())
        gl.glTexParameterf(GL10.GL_TEXTURE_2D, GL10.GL_TEXTURE_WRAP_T, wrapT.toFloat())

        GLUtils.texImage2D(GL10.GL_TEXTURE_2D, 0, bitmap, 0)
        return textureId
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        if (gl == null) return
        gl.glClearColor(0.0f, 0.45f, 0.0f, 1.0f)
        gl.glShadeModel(GL10.GL_SMOOTH)
        gl.glHint(GL10.GL_PERSPECTIVE_CORRECTION_HINT, GL10.GL_NICEST)

        gl.glLightModelfv(GL10.GL_LIGHT_MODEL_AMBIENT, globalAmbient, 0)
        for (lightId in lightIds) {
            gl.glEnable(lightId)
            gl.glLightfv(lightId, GL10.GL_AMBIENT, lightAmbient, 0)
            gl.glLightfv(lightId, GL10.GL_DIFFUSE, lightDiffuse, 0)
            gl.glLightfv(lightId, GL10.GL_SPECULAR, lightSpecular, 0)
            gl.glLightf(lightId, GL10.GL_CONSTANT_ATTENUATION, 0.55f)
            gl.glLightf(lightId, GL10.GL_LINEAR_ATTENUATION, 0.22f)
            gl.glLightf(lightId, GL10.GL_QUADRATIC_ATTENUATION, 0.28f)
        }

        grassTextureId = loadTexture(gl, R.drawable.tekstura_murawa, 512, 256)
        ballTextureId = loadTexture(gl, R.drawable.tekstura_pilka, 256, 256)
        shadowDiscTextureId = createSoftDiscTexture(gl, coreRadius = 0.74f, power = 1.0f)
        floodlightGlowTextureId = createSoftDiscTexture(gl, coreRadius = 0.0f, power = 2.0f)

        lastFrameTimeNs = 0L
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        if ((gl == null) || (width <= 0) || (height <= 0)) return

        surfaceWidth = width
        surfaceHeight = height

        gl.glViewport(0, 0, width, height)

        val aspectRatio = width.toFloat() / height.toFloat()
        halfWidth = aspectRatio
        halfHeight = 1.0f

        gl.glMatrixMode(GL10.GL_PROJECTION)
        gl.glLoadIdentity()
        gl.glOrthof(-halfWidth, halfWidth, -halfHeight, halfHeight, -4.0f, 4.0f)

        gl.glMatrixMode(GL10.GL_MODELVIEW)
        gl.glLoadIdentity()

        val worldWidth = 2.0f * halfWidth
        val worldHeight = 2.0f * halfHeight
        val longerEdge = max(worldWidth, worldHeight)

        // Radius = 10% of the longer edge of the screen
        ballRadius = BALL_RADIUS_RATIO * longerEdge

        val maxX = max(0.0f, halfWidth - ballRadius)
        val maxY = max(0.0f, halfHeight - ballRadius)
        for (ball in balls) {
            ball.x = ball.x.coerceIn(-maxX, maxX)
            ball.y = ball.y.coerceIn(-maxY, maxY)
        }
        notifyBallsPositions()
    }

    override fun onDrawFrame(gl: GL10?) {
        if (gl == null) return

        updatePhysics()
        notifyBallsPositions()

        gl.glClear(GL10.GL_COLOR_BUFFER_BIT or GL10.GL_DEPTH_BUFFER_BIT)
        gl.glMatrixMode(GL10.GL_MODELVIEW)

        drawGrassBackground(gl)
        drawFloodlightShadowsAndCornerGlows(gl)
        drawBalls3D(gl)
    }

    private fun updateFloodlightPositions() {
        val offset = FLOODLIGHT_CORNER_OFFSET_RATIO * ballRadius
        val lx = halfWidth + offset
        val ly = halfHeight + offset

        floodlightX[0] = -lx
        floodlightY[0] = ly
        floodlightX[1] = lx
        floodlightY[1] = ly
        floodlightX[2] = -lx
        floodlightY[2] = -ly
        floodlightX[3] = lx
        floodlightY[3] = -ly
    }

    private fun drawGrassBackground(gl: GL10) {
        if (grassTextureId == 0) return

        gl.glDisable(GL10.GL_DEPTH_TEST)
        gl.glDisable(GL10.GL_LIGHTING)
        gl.glDisable(GL10.GL_BLEND)
        gl.glDisable(GL10.GL_CULL_FACE)

        gl.glEnable(GL10.GL_TEXTURE_2D)
        gl.glTexEnvf(GL10.GL_TEXTURE_ENV, GL10.GL_TEXTURE_ENV_MODE, GL10.GL_REPLACE.toFloat())
        gl.glColor4f(1.0f, 1.0f, 1.0f, 1.0f)

        gl.glEnableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glEnableClientState(GL10.GL_TEXTURE_COORD_ARRAY)

        gl.glLoadIdentity()
        gl.glScalef(halfWidth, halfHeight, 1.0f)
        gl.glBindTexture(GL10.GL_TEXTURE_2D, grassTextureId)
        gl.glVertexPointer(3, GL10.GL_FLOAT, 0, quadVerticesBuffer)
        gl.glTexCoordPointer(2, GL10.GL_FLOAT, 0, quadTexCoordsBuffer)
        gl.glDrawArrays(GL10.GL_TRIANGLE_STRIP, 0, 4)

        gl.glDisableClientState(GL10.GL_TEXTURE_COORD_ARRAY)
        gl.glDisableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glDisable(GL10.GL_TEXTURE_2D)
    }

    private fun drawFloodlightShadowsAndCornerGlows(gl: GL10) {
        if (shadowDiscTextureId == 0) return

        updateFloodlightPositions()

        gl.glDisable(GL10.GL_DEPTH_TEST)
        gl.glDisable(GL10.GL_LIGHTING)
        gl.glDisable(GL10.GL_CULL_FACE)
        gl.glEnable(GL10.GL_BLEND)
        gl.glBlendFunc(GL10.GL_SRC_ALPHA, GL10.GL_ONE_MINUS_SRC_ALPHA)
        gl.glEnable(GL10.GL_TEXTURE_2D)
        gl.glTexEnvf(GL10.GL_TEXTURE_ENV, GL10.GL_TEXTURE_ENV_MODE, GL10.GL_MODULATE.toFloat())

        gl.glEnableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glEnableClientState(GL10.GL_TEXTURE_COORD_ARRAY)
        gl.glVertexPointer(3, GL10.GL_FLOAT, 0, quadVerticesBuffer)
        gl.glTexCoordPointer(2, GL10.GL_FLOAT, 0, quadTexCoordsBuffer)

        val lightHeight = FLOODLIGHT_HEIGHT_RATIO * ballRadius
        val deltaZ = max(ballRadius * 0.5f, lightHeight - ballRadius)

        gl.glBindTexture(GL10.GL_TEXTURE_2D, shadowDiscTextureId)

        for (ball in balls) {
            var totalWeight = 0.0f
            for (i in 0..3) {
                val dx = ball.x - floodlightX[i]
                val dy = ball.y - floodlightY[i]
                val dist3D = sqrt((dx * dx) + (dy * dy) + (deltaZ * deltaZ))
                val weight = 1.0f / max(0.25f, dist3D.toDouble().pow(1.6).toFloat())
                floodlightWeight[i] = weight
                totalWeight += weight
            }

            for (i in 0..3) {
                val relativeWeight = floodlightWeight[i] / max(1e-5f, totalWeight)
                val shadowAlpha = (relativeWeight * 0.78f).coerceIn(0.0f, 0.50f)
                if (shadowAlpha < 0.06f) continue

                val dx = ball.x - floodlightX[i]
                val dy = ball.y - floodlightY[i]
                val horizDist = hypot(dx, dy)
                val ux = if (horizDist > 1e-4f) dx / horizDist else 1.0f
                val uy = if (horizDist > 1e-4f) dy / horizDist else 0.0f

                val semiMinor = ballRadius * (0.86f + (0.08f * relativeWeight))
                val elevationFactor = (horizDist / lightHeight).coerceIn(0.35f, 1.35f)
                val semiMajor = ballRadius * (0.98f + (0.45f * elevationFactor) + (0.75f * relativeWeight))
                    .coerceIn(1.08f, 2.05f)

                val offsetFromBall = max(0.0f, semiMajor - (ballRadius * 0.82f))
                val shadowX = ball.x + (ux * offsetFromBall)
                val shadowY = ball.y + (uy * offsetFromBall)
                val shadowAngleDeg = Math.toDegrees(atan2(uy.toDouble(), ux.toDouble())).toFloat()

                gl.glColor4f(0.0f, 0.0f, 0.0f, shadowAlpha)
                gl.glLoadIdentity()
                gl.glTranslatef(shadowX, shadowY, 0.0f)
                gl.glRotatef(shadowAngleDeg, 0.0f, 0.0f, 1.0f)
                gl.glScalef(semiMajor * SHADOW_SOFT_EDGE_SCALE, semiMinor * SHADOW_SOFT_EDGE_SCALE, 1.0f)
                gl.glDrawArrays(GL10.GL_TRIANGLE_STRIP, 0, 4)
            }

            // Tight ambient-occlusion contact shadow directly under each 3D ball
            gl.glColor4f(0.0f, 0.0f, 0.0f, 0.36f)
            gl.glLoadIdentity()
            gl.glTranslatef(ball.x, ball.y, 0.0f)
            gl.glScalef(ballRadius * 0.88f, ballRadius * 0.88f, 1.0f)
            gl.glDrawArrays(GL10.GL_TRIANGLE_STRIP, 0, 4)
        }

        // Subtle warm floodlight glows at the 4 pitch corners
        if (floodlightGlowTextureId != 0) {
            gl.glBindTexture(GL10.GL_TEXTURE_2D, floodlightGlowTextureId)
            val glowRadius = ballRadius * 0.80f
            val cornerMarkersX = floatArrayOf(-halfWidth, halfWidth, -halfWidth, halfWidth)
            val cornerMarkersY = floatArrayOf(halfHeight, halfHeight, -halfHeight, -halfHeight)
            gl.glColor4f(1.0f, 0.98f, 0.85f, 0.45f)
            for (i in 0..3) {
                gl.glLoadIdentity()
                gl.glTranslatef(cornerMarkersX[i], cornerMarkersY[i], 0.0f)
                gl.glScalef(glowRadius, glowRadius, 1.0f)
                gl.glDrawArrays(GL10.GL_TRIANGLE_STRIP, 0, 4)
            }
        }

        gl.glDisableClientState(GL10.GL_TEXTURE_COORD_ARRAY)
        gl.glDisableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glDisable(GL10.GL_TEXTURE_2D)
        gl.glDisable(GL10.GL_BLEND)
    }

    private fun drawBalls3D(gl: GL10) {
        updateFloodlightPositions()

        gl.glEnable(GL10.GL_DEPTH_TEST)
        gl.glDepthFunc(GL10.GL_LEQUAL)
        gl.glEnable(GL10.GL_CULL_FACE)
        gl.glCullFace(GL10.GL_BACK)
        gl.glEnable(GL10.GL_LIGHTING)
        gl.glEnable(GL10.GL_NORMALIZE)

        val lightHeight = FLOODLIGHT_HEIGHT_RATIO * ballRadius
        gl.glLoadIdentity()
        for (i in 0..3) {
            lightPosBuffer[0] = floodlightX[i]
            lightPosBuffer[1] = floodlightY[i]
            lightPosBuffer[2] = lightHeight
            lightPosBuffer[3] = 1.0f
            gl.glLightfv(lightIds[i], GL10.GL_POSITION, lightPosBuffer, 0)
        }

        gl.glMaterialfv(GL10.GL_FRONT_AND_BACK, GL10.GL_AMBIENT, ballMatAmbient, 0)
        gl.glMaterialfv(GL10.GL_FRONT_AND_BACK, GL10.GL_DIFFUSE, ballMatDiffuse, 0)
        gl.glMaterialfv(GL10.GL_FRONT_AND_BACK, GL10.GL_SPECULAR, ballMatSpecular, 0)
        gl.glMaterialf(GL10.GL_FRONT_AND_BACK, GL10.GL_SHININESS, 28.0f)

        gl.glEnableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glEnableClientState(GL10.GL_NORMAL_ARRAY)
        gl.glVertexPointer(3, GL10.GL_FLOAT, 0, sphereVerticesBuffer)
        gl.glNormalPointer(GL10.GL_FLOAT, 0, sphereNormalsBuffer)

        if (ballTextureId != 0) {
            gl.glEnable(GL10.GL_TEXTURE_2D)
            gl.glTexEnvf(GL10.GL_TEXTURE_ENV, GL10.GL_TEXTURE_ENV_MODE, GL10.GL_MODULATE.toFloat())
            gl.glBindTexture(GL10.GL_TEXTURE_2D, ballTextureId)
            gl.glEnableClientState(GL10.GL_TEXTURE_COORD_ARRAY)
            gl.glTexCoordPointer(2, GL10.GL_FLOAT, 0, sphereTexCoordsBuffer)
        }

        for (ball in balls) {
            gl.glLoadIdentity()
            gl.glTranslatef(ball.x, ball.y, ballRadius)
            gl.glMultMatrixf(ball.rotationMatrix, 0)
            gl.glScalef(ballRadius, ballRadius, ballRadius)
            gl.glDrawElements(GL10.GL_TRIANGLES, sphereIndexCount, GL10.GL_UNSIGNED_SHORT, sphereIndicesBuffer)
        }

        if (ballTextureId != 0) {
            gl.glDisableClientState(GL10.GL_TEXTURE_COORD_ARRAY)
            gl.glDisable(GL10.GL_TEXTURE_2D)
        }
        gl.glDisableClientState(GL10.GL_NORMAL_ARRAY)
        gl.glDisableClientState(GL10.GL_VERTEX_ARRAY)
        gl.glDisable(GL10.GL_NORMALIZE)
        gl.glDisable(GL10.GL_LIGHTING)
        gl.glDisable(GL10.GL_CULL_FACE)
        gl.glDisable(GL10.GL_DEPTH_TEST)
    }

    private fun notifyBallsPositions() {
        val callback = onBallsPositionsChanged ?: return
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return

        val centers = FloatArray(balls.size * 2)
        val invWorldW = 1.0f / (2.0f * halfWidth)
        val invWorldH = 1.0f / (2.0f * halfHeight)
        for (i in balls.indices) {
            val ball = balls[i]
            centers[i * 2] = ((ball.x + halfWidth) * invWorldW) * surfaceWidth
            centers[(i * 2) + 1] = ((halfHeight - ball.y) * invWorldH) * surfaceHeight
        }
        val radiusPx = (ballRadius * invWorldH) * surfaceHeight
        callback(centers, radiusPx)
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
        if (deltaSec <= 0.0f) return

        val normX = normalizeTilt(tiltX)
        val normY = normalizeTilt(tiltY)
        val tiltMag = hypot(normX, normY)

        val worldWidth = 2.0f * halfWidth
        val maxAccel = MAX_ACCEL_SCREEN_WIDTHS_PER_SEC2 * worldWidth
        val maxSpeed = MAX_SPEED_SCREEN_WIDTHS_PER_SEC * worldWidth
        val maxX = max(0.0f, halfWidth - ballRadius)
        val maxY = max(0.0f, halfHeight - ballRadius)
        val minBounceSpeed = MIN_BOUNCE_SPEED_RATIO * maxSpeed
        val ballRestitutionThreshold = BALL_RESTITUTION_THRESHOLD_RATIO * maxSpeed
        val minBallCenterDist = 2.0f * ballRadius
        val minBallCenterDistSq = minBallCenterDist * minBallCenterDist
        val toppleContactDist = ballRadius * TOPPLING_CONTACT_FACTOR
        val toppleContactDistSq = toppleContactDist * toppleContactDist
        val subDt = deltaSec / PHYSICS_SUBSTEPS
        val hasMultipleBalls = balls.size > 1

        // Snapshot frame start positions and clear per-frame edge impact accumulator
        for (ball in balls) {
            ball.prevX = ball.x
            ball.prevY = ball.y
            ball.frameMaxImpactSpeed = 0.0f
        }

        val gx = normX * maxAccel
        val gy = normY * maxAccel
        val gMag = hypot(gx, gy)
        val gHatX = if (gMag > 1e-5f) gx / gMag else 0.0f
        val gHatY = if (gMag > 1e-5f) gy / gMag else 0.0f

        repeat(PHYSICS_SUBSTEPS) {
            // 1. Integrate acceleration, subtle grass variation, damping, and motion
            for (ball in balls) {
                var ax = gx * ball.accelScale
                var ay = gy * ball.accelScale

                // Subtle spatial grass micro-deflection when multiple balls are rolling so they diverge organically
                if (hasMultipleBalls && tiltMag > 0.0f) {
                    val turfWave = sin((ball.x * 3.1f) + (ball.y * 2.7f) + ball.turfPhase) *
                        cos((ball.x * 1.9f) - (ball.y * 3.5f) - (ball.turfPhase * 0.7f))
                    val lateralStrength = gMag * TURF_CURL_STRENGTH * turfWave
                    ax += -gHatY * lateralStrength
                    ay += gHatX * lateralStrength
                }

                ball.vx += ax * subDt
                ball.vy += ay * subDt

                val damping = exp(-FRICTION * ball.frictionScale * subDt)
                ball.vx *= damping
                ball.vy *= damping

                if (normX == 0.0f && abs(ball.vx) < STOP_VELOCITY_THRESHOLD) {
                    ball.vx = 0.0f
                }
                if (normY == 0.0f && abs(ball.vy) < STOP_VELOCITY_THRESHOLD) {
                    ball.vy = 0.0f
                }

                val speed = hypot(ball.vx, ball.vy)
                if (speed > maxSpeed) {
                    val scale = maxSpeed / speed
                    ball.vx *= scale
                    ball.vy *= scale
                }

                ball.x += ball.vx * subDt
                ball.y += ball.vy * subDt
            }

            // 2. Natural toppling for stacked balls (unstable equilibrium on round spheres)
            if (hasMultipleBalls && gMag > 0.05f * maxAccel) {
                applyStackToppling(
                    gx = gx,
                    gy = gy,
                    gMag = gMag,
                    gHatX = gHatX,
                    gHatY = gHatY,
                    subDt = subDt,
                    toppleContactDistSq = toppleContactDistSq,
                    maxX = maxX,
                    maxY = maxY,
                )
            }

            // 3. Iteratively resolve ball-to-ball collisions (no score/sound) and edge bounces (score/sound)
            repeat(COLLISION_SOLVER_ITERATIONS) {
                val count = balls.size
                for (i in 0 until count) {
                    val a = balls[i]
                    for (j in i + 1 until count) {
                        val b = balls[j]
                        val dx = b.x - a.x
                        val dy = b.y - a.y
                        val distSq = (dx * dx) + (dy * dy)
                        if (distSq < minBallCenterDistSq) {
                            val dist = sqrt(distSq)
                            val nx: Float
                            val ny: Float
                            if (dist > 1e-5f) {
                                nx = dx / dist
                                ny = dy / dist
                            } else {
                                nx = 1.0f
                                ny = 0.0f
                            }

                            // Mass-weighted positional separation
                            val overlap = minBallCenterDist - dist
                            val invMassSum = a.invMass + b.invMass
                            val ratioA = a.invMass / invMassSum
                            val ratioB = b.invMass / invMassSum
                            a.x -= nx * overlap * ratioA
                            a.y -= ny * overlap * ratioA
                            b.x += nx * overlap * ratioB
                            b.y += ny * overlap * ratioB

                            // Elastic/semi-elastic normal impulse + mild tangential friction (no score/sound)
                            val relVx = b.vx - a.vx
                            val relVy = b.vy - a.vy
                            val velAlongNormal = (relVx * nx) + (relVy * ny)
                            if (velAlongNormal < 0.0f) {
                                val restitution = if (-velAlongNormal > ballRestitutionThreshold) {
                                    BALL_BALL_RESTITUTION
                                } else {
                                    0.0f
                                }
                                val impulseMag = (-(1.0f + restitution) * velAlongNormal) / invMassSum
                                val impX = impulseMag * nx
                                val impY = impulseMag * ny
                                a.vx -= impX * a.invMass
                                a.vy -= impY * a.invMass
                                b.vx += impX * b.invMass
                                b.vy += impY * b.invMass

                                // Subtle tangential friction on glancing hits
                                val tx = -ny
                                val ty = nx
                                val velAlongTangent = (relVx * tx) + (relVy * ty)
                                val maxFrictionImpulse = impulseMag * BALL_BALL_TANGENTIAL_FRICTION
                                val rawFrictionImpulse = (-velAlongTangent) / invMassSum
                                val frictionImpulse = rawFrictionImpulse.coerceIn(
                                    -maxFrictionImpulse,
                                    maxFrictionImpulse,
                                )
                                a.vx -= frictionImpulse * tx * a.invMass
                                a.vy -= frictionImpulse * ty * a.invMass
                                b.vx += frictionImpulse * tx * b.invMass
                                b.vy += frictionImpulse * ty * b.invMass
                            }
                        }
                    }
                }

                // Edge collisions for every ball (every ball scores points & triggers feedback on edge hits)
                for (ball in balls) {
                    if (ball.x >= maxX) {
                        ball.x = maxX
                        if (ball.vx > 0.0f) {
                            val hitSpeed = ball.vx
                            if (hitSpeed >= minBounceSpeed) {
                                ball.vx = -hitSpeed * ball.edgeRestitution
                                ball.frameMaxImpactSpeed = max(ball.frameMaxImpactSpeed, hitSpeed)
                                ball.touchingRight = false
                            } else {
                                if (!ball.touchingRight && hitSpeed >= STOP_VELOCITY_THRESHOLD) {
                                    ball.frameMaxImpactSpeed = max(ball.frameMaxImpactSpeed, hitSpeed)
                                }
                                ball.touchingRight = true
                                ball.vx = 0.0f
                            }
                        }
                    } else if (ball.x < maxX - EDGE_RELEASE_MARGIN) {
                        ball.touchingRight = false
                    }

                    if (ball.x <= -maxX) {
                        ball.x = -maxX
                        if (ball.vx < 0.0f) {
                            val hitSpeed = -ball.vx
                            if (hitSpeed >= minBounceSpeed) {
                                ball.vx = hitSpeed * ball.edgeRestitution
                                ball.frameMaxImpactSpeed = max(ball.frameMaxImpactSpeed, hitSpeed)
                                ball.touchingLeft = false
                            } else {
                                if (!ball.touchingLeft && hitSpeed >= STOP_VELOCITY_THRESHOLD) {
                                    ball.frameMaxImpactSpeed = max(ball.frameMaxImpactSpeed, hitSpeed)
                                }
                                ball.touchingLeft = true
                                ball.vx = 0.0f
                            }
                        }
                    } else if (ball.x > -maxX + EDGE_RELEASE_MARGIN) {
                        ball.touchingLeft = false
                    }

                    if (ball.y >= maxY) {
                        ball.y = maxY
                        if (ball.vy > 0.0f) {
                            val hitSpeed = ball.vy
                            if (hitSpeed >= minBounceSpeed) {
                                ball.vy = -hitSpeed * ball.edgeRestitution
                                ball.frameMaxImpactSpeed = max(ball.frameMaxImpactSpeed, hitSpeed)
                                ball.touchingTop = false
                            } else {
                                if (!ball.touchingTop && hitSpeed >= STOP_VELOCITY_THRESHOLD) {
                                    ball.frameMaxImpactSpeed = max(ball.frameMaxImpactSpeed, hitSpeed)
                                }
                                ball.touchingTop = true
                                ball.vy = 0.0f
                            }
                        }
                    } else if (ball.y < maxY - EDGE_RELEASE_MARGIN) {
                        ball.touchingTop = false
                    }

                    if (ball.y <= -maxY) {
                        ball.y = -maxY
                        if (ball.vy < 0.0f) {
                            val hitSpeed = -ball.vy
                            if (hitSpeed >= minBounceSpeed) {
                                ball.vy = hitSpeed * ball.edgeRestitution
                                ball.frameMaxImpactSpeed = max(ball.frameMaxImpactSpeed, hitSpeed)
                                ball.touchingBottom = false
                            } else {
                                if (!ball.touchingBottom && hitSpeed >= STOP_VELOCITY_THRESHOLD) {
                                    ball.frameMaxImpactSpeed = max(ball.frameMaxImpactSpeed, hitSpeed)
                                }
                                ball.touchingBottom = true
                                ball.vy = 0.0f
                            }
                        }
                    } else if (ball.y > -maxY + EDGE_RELEASE_MARGIN) {
                        ball.touchingBottom = false
                    }
                }
            }
        }

        // 4. Fire edge-hit feedback once per ball per frame and apply true 3D rolling rotation
        for (ball in balls) {
            if (ball.frameMaxImpactSpeed > 0.0f && maxSpeed > 0.0f) {
                val intensity = (ball.frameMaxImpactSpeed / maxSpeed).coerceIn(0.25f, 1.0f)
                onEdgeHit?.invoke(intensity)
            }
            ball.applyRollingRotation3D(ball.x - ball.prevX, ball.y - ball.prevY, ballRadius)
        }
    }

    /**
     * Simulates natural unstable equilibrium for round spheres stacked along the tilt direction.
     * - Off-center balls accelerate smoothly down the curved shoulder of the lower ball (or wedge two loose lower balls apart).
     * - Dead-center vertical towers (e.g. 2-3 balls stacked directly on top of each other) break symmetry and topple sideways
     *   away from any blocking wall instead of balancing stiffly.
     * - Balls nestled symmetrically in a braced 2-ball pyramid valley have opposing slope forces that cancel cleanly.
     */
    private fun applyStackToppling(
        gx: Float,
        gy: Float,
        gMag: Float,
        gHatX: Float,
        gHatY: Float,
        subDt: Float,
        toppleContactDistSq: Float,
        maxX: Float,
        maxY: Float,
    ) {
        val count = balls.size
        val wallMargin = ballRadius * 0.18f

        for (i in 0 until count) {
            val a = balls[i]
            for (j in i + 1 until count) {
                val b = balls[j]
                val dx = b.x - a.x
                val dy = b.y - a.y
                val distSq = (dx * dx) + (dy * dy)
                if (distSq >= toppleContactDistSq || distSq <= 1e-8f) continue

                val invDist = 1.0f / sqrt(distSq)
                val nx = dx * invDist
                val ny = dy * invDist

                // Align < 0 means B is uphill/on top of A; align > 0 means A is uphill/on top of B
                val align = (nx * gHatX) + (ny * gHatY)
                val absAlign = abs(align)
                if (absAlign < 0.50f) continue

                val upper: Ball
                val lower: Ball
                val upNx: Float
                val upNy: Float
                if (align < 0.0f) {
                    upper = b
                    lower = a
                    upNx = nx
                    upNy = ny
                } else {
                    upper = a
                    lower = b
                    upNx = -nx
                    upNy = -ny
                }

                // Unit tangent perpendicular to the contact normal
                val tx = -upNy
                val ty = upNx
                val gTangent = (gx * tx) + (gy * ty)
                val relVt = ((upper.vx - lower.vx) * tx) + ((upper.vy - lower.vy) * ty)

                // 1. Real downhill slope roll-off along the lower ball's curvature
                var tangentAccel = gTangent * 0.65f

                // 2. Unstable-equilibrium symmetry breaker when nearly dead-center stacked (within ~25 deg of vertical)
                if (absAlign > 0.90f) {
                    val instability = ((absAlign - 0.90f) / 0.10f).coerceIn(0.0f, 1.0f)
                    var tipSign = when {
                        abs(gTangent) > 0.04f * gMag -> if (gTangent > 0.0f) 1.0f else -1.0f
                        abs(relVt) > 0.02f -> if (relVt > 0.0f) 1.0f else -1.0f
                        else -> upper.toppleBias
                    }

                    // If tipping directly into a pitch wall that the upper ball is pressed against, tip away into the pitch
                    val candX = tx * tipSign
                    val candY = ty * tipSign
                    val blockedByWall =
                        (upper.x >= maxX - wallMargin && candX > 0.25f) ||
                        (upper.x <= -maxX + wallMargin && candX < -0.25f) ||
                        (upper.y >= maxY - wallMargin && candY > 0.25f) ||
                        (upper.y <= -maxY + wallMargin && candY < -0.25f)
                    if (blockedByWall) {
                        tipSign = -tipSign
                    }

                    tangentAccel += tipSign * gMag * (0.45f + (0.75f * instability))
                }

                val dv = tangentAccel * subDt
                upper.vx += tx * dv
                upper.vy += ty * dv
                // Reaction push on the lower ball so towers buckle naturally and loose lower balls can wedge apart
                lower.vx -= tx * dv * 0.45f
                lower.vy -= ty * dv * 0.45f
            }
        }
    }
}
