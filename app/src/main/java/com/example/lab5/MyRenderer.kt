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

/* Implementation of a renderer - seamless 3D truncated-icosahedron soccer ball with 4 corner stadium floodlights */

class MyRenderer(
    private val context: Context,
    private val onEdgeHit: ((impactIntensity: Float) -> Unit)? = null,
    private val onBallPositionChanged: ((centerXPx: Float, centerYPx: Float, radiusPx: Float) -> Unit)? = null,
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
        private const val MIN_BOUNCE_SPEED_RATIO = 0.10f // settle cleanly below 10% of maxSpeed to avoid micro-jitter
        private const val STOP_VELOCITY_THRESHOLD = 0.02f
        private const val EDGE_RELEASE_MARGIN = 0.01f
        private const val MAX_DELTA_TIME_SEC = 0.05f

        // Stadium floodlights mounted in the 4 corners of the pitch
        private const val FLOODLIGHT_CORNER_OFFSET_RATIO = 0.55f
        private const val FLOODLIGHT_HEIGHT_RATIO = 3.2f
        private const val SHADOW_SOFT_EDGE_SCALE = 1.12f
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

    // Ball physics state (starts stationary at screen center)
    private var ballX = 0.0f
    private var ballY = 0.0f
    private var velocityX = 0.0f
    private var velocityY = 0.0f

    // True 3D orientation stored as a unit quaternion (x, y, z, w) for natural 360-degree rolling
    private var rotQx = 0.0f
    private var rotQy = 0.0f
    private var rotQz = 0.0f
    private var rotQw = 1.0f
    private val ballRotationMatrix = FloatArray(16)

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

        updateRotationMatrixFromQuaternion()
    }

    fun setTiltInput(tx: Float, ty: Float) {
        tiltX = tx
        tiltY = ty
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

        // Edge length on a unit-circumradius icosahedron is ~1.0515; use 1.2f threshold to discover all 30 edges
        val edgeThreshold = 1.2f
        val neighbors = Array(12) { ArrayList<Int>(5) }
        for (i in 0 until 12) {
            for (j in 0 until 12) {
                if (i != j && icoVertices[i].distanceTo(icoVertices[j]) < edgeThreshold) {
                    neighbors[i].add(j)
                }
            }
        }

        // Collect all 20 unique icosahedron faces with outward CCW winding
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

                // Build a triangular grid of (n + 1) rows from panel center to outer edge (c0 -> c1)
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

        // 12 black pentagons centered on the 12 icosahedron vertices
        for (i in 0 until 12) {
            val center = icoVertices[i]
            val nbrs = neighbors[i]
            // Build local tangent frame around center to sort its 5 neighbors CCW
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

        // 20 white hexagons centered on the 20 icosahedron faces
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
        // On a unit sphere centered at the origin, vertex positions are also exact outward unit normals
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

        // Configure global ambient and 4 corner stadium floodlights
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

        // Use orthographic projection scaled by aspect ratio with ample Z depth for the 3D sphere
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

        drawGrassBackground(gl)
        drawFloodlightShadowsAndCornerGlows(gl)
        drawBall3D(gl)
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

        // Compute relative floodlight weights (smooth 1/d^1.6 falloff so center shows a crisp 4-shadow
        // stadium cross while moving toward a corner lets that corner's shadow dominate cleanly)
        var totalWeight = 0.0f
        for (i in 0..3) {
            val dx = ballX - floodlightX[i]
            val dy = ballY - floodlightY[i]
            val dist3D = sqrt((dx * dx) + (dy * dy) + (deltaZ * deltaZ))
            val weight = 1.0f / max(0.25f, dist3D.toDouble().pow(1.6).toFloat())
            floodlightWeight[i] = weight
            totalWeight += weight
        }

        gl.glBindTexture(GL10.GL_TEXTURE_2D, shadowDiscTextureId)

        for (i in 0..3) {
            val relativeWeight = floodlightWeight[i] / max(1e-5f, totalWeight)
            val shadowAlpha = (relativeWeight * 0.78f).coerceIn(0.0f, 0.50f)
            if (shadowAlpha < 0.06f) continue

            val dx = ballX - floodlightX[i]
            val dy = ballY - floodlightY[i]
            val horizDist = hypot(dx, dy)
            val ux = if (horizDist > 1e-4f) dx / horizDist else 1.0f
            val uy = if (horizDist > 1e-4f) dy / horizDist else 0.0f

            // Grounded elliptical shadow: tight width matching the ball, anchored under the ball,
            // stretching cleanly AWAY from floodlight i according to relative proximity and elevation
            val semiMinor = ballRadius * (0.86f + (0.08f * relativeWeight))
            val elevationFactor = (horizDist / lightHeight).coerceIn(0.35f, 1.35f)
            val semiMajor = ballRadius * (0.98f + (0.45f * elevationFactor) + (0.75f * relativeWeight))
                .coerceIn(1.08f, 2.05f)

            // Keep near edge anchored right under the ball's contact point (distance ~0.82 * R behind center)
            val offsetFromBall = max(0.0f, semiMajor - (ballRadius * 0.82f))
            val shadowX = ballX + (ux * offsetFromBall)
            val shadowY = ballY + (uy * offsetFromBall)
            val shadowAngleDeg = Math.toDegrees(atan2(uy.toDouble(), ux.toDouble())).toFloat()

            gl.glColor4f(0.0f, 0.0f, 0.0f, shadowAlpha)
            gl.glLoadIdentity()
            gl.glTranslatef(shadowX, shadowY, 0.0f)
            gl.glRotatef(shadowAngleDeg, 0.0f, 0.0f, 1.0f)
            gl.glScalef(semiMajor * SHADOW_SOFT_EDGE_SCALE, semiMinor * SHADOW_SOFT_EDGE_SCALE, 1.0f)
            gl.glDrawArrays(GL10.GL_TRIANGLE_STRIP, 0, 4)
        }

        // Tight ambient-occlusion contact shadow directly under the 3D ball
        gl.glColor4f(0.0f, 0.0f, 0.0f, 0.36f)
        gl.glLoadIdentity()
        gl.glTranslatef(ballX, ballY, 0.0f)
        gl.glScalef(ballRadius * 0.88f, ballRadius * 0.88f, 1.0f)
        gl.glDrawArrays(GL10.GL_TRIANGLE_STRIP, 0, 4)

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

    private fun drawBall3D(gl: GL10) {
        updateFloodlightPositions()

        gl.glEnable(GL10.GL_DEPTH_TEST)
        gl.glDepthFunc(GL10.GL_LEQUAL)
        gl.glEnable(GL10.GL_CULL_FACE)
        gl.glCullFace(GL10.GL_BACK)
        gl.glEnable(GL10.GL_LIGHTING)
        gl.glEnable(GL10.GL_NORMALIZE)

        // Position the 4 stadium point lights in world space matching the shadow casters
        val lightHeight = FLOODLIGHT_HEIGHT_RATIO * ballRadius
        gl.glLoadIdentity()
        for (i in 0..3) {
            lightPosBuffer[0] = floodlightX[i]
            lightPosBuffer[1] = floodlightY[i]
            lightPosBuffer[2] = lightHeight
            lightPosBuffer[3] = 1.0f // positional point light
            gl.glLightfv(lightIds[i], GL10.GL_POSITION, lightPosBuffer, 0)
        }

        gl.glMaterialfv(GL10.GL_FRONT_AND_BACK, GL10.GL_AMBIENT, ballMatAmbient, 0)
        gl.glMaterialfv(GL10.GL_FRONT_AND_BACK, GL10.GL_DIFFUSE, ballMatDiffuse, 0)
        gl.glMaterialfv(GL10.GL_FRONT_AND_BACK, GL10.GL_SPECULAR, ballMatSpecular, 0)
        gl.glMaterialf(GL10.GL_FRONT_AND_BACK, GL10.GL_SHININESS, 28.0f)

        // Place sphere resting on the pitch (z = ballRadius) with true 3D rolling rotation
        gl.glLoadIdentity()
        gl.glTranslatef(ballX, ballY, ballRadius)
        gl.glMultMatrixf(ballRotationMatrix, 0)
        gl.glScalef(ballRadius, ballRadius, ballRadius)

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

        gl.glDrawElements(GL10.GL_TRIANGLES, sphereIndexCount, GL10.GL_UNSIGNED_SHORT, sphereIndicesBuffer)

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

    private fun applyRollingRotation3D(dx: Float, dy: Float) {
        val distance = hypot(dx, dy)
        if (distance <= 1e-6f || ballRadius <= 0.0f) return

        // Axis perpendicular to motion on the pitch plane: (-dy, dx, 0) / distance
        val axisX = -dy / distance
        val axisY = dx / distance
        val halfAngle = (distance / ballRadius) * 0.5f
        val s = sin(halfAngle)
        val c = cos(halfAngle)

        val dqx = axisX * s
        val dqy = axisY * s
        val dqw = c

        // World-space pre-multiplication: q' = dq * q
        val nx = (dqw * rotQx) + (dqx * rotQw) + (dqy * rotQz)
        val ny = (dqw * rotQy) - (dqx * rotQz) + (dqy * rotQw)
        val nz = (dqw * rotQz) + (dqx * rotQy) - (dqy * rotQx)
        val nw = (dqw * rotQw) - (dqx * rotQx) - (dqy * rotQy)

        val norm = sqrt((nx * nx) + (ny * ny) + (nz * nz) + (nw * nw))
        if (norm > 1e-6f) {
            rotQx = nx / norm
            rotQy = ny / norm
            rotQz = nz / norm
            rotQw = nw / norm
            updateRotationMatrixFromQuaternion()
        }
    }

    private fun updateRotationMatrixFromQuaternion() {
        val xx = rotQx * rotQx
        val yy = rotQy * rotQy
        val zz = rotQz * rotQz
        val xy = rotQx * rotQy
        val xz = rotQx * rotQz
        val yz = rotQy * rotQz
        val wx = rotQw * rotQx
        val wy = rotQw * rotQy
        val wz = rotQw * rotQz

        // OpenGL column-major 4x4 rotation matrix
        ballRotationMatrix[0] = 1.0f - (2.0f * (yy + zz))
        ballRotationMatrix[1] = 2.0f * (xy + wz)
        ballRotationMatrix[2] = 2.0f * (xz - wy)
        ballRotationMatrix[3] = 0.0f

        ballRotationMatrix[4] = 2.0f * (xy - wz)
        ballRotationMatrix[5] = 1.0f - (2.0f * (xx + zz))
        ballRotationMatrix[6] = 2.0f * (yz + wx)
        ballRotationMatrix[7] = 0.0f

        ballRotationMatrix[8] = 2.0f * (xz + wy)
        ballRotationMatrix[9] = 2.0f * (yz - wx)
        ballRotationMatrix[10] = 1.0f - (2.0f * (xx + yy))
        ballRotationMatrix[11] = 0.0f

        ballRotationMatrix[12] = 0.0f
        ballRotationMatrix[13] = 0.0f
        ballRotationMatrix[14] = 0.0f
        ballRotationMatrix[15] = 1.0f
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

        // True 3D rolling rotation proportional to actual travel along the pitch
        applyRollingRotation3D(ballX - prevBallX, ballY - prevBallY)

        if (impactSpeed > 0.0f && maxSpeed > 0.0f) {
            val intensity = (impactSpeed / maxSpeed).coerceIn(0.25f, 1.0f)
            onEdgeHit?.invoke(intensity)
        }
    }
}
