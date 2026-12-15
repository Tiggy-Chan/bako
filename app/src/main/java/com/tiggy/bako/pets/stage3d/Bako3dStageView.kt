package com.tiggy.bako.pets.stage3d

import android.graphics.PixelFormat
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.SystemClock
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.viewinterop.AndroidView
import com.tiggy.bako.pets.PetMood
import com.tiggy.bako.pets.room.CompanionReactionKind
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.*

enum class StageLightingPreset(val labelZh: String, val keyLight: FloatArray, val rimColor: FloatArray, val ambient: FloatArray) {
    Daylight("晴昼", floatArrayOf(1.0f, 0.99f, 0.97f), floatArrayOf(0.55f, 0.72f, 1.0f), floatArrayOf(0.52f, 0.55f, 0.62f)),
    Dusk("暮光", floatArrayOf(1.0f, 0.86f, 0.74f), floatArrayOf(0.95f, 0.68f, 0.55f), floatArrayOf(0.46f, 0.43f, 0.52f)),
    Starlight("星夜", floatArrayOf(0.76f, 0.85f, 1.0f), floatArrayOf(0.42f, 0.66f, 1.0f), floatArrayOf(0.32f, 0.36f, 0.48f))
}

data class Stage3dControlState(
    val mood: PetMood = PetMood.Idle,
    val lighting: StageLightingPreset = StageLightingPreset.Daylight,
    val lipSyncAmplitude: Float = 0f,
    val headphonesActive: Boolean = false,
    val reducedMotion: Boolean = false,
    val reactionSeq: Int = 0,
    val reactionKind: CompanionReactionKind = CompanionReactionKind.Headpat,
    val resetCameraSeq: Int = 0
)

/**
 * Hardware-accelerated OpenGL ES 3.0 cel-shaded 3D stage for Bako-chan and imported `.glb` / `.vrm`
 * companion avatars. Supports 360° touch orbit, natural blinking, real-time TTS audio lip-sync,
 * spring-physics touch reactions, and quiet stage lighting presets.
 */
@Composable
fun Bako3dStageView(
    scene: AvatarScene3d,
    control: Stage3dControlState,
    onTouchZone: (CompanionReactionKind) -> Unit,
    modifier: Modifier = Modifier
) {
    val renderer = remember(scene) { Bako3dRenderer(scene) }
    LaunchedEffect(control) { renderer.updateControl(control) }
    var viewW by remember { mutableFloatStateOf(1f) }
    var viewH by remember { mutableFloatStateOf(1f) }

    AndroidView(
        factory = { ctx ->
            GLSurfaceView(ctx).apply {
                setEGLContextClientVersion(3)
                setEGLConfigChooser(8, 8, 8, 8, 16, 0)
                holder.setFormat(PixelFormat.TRANSLUCENT)
                setZOrderOnTop(false)
                setRenderer(renderer)
                renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            }
        },
        update = { view ->
            if (view.width > 0) viewW = view.width.toFloat()
            if (view.height > 0) viewH = view.height.toFloat()
        },
        modifier = modifier
            .pointerInput(renderer) {
                detectDragGestures(
                    onDrag = { change, dragAmount ->
                        change.consume()
                        renderer.orbitBy(dragAmount.x * 0.42f, dragAmount.y * 0.22f)
                    }
                )
            }
            .pointerInput(renderer, onTouchZone) {
                detectTapGestures { offset ->
                    val nx = (offset.x / max(size.width.toFloat(), 1f)).coerceIn(0f, 1f)
                    val ny = (offset.y / max(size.height.toFloat(), 1f)).coerceIn(0f, 1f)
                    renderer.lookAtNormalized(nx, ny)
                    val kind = when {
                        ny < 0.28f -> CompanionReactionKind.Headpat
                        ny < 0.46f -> CompanionReactionKind.FacePoke
                        ny < 0.65f && abs(nx - 0.5f) < 0.20f -> CompanionReactionKind.PropCube
                        else -> CompanionReactionKind.BodyTap
                    }
                    onTouchZone(kind)
                }
            }
    )
}

private class Bako3dRenderer(private val scene: AvatarScene3d) : GLSurfaceView.Renderer {
    private class GlPrim(
        val posBuf: FloatBuffer,
        val normBuf: FloatBuffer,
        val idxBuf: IntBuffer,
        val indexCount: Int,
        val material: AvatarMaterial
    )

    private var program = 0
    private var uMvp = -1; private var uModel = -1; private var uBaseColor = -1
    private var uEmissive = -1; private var uLightDir = -1; private var uKeyLight = -1
    private var uRimColor = -1; private var uAmbient = -1; private var uCameraPos = -1

    private val glNodes = ArrayList<List<GlPrim>>()
    private val projMatrix = FloatArray(16)
    private val viewMatrix = FloatArray(16)
    private val vpMatrix = FloatArray(16)
    private val rootMatrix = FloatArray(16)
    private val tmpMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    @Volatile private var control = Stage3dControlState()
    @Volatile private var orbitYawDeg = -8f
    @Volatile private var orbitPitchDeg = 4f
    @Volatile private var lookTargetX = 0f
    @Volatile private var lookTargetY = 0f
    @Volatile private var lastLookMs = 0L

    private var lastReactionSeq = 0
    private var lastResetSeq = 0
    private var reactionStartMs = 0L
    private var activeReaction = CompanionReactionKind.Headpat
    private var smoothMouth = 0f
    private var smoothLookX = 0f
    private var smoothLookY = 0f
    private var startTimeMs = SystemClock.uptimeMillis()

    fun updateControl(next: Stage3dControlState) {
        if (next.reactionSeq != lastReactionSeq) {
            lastReactionSeq = next.reactionSeq
            activeReaction = next.reactionKind
            reactionStartMs = SystemClock.uptimeMillis()
        }
        if (next.resetCameraSeq != lastResetSeq) {
            lastResetSeq = next.resetCameraSeq
            orbitYawDeg = -8f
            orbitPitchDeg = 4f
        }
        control = next
    }

    fun orbitBy(dxDeg: Float, dyDeg: Float) {
        orbitYawDeg = (orbitYawDeg + dxDeg) % 360f
        orbitPitchDeg = (orbitPitchDeg + dyDeg).coerceIn(-22f, 28f)
    }

    fun lookAtNormalized(nx: Float, ny: Float) {
        lookTargetX = ((nx - 0.5f) * 2f).coerceIn(-1f, 1f)
        lookTargetY = ((0.42f - ny) * 2f).coerceIn(-1f, 1f)
        lastLookMs = SystemClock.uptimeMillis()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthFunc(GLES30.GL_LEQUAL)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        program = linkProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        uMvp = GLES30.glGetUniformLocation(program, "uMvp")
        uModel = GLES30.glGetUniformLocation(program, "uModel")
        uBaseColor = GLES30.glGetUniformLocation(program, "uBaseColor")
        uEmissive = GLES30.glGetUniformLocation(program, "uEmissive")
        uLightDir = GLES30.glGetUniformLocation(program, "uLightDir")
        uKeyLight = GLES30.glGetUniformLocation(program, "uKeyLight")
        uRimColor = GLES30.glGetUniformLocation(program, "uRimColor")
        uAmbient = GLES30.glGetUniformLocation(program, "uAmbient")
        uCameraPos = GLES30.glGetUniformLocation(program, "uCameraPos")

        glNodes.clear()
        for (nd in scene.nodes) {
            val list = nd.primitives.map { p ->
                val pb = ByteBuffer.allocateDirect(p.positions.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(p.positions); position(0) }
                val nb = ByteBuffer.allocateDirect(p.normals.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(p.normals); position(0) }
                val ib = ByteBuffer.allocateDirect(p.indices.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer().apply { put(p.indices); position(0) }
                GlPrim(pb, nb, ib, p.indices.size, p.material)
            }
            glNodes += list
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        val aspect = width.toFloat() / max(height, 1).toFloat()
        Matrix.perspectiveM(projMatrix, 0, 34f, aspect, 0.1f, 20f)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (program == 0 || glNodes.isEmpty()) return

        val nowMs = SystemClock.uptimeMillis()
        val t = (nowMs - startTimeMs) / 1000f
        val ctrl = control
        val motion = if (ctrl.reducedMotion) 0.15f else 1.0f

        // Smooth lip-sync aperture from real TTS PCM16 amplitude
        val targetMouth = ctrl.lipSyncAmplitude.coerceIn(0f, 1f)
        smoothMouth += (targetMouth - smoothMouth) * 0.35f

        // Gently relax look-at gaze back to center after 2.5s
        val gazeActive = nowMs - lastLookMs < 2500L
        smoothLookX += ((if (gazeActive) lookTargetX else 0f) - smoothLookX) * 0.08f
        smoothLookY += ((if (gazeActive) lookTargetY else 0f) - smoothLookY) * 0.08f

        // Natural eye blink every ~3.8 seconds (120ms close/open pulse)
        val blinkPhase = (t % 3.8f)
        val blinkScaleY = when {
            ctrl.mood == PetMood.Sleepy -> 0.22f
            blinkPhase in 3.64f..3.76f -> {
                val u = abs((blinkPhase - 3.70f) / 0.06f).coerceIn(0f, 1f)
                0.12f + 0.88f * u
            }
            else -> 1.0f
        }

        // Reaction spring impulse (decays over 0.9s)
        val reactElapsed = (nowMs - reactionStartMs) / 1000f
        val reactEnv = if (reactionStartMs > 0L && reactElapsed in 0f..0.95f) {
            exp(-reactElapsed * 4.2f) * sin(reactElapsed * 16f) * motion
        } else 0f

        val camDist = 3.15f
        val yawRad = Math.toRadians(orbitYawDeg.toDouble()).toFloat()
        val pitchRad = Math.toRadians(orbitPitchDeg.toDouble()).toFloat()
        val camX = camDist * cos(pitchRad) * sin(yawRad)
        val camY = 0.05f + camDist * sin(pitchRad)
        val camZ = camDist * cos(pitchRad) * cos(yawRad)
        Matrix.setLookAtM(viewMatrix, 0, camX, camY, camZ, 0f, -0.02f, 0f, 0f, 1f, 0f)
        Matrix.multiplyMM(vpMatrix, 0, projMatrix, 0, viewMatrix, 0)

        GLES30.glUseProgram(program)
        GLES30.glUniform3f(uLightDir, 0.45f, 0.78f, 0.65f)
        GLES30.glUniform3fv(uKeyLight, 1, ctrl.lighting.keyLight, 0)
        GLES30.glUniform3fv(uRimColor, 1, ctrl.lighting.rimColor, 0)
        GLES30.glUniform3fv(uAmbient, 1, ctrl.lighting.ambient, 0)
        GLES30.glUniform3f(uCameraPos, camX, camY, camZ)

        // Root normalization + breathing + mood/reaction motion
        Matrix.setIdentityM(rootMatrix, 0)
        val breatheY = sin(t * 2.1f) * 0.012f * motion
        val bounceY = when {
            ctrl.mood == PetMood.Happy -> abs(sin(t * 5.2f)) * 0.045f * motion
            ctrl.headphonesActive -> abs(sin(t * 4.4f)) * 0.022f * motion
            activeReaction == CompanionReactionKind.Headpat -> -abs(reactEnv) * 0.04f
            else -> 0f
        }
        val swayZ = when {
            activeReaction == CompanionReactionKind.Dizzy || activeReaction == CompanionReactionKind.Shake -> reactEnv * 14f
            ctrl.mood == PetMood.Sleepy -> sin(t * 1.1f) * 3.5f * motion
            else -> sin(t * 1.2f) * 1.2f * motion
        }
        Matrix.translateM(rootMatrix, 0, 0f, breatheY + bounceY, 0f)
        Matrix.rotateM(rootMatrix, 0, swayZ, 0f, 0f, 1f)
        if (activeReaction == CompanionReactionKind.Headpat && reactEnv != 0f) {
            val sq = 1f - abs(reactEnv) * 0.06f
            Matrix.scaleM(rootMatrix, 0, 1f / sqrt(sq), sq, 1f / sqrt(sq))
        }
        Matrix.scaleM(rootMatrix, 0, scene.normalizeScale, scene.normalizeScale, scene.normalizeScale)
        Matrix.translateM(rootMatrix, 0, -scene.centerX, -scene.centerY, -scene.centerZ)

        // Two-pass draw: opaque pass first, translucent glass pass second for crisp frosted-box alpha
        drawHierarchy(passBlend = false, t = t, motion = motion, blinkY = blinkScaleY, reactEnv = reactEnv, ctrl = ctrl)
        GLES30.glDepthMask(false)
        drawHierarchy(passBlend = true, t = t, motion = motion, blinkY = blinkScaleY, reactEnv = reactEnv, ctrl = ctrl)
        GLES30.glDepthMask(true)
    }

    private fun drawHierarchy(
        passBlend: Boolean, t: Float, motion: Float, blinkY: Float, reactEnv: Float, ctrl: Stage3dControlState
    ) {
        for (ri in scene.rootIndices) {
            drawNodeRecursive(ri, rootMatrix, passBlend, t, motion, blinkY, reactEnv, ctrl, 0)
        }
    }

    private fun drawNodeRecursive(
        nodeIdx: Int, parentMat: FloatArray, passBlend: Boolean,
        t: Float, motion: Float, blinkY: Float, reactEnv: Float, ctrl: Stage3dControlState, depth: Int
    ) {
        if (depth > 32 || nodeIdx !in scene.nodes.indices) return
        val nd = scene.nodes[nodeIdx]
        val local = FloatArray(16)
        Matrix.setIdentityM(local, 0)
        Matrix.translateM(local, 0, nd.translation[0], nd.translation[1], nd.translation[2])
        // Apply base glTF node quaternion if non-identity
        val qx = nd.rotationQuat[0]; val qy = nd.rotationQuat[1]; val qz = nd.rotationQuat[2]; val qw = nd.rotationQuat[3]
        if (abs(qw - 1f) > 1e-4f || abs(qx) + abs(qy) + abs(qz) > 1e-4f) {
            val qMat = quatToMatrix(qx, qy, qz, qw)
            val mul = FloatArray(16)
            Matrix.multiplyMM(mul, 0, local, 0, qMat, 0)
            System.arraycopy(mul, 0, local, 0, 16)
        }

        // Procedural semantic articulation per node role
        when (nd.role) {
            AvatarNodeRole.Head -> {
                val headYaw = smoothLookX * 16f +
                    (if (activeReaction == CompanionReactionKind.FacePoke) reactEnv * 18f else 0f) +
                    (if (ctrl.headphonesActive) sin(t * 4.4f) * 6f * motion else sin(t * 0.9f) * 3.5f * motion)
                val headPitch = -smoothLookY * 10f +
                    when (ctrl.mood) {
                        PetMood.Thinking -> -6f
                        PetMood.Working -> 7f
                        PetMood.Sleepy -> 12f
                        else -> 0f
                    } + (if (activeReaction == CompanionReactionKind.PropTea) abs(reactEnv) * 10f else 0f)
                val headRoll = when (ctrl.mood) {
                    PetMood.Thinking -> 9f * motion
                    PetMood.Happy -> sin(t * 4f) * 5f * motion
                    else -> 0f
                }
                Matrix.rotateM(local, 0, headYaw, 0f, 1f, 0f)
                Matrix.rotateM(local, 0, headPitch, 1f, 0f, 0f)
                Matrix.rotateM(local, 0, headRoll, 0f, 0f, 1f)
            }
            AvatarNodeRole.LeftEye, AvatarNodeRole.RightEye -> {
                val happySquint = if (activeReaction == CompanionReactionKind.Headpat && reactEnv != 0f) 0.35f else blinkY
                Matrix.scaleM(local, 0, 1f, happySquint, 1f)
            }
            AvatarNodeRole.Mouth -> {
                // Real-time TTS PCM16 amplitude drives natural mouth opening
                val openY = 0.75f + smoothMouth * 2.6f + (if (ctrl.mood == PetMood.Happy) 0.4f else 0f)
                val wideX = 1.0f + smoothMouth * 0.35f + (if (ctrl.mood == PetMood.Happy) 0.18f else 0f)
                Matrix.scaleM(local, 0, wideX, openY, 1f)
            }
            AvatarNodeRole.LeftArm -> {
                val swing = when (ctrl.mood) {
                    PetMood.Happy -> -28f + sin(t * 7f) * 14f * motion
                    PetMood.Working -> sin(t * 8f) * 6f * motion
                    else -> sin(t * 2.1f) * 2.5f * motion
                }
                Matrix.rotateM(local, 0, swing, 1f, 0f, 0f)
            }
            AvatarNodeRole.RightArm -> {
                val swing = when (ctrl.mood) {
                    PetMood.Happy -> -28f - sin(t * 7f) * 14f * motion
                    PetMood.Approval -> -35f
                    PetMood.Working -> -sin(t * 8f) * 6f * motion
                    else -> -sin(t * 2.1f) * 2.5f * motion
                }
                Matrix.rotateM(local, 0, swing, 1f, 0f, 0f)
            }
            AvatarNodeRole.CoreOrb -> {
                val floatY = sin(t * 2.8f) * 0.025f * motion + (if (ctrl.mood == PetMood.Thinking) 0.06f else 0f)
                val spinBoost = if (activeReaction == CompanionReactionKind.PropCube && reactEnv != 0f) reactEnv * 180f else 0f
                Matrix.translateM(local, 0, 0f, floatY, 0f)
                Matrix.rotateM(local, 0, (t * 36f * motion + spinBoost) % 360f, 0f, 1f, 0f)
                val pulse = 1f + sin(t * 3.6f) * 0.04f * motion + smoothMouth * 0.12f
                Matrix.scaleM(local, 0, pulse, pulse, pulse)
            }
            else -> Unit
        }

        Matrix.scaleM(local, 0, nd.scale[0], nd.scale[1], nd.scale[2])
        val world = FloatArray(16)
        Matrix.multiplyMM(world, 0, parentMat, 0, local, 0)

        val prims = glNodes.getOrNull(nodeIdx).orEmpty()
        if (prims.isNotEmpty()) {
            Matrix.multiplyMM(mvpMatrix, 0, vpMatrix, 0, world, 0)
            GLES30.glUniformMatrix4fv(uMvp, 1, false, mvpMatrix, 0)
            GLES30.glUniformMatrix4fv(uModel, 1, false, world, 0)
            for (p in prims) {
                if (p.material.isBlend != passBlend) continue
                GLES30.glUniform4fv(uBaseColor, 1, p.material.baseColor, 0)
                GLES30.glUniform3fv(uEmissive, 1, p.material.emissive, 0)
                GLES30.glEnableVertexAttribArray(0)
                GLES30.glEnableVertexAttribArray(1)
                GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 0, p.posBuf)
                GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 0, p.normBuf)
                GLES30.glDrawElements(GLES30.GL_TRIANGLES, p.indexCount, GLES30.GL_UNSIGNED_INT, p.idxBuf)
                GLES30.glDisableVertexAttribArray(0)
                GLES30.glDisableVertexAttribArray(1)
            }
        }
        for (ch in nd.children) {
            drawNodeRecursive(ch, world, passBlend, t, motion, blinkY, reactEnv, ctrl, depth + 1)
        }
    }

    private fun quatToMatrix(x: Float, y: Float, z: Float, w: Float): FloatArray {
        val m = FloatArray(16)
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        m[0] = 1f - 2f * (yy + zz); m[1] = 2f * (xy + wz); m[2] = 2f * (xz - wy); m[3] = 0f
        m[4] = 2f * (xy - wz); m[5] = 1f - 2f * (xx + zz); m[6] = 2f * (yz + wx); m[7] = 0f
        m[8] = 2f * (xz + wy); m[9] = 2f * (yz - wx); m[10] = 1f - 2f * (xx + yy); m[11] = 0f
        m[12] = 0f; m[13] = 0f; m[14] = 0f; m[15] = 1f
        return m
    }

    private fun linkProgram(vs: String, fs: String): Int {
        val v = compileShader(GLES30.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES30.GL_FRAGMENT_SHADER, fs)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, v)
        GLES30.glAttachShader(p, f)
        GLES30.glLinkProgram(p)
        GLES30.glDeleteShader(v)
        GLES30.glDeleteShader(f)
        return p
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        return s
    }

    private companion object {
        const val VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNormal;
uniform mat4 uMvp;
uniform mat4 uModel;
out vec3 vNormal;
out vec3 vWorldPos;
void main() {
    vec4 wp = uModel * vec4(aPos, 1.0);
    vWorldPos = wp.xyz;
    vNormal = normalize(mat3(uModel) * aNormal);
    gl_Position = uMvp * vec4(aPos, 1.0);
}
"""
        // Clean anime MToon-inspired 2-band cel shader with soft Fresnel rim lighting
        const val FRAGMENT_SHADER = """#version 300 es
precision mediump float;
in vec3 vNormal;
in vec3 vWorldPos;
uniform vec4 uBaseColor;
uniform vec3 uEmissive;
uniform vec3 uLightDir;
uniform vec3 uKeyLight;
uniform vec3 uRimColor;
uniform vec3 uAmbient;
uniform vec3 uCameraPos;
out vec4 fragColor;
void main() {
    vec3 N = normalize(vNormal);
    vec3 L = normalize(uLightDir);
    vec3 V = normalize(uCameraPos - vWorldPos);
    float ndl = dot(N, L);
    // Soft cel-shading step between shadow band (0.68) and lit band (1.0)
    float toon = mix(0.68, 1.0, smoothstep(-0.08, 0.14, ndl));
    // Subtle Fresnel anime rim light
    float rim = pow(1.0 - max(dot(N, V), 0.0), 3.0) * 0.24;
    vec3 lit = uBaseColor.rgb * (uAmbient * 0.42 + uKeyLight * toon * 0.72) + uRimColor * rim + uEmissive;
    fragColor = vec4(min(lit, vec3(1.0)), uBaseColor.a);
}
"""
    }
}
