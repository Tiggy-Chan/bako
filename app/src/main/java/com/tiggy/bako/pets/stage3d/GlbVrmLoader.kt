package com.tiggy.bako.pets.stage3d

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Semantic avatar node role inferred from glTF node names or VRM 0.x/1.0 humanoid bone metadata,
 * allowing the 3D stage to drive breathing, head tracking, blinking, lip-sync, and gestures
 * across both built-in Bako-chan and any user-imported `.vrm` / `.glb` avatar.
 */
enum class AvatarNodeRole {
    Body, Head, LeftEye, RightEye, Mouth, LeftArm, RightArm, CoreOrb, Generic
}

data class AvatarMaterial(
    val baseColor: FloatArray = floatArrayOf(0.92f, 0.94f, 0.98f, 1.0f),
    val emissive: FloatArray = floatArrayOf(0f, 0f, 0f),
    val isBlend: Boolean = false
)

data class AvatarPrimitive(
    val positions: FloatArray,
    val normals: FloatArray,
    val indices: IntArray,
    val material: AvatarMaterial
)

data class AvatarNode(
    val index: Int,
    val name: String,
    val role: AvatarNodeRole,
    val translation: FloatArray,
    val rotationQuat: FloatArray,
    val scale: FloatArray,
    val children: IntArray,
    val primitives: List<AvatarPrimitive>
)

data class AvatarScene3d(
    val nodes: List<AvatarNode>,
    val rootIndices: IntArray,
    val centerX: Float,
    val centerY: Float,
    val centerZ: Float,
    val normalizeScale: Float,
    val triangleCount: Int,
    val isVrm: Boolean
)

/**
 * Clean-room pure-Kotlin binary glTF 2.0 (`.glb`) and VRM (`.vrm`) loader.
 * Enforces strict file-size and triangle limits so untrusted user packs never OOM or crash.
 */
object GlbVrmLoader {
    private const val GLB_MAGIC = 0x46546C67 // "glTF"
    private const val CHUNK_JSON = 0x4E4F534A
    private const val CHUNK_BIN = 0x004E4942
    const val MAX_FILE_BYTES = 40 * 1024 * 1024 // 40 MiB safety ceiling
    const val MAX_TRIANGLES = 150_000

    fun loadFromFile(file: File): Result<AvatarScene3d> = runCatching {
        require(file.isFile) { "3D 模型文件不存在" }
        require(file.length() in 32L..MAX_FILE_BYTES.toLong()) { "3D 模型文件体积超出限制（最大 40 MB）" }
        parseBytes(file.readBytes())
    }

    fun loadFromStream(stream: InputStream): Result<AvatarScene3d> = runCatching {
        val bytes = stream.use { inp ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                total += n
                require(total <= MAX_FILE_BYTES) { "3D 模型文件体积超出限制（最大 40 MB）" }
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
        parseBytes(bytes)
    }

    fun parseBytes(raw: ByteArray): AvatarScene3d {
        require(raw.size >= 28) { "无效的 GLB/VRM 文件头" }
        val hdr = ByteBuffer.wrap(raw, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        val magic = hdr.int
        val version = hdr.int
        val declaredLen = hdr.int
        require(magic == GLB_MAGIC) { "不是有效的 glTF/VRM 二进制文件（缺少 glTF 魔数）" }
        require(version == 2) { "仅支持 glTF 2.0 / VRM 模型（当前版本 $version）" }
        require(declaredLen <= raw.size) { "GLB/VRM 文件不完整" }

        var offset = 12
        var jsonText: String? = null
        var binOffset = -1
        var binLength = 0
        while (offset + 8 <= declaredLen) {
            val ch = ByteBuffer.wrap(raw, offset, 8).order(ByteOrder.LITTLE_ENDIAN)
            val chunkLen = ch.int
            val chunkType = ch.int
            offset += 8
            require(chunkLen >= 0 && offset + chunkLen <= declaredLen) { "GLB/VRM 分块越界" }
            when (chunkType) {
                CHUNK_JSON -> if (jsonText == null) jsonText = String(raw, offset, chunkLen, Charsets.UTF_8)
                CHUNK_BIN -> if (binOffset < 0) { binOffset = offset; binLength = chunkLen }
            }
            offset += chunkLen
        }
        require(!jsonText.isNullOrBlank() && binOffset >= 0) { "GLB/VRM 缺少 JSON 或二进制缓冲分块" }

        val root = JSONObject(jsonText!!)
        val extensions = root.optJSONObject("extensions")
        val isVrm = extensions?.has("VRMC_vrm") == true || extensions?.has("VRM") == true
        val vrmBoneRoles = extractVrmBoneRoles(extensions)

        val bufferViews = root.optJSONArray("bufferViews") ?: JSONArray()
        val accessors = root.optJSONArray("accessors") ?: JSONArray()
        val materialsArr = root.optJSONArray("materials") ?: JSONArray()
        val meshesArr = root.optJSONArray("meshes") ?: JSONArray()
        val nodesArr = root.optJSONArray("nodes") ?: JSONArray()

        val materials = (0 until materialsArr.length()).map { i -> parseMaterial(materialsArr.optJSONObject(i)) }
        val defaultMat = AvatarMaterial()

        val parsedMeshes = mutableListOf<List<AvatarPrimitive>>()
        var totalTriangles = 0
        for (mi in 0 until meshesArr.length()) {
            val mObj = meshesArr.optJSONObject(mi)
            val primsArr = mObj?.optJSONArray("primitives") ?: JSONArray()
            val primList = mutableListOf<AvatarPrimitive>()
            for (pi in 0 until primsArr.length()) {
                val pObj = primsArr.optJSONObject(pi) ?: continue
                val mode = pObj.optInt("mode", 4)
                if (mode != 4) continue // TRIANGLES only
                val attrs = pObj.optJSONObject("attributes") ?: continue
                val posIdx = attrs.optInt("POSITION", -1)
                if (posIdx < 0) continue
                val pos = readFloatAccessor(raw, binOffset, binLength, bufferViews, accessors, posIdx, 3) ?: continue
                val vertCount = pos.size / 3
                val idxAcc = pObj.optInt("indices", -1)
                val indices = if (idxAcc >= 0) {
                    readIndexAccessor(raw, binOffset, binLength, bufferViews, accessors, idxAcc) ?: continue
                } else {
                    IntArray(vertCount) { it }
                }
                val tris = indices.size / 3
                if (tris <= 0) continue
                totalTriangles += tris
                require(totalTriangles <= MAX_TRIANGLES) { "3D 模型面数超过移动端上限（最大 $MAX_TRIANGLES 三角面）" }

                val normIdx = attrs.optInt("NORMAL", -1)
                val norms = if (normIdx >= 0) {
                    readFloatAccessor(raw, binOffset, binLength, bufferViews, accessors, normIdx, 3)
                } else null
                val finalNorms = if (norms != null && norms.size == pos.size) norms else computeFlatNormals(pos, indices)
                val matIdx = pObj.optInt("material", -1)
                val mat = materials.getOrNull(matIdx) ?: defaultMat
                primList += AvatarPrimitive(pos, finalNorms, indices, mat)
            }
            parsedMeshes += primList
        }

        val nodes = (0 until nodesArr.length()).map { ni ->
            val nObj = nodesArr.optJSONObject(ni) ?: JSONObject()
            val name = nObj.optString("name", "node_$ni")
            val trans = readVec(nObj.optJSONArray("translation"), floatArrayOf(0f, 0f, 0f))
            val rot = readVec(nObj.optJSONArray("rotation"), floatArrayOf(0f, 0f, 0f, 1f))
            val scl = readVec(nObj.optJSONArray("scale"), floatArrayOf(1f, 1f, 1f))
            val chArr = nObj.optJSONArray("children")
            val children = if (chArr != null) IntArray(chArr.length()) { chArr.optInt(it, -1) }.filter { it in 0 until nodesArr.length() }.toIntArray() else IntArray(0)
            val meshIdx = nObj.optInt("mesh", -1)
            val prims = parsedMeshes.getOrNull(meshIdx).orEmpty()
            val role = vrmBoneRoles[ni] ?: inferRoleFromName(name)
            AvatarNode(ni, name, role, trans, rot, scl, children, prims)
        }

        val sceneIdx = root.optInt("scene", 0)
        val scenesArr = root.optJSONArray("scenes")
        val sceneNodesArr = scenesArr?.optJSONObject(sceneIdx)?.optJSONArray("nodes")
        val rootIndices = if (sceneNodesArr != null && sceneNodesArr.length() > 0) {
            IntArray(sceneNodesArr.length()) { sceneNodesArr.optInt(it, -1) }.filter { it in nodes.indices }.toIntArray()
        } else {
            val childSet = nodes.flatMap { it.children.toList() }.toSet()
            nodes.indices.filterNot { it in childSet }.toIntArray()
        }

        // Compute world bounding box across scene hierarchy for clean stage auto-framing
        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY; var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY; var maxZ = Float.NEGATIVE_INFINITY
        fun traverseBounds(nodeIdx: Int, ox: Float, oy: Float, oz: Float, sx: Float, sy: Float, sz: Float, depth: Int) {
            if (depth > 32 || nodeIdx !in nodes.indices) return
            val nd = nodes[nodeIdx]
            val nx = ox + nd.translation[0] * sx
            val ny = oy + nd.translation[1] * sy
            val nz = oz + nd.translation[2] * sz
            val nsx = sx * nd.scale[0]; val nsy = sy * nd.scale[1]; val nsz = sz * nd.scale[2]
            for (p in nd.primitives) {
                var i = 0
                while (i + 2 < p.positions.size) {
                    val px = nx + p.positions[i] * nsx
                    val py = ny + p.positions[i + 1] * nsy
                    val pz = nz + p.positions[i + 2] * nsz
                    minX = min(minX, px); maxX = max(maxX, px)
                    minY = min(minY, py); maxY = max(maxY, py)
                    minZ = min(minZ, pz); maxZ = max(maxZ, pz)
                    i += 3
                }
            }
            for (ch in nd.children) traverseBounds(ch, nx, ny, nz, nsx, nsy, nsz, depth + 1)
        }
        for (ri in rootIndices) traverseBounds(ri, 0f, 0f, 0f, 1f, 1f, 1f, 0)
        require(minX.isFinite() && maxX.isFinite() && totalTriangles > 0) { "3D 模型不含可渲染三角网格" }

        val spanX = max(maxX - minX, 1e-4f)
        val spanY = max(maxY - minY, 1e-4f)
        val spanZ = max(maxZ - minZ, 1e-4f)
        val maxSpan = max(spanY, max(spanX, spanZ))
        val normScale = 1.62f / maxSpan

        return AvatarScene3d(
            nodes = nodes,
            rootIndices = rootIndices,
            centerX = (minX + maxX) * 0.5f,
            centerY = (minY + maxY) * 0.5f,
            centerZ = (minZ + maxZ) * 0.5f,
            normalizeScale = normScale,
            triangleCount = totalTriangles,
            isVrm = isVrm
        )
    }

    private fun extractVrmBoneRoles(extensions: JSONObject?): Map<Int, AvatarNodeRole> {
        val out = mutableMapOf<Int, AvatarNodeRole>()
        if (extensions == null) return out
        // VRM 1.0: VRMC_vrm.humanoid.humanBones.<boneName>.node
        val vrm1 = extensions.optJSONObject("VRMC_vrm")?.optJSONObject("humanoid")?.optJSONObject("humanBones")
        if (vrm1 != null) {
            mapOf(
                "head" to AvatarNodeRole.Head,
                "leftEye" to AvatarNodeRole.LeftEye,
                "rightEye" to AvatarNodeRole.RightEye,
                "leftUpperArm" to AvatarNodeRole.LeftArm,
                "rightUpperArm" to AvatarNodeRole.RightArm,
                "hips" to AvatarNodeRole.Body,
                "jaw" to AvatarNodeRole.Mouth
            ).forEach { (k, role) ->
                val idx = vrm1.optJSONObject(k)?.optInt("node", -1) ?: -1
                if (idx >= 0) out[idx] = role
            }
        }
        // VRM 0.x: VRM.humanoid.humanBones[] { bone, node }
        val vrm0 = extensions.optJSONObject("VRM")?.optJSONObject("humanoid")?.optJSONArray("humanBones")
        if (vrm0 != null) {
            for (i in 0 until vrm0.length()) {
                val b = vrm0.optJSONObject(i) ?: continue
                val nodeIdx = b.optInt("node", -1)
                if (nodeIdx < 0) continue
                val role = inferRoleFromName(b.optString("bone", ""))
                if (role != AvatarNodeRole.Generic) out[nodeIdx] = role
            }
        }
        return out
    }

    internal fun inferRoleFromName(rawName: String): AvatarNodeRole {
        val n = rawName.lowercase()
        return when {
            n == "coreorb" || n.contains("core_orb") || n.contains("bako_orb") -> AvatarNodeRole.CoreOrb
            n.contains("lefteye") || n.contains("eye_l") || n.contains("eye.l") -> AvatarNodeRole.LeftEye
            n.contains("righteye") || n.contains("eye_r") || n.contains("eye.r") -> AvatarNodeRole.RightEye
            n == "mouth" || n.contains("jaw") -> AvatarNodeRole.Mouth
            n == "head" || n.endsWith("_head") || n.contains("bip_c_head") -> AvatarNodeRole.Head
            n.contains("leftupperarm") || n.contains("upperarm_l") || n.contains("arm_l") -> AvatarNodeRole.LeftArm
            n.contains("rightupperarm") || n.contains("upperarm_r") || n.contains("arm_r") -> AvatarNodeRole.RightArm
            n == "body" || n == "hips" || n == "root" -> AvatarNodeRole.Body
            else -> AvatarNodeRole.Generic
        }
    }

    private fun parseMaterial(obj: JSONObject?): AvatarMaterial {
        if (obj == null) return AvatarMaterial()
        val pbr = obj.optJSONObject("pbrMetallicRoughness")
        val base = readVec(pbr?.optJSONArray("baseColorFactor"), floatArrayOf(0.92f, 0.94f, 0.98f, 1.0f))
        val emissive = readVec(obj.optJSONArray("emissiveFactor"), floatArrayOf(0f, 0f, 0f))
        val blend = obj.optString("alphaMode", "OPAQUE").equals("BLEND", ignoreCase = true) || base[3] < 0.99f
        return AvatarMaterial(base, emissive, blend)
    }

    private fun readVec(arr: JSONArray?, fallback: FloatArray): FloatArray {
        if (arr == null || arr.length() < fallback.size) return fallback.copyOf()
        return FloatArray(fallback.size) { i -> arr.optDouble(i, fallback[i].toDouble()).toFloat() }
    }

    private fun readFloatAccessor(
        raw: ByteArray, binOffset: Int, binLength: Int,
        bufferViews: JSONArray, accessors: JSONArray, accIdx: Int, components: Int
    ): FloatArray? {
        val acc = accessors.optJSONObject(accIdx) ?: return null
        if (acc.optInt("componentType") != 5126) return null // FLOAT
        val count = acc.optInt("count", 0)
        val bvIdx = acc.optInt("bufferView", -1)
        if (count <= 0 || bvIdx < 0) return null
        val bv = bufferViews.optJSONObject(bvIdx) ?: return null
        val bvOff = bv.optInt("byteOffset", 0)
        val accOff = acc.optInt("byteOffset", 0)
        val stride = bv.optInt("byteStride", components * 4).coerceAtLeast(components * 4)
        val start = binOffset + bvOff + accOff
        val needed = (count - 1).toLong() * stride + components * 4
        if (start < binOffset || start + needed > binOffset + binLength) return null
        val out = FloatArray(count * components)
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val base = start + i * stride
            for (c in 0 until components) {
                out[i * components + c] = bb.getFloat(base + c * 4)
            }
        }
        return out
    }

    private fun readIndexAccessor(
        raw: ByteArray, binOffset: Int, binLength: Int,
        bufferViews: JSONArray, accessors: JSONArray, accIdx: Int
    ): IntArray? {
        val acc = accessors.optJSONObject(accIdx) ?: return null
        val compType = acc.optInt("componentType")
        val elemSize = when (compType) { 5121 -> 1; 5123 -> 2; 5125 -> 4; else -> return null }
        val count = acc.optInt("count", 0)
        val bvIdx = acc.optInt("bufferView", -1)
        if (count <= 0 || bvIdx < 0) return null
        val bv = bufferViews.optJSONObject(bvIdx) ?: return null
        val start = binOffset + bv.optInt("byteOffset", 0) + acc.optInt("byteOffset", 0)
        val stride = bv.optInt("byteStride", elemSize).coerceAtLeast(elemSize)
        val needed = (count - 1).toLong() * stride + elemSize
        if (start < binOffset || start + needed > binOffset + binLength) return null
        val out = IntArray(count)
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val pos = start + i * stride
            out[i] = when (compType) {
                5121 -> raw[pos].toInt() and 0xFF
                5123 -> bb.getShort(pos).toInt() and 0xFFFF
                else -> bb.getInt(pos)
            }
        }
        return out
    }

    private fun computeFlatNormals(pos: FloatArray, indices: IntArray): FloatArray {
        val norms = FloatArray(pos.size)
        var t = 0
        while (t + 2 < indices.size) {
            val i0 = indices[t] * 3; val i1 = indices[t + 1] * 3; val i2 = indices[t + 2] * 3
            if (i0 + 2 < pos.size && i1 + 2 < pos.size && i2 + 2 < pos.size) {
                val ax = pos[i1] - pos[i0]; val ay = pos[i1 + 1] - pos[i0 + 1]; val az = pos[i1 + 2] - pos[i0 + 2]
                val bx = pos[i2] - pos[i0]; val by = pos[i2 + 1] - pos[i0 + 1]; val bz = pos[i2 + 2] - pos[i0 + 2]
                val nx = ay * bz - az * by; val ny = az * bx - ax * bz; val nz = ax * by - ay * bx
                for (vi in intArrayOf(i0, i1, i2)) {
                    norms[vi] += nx; norms[vi + 1] += ny; norms[vi + 2] += nz
                }
            }
            t += 3
        }
        var i = 0
        while (i + 2 < norms.size) {
            val len = sqrt(norms[i] * norms[i] + norms[i + 1] * norms[i + 1] + norms[i + 2] * norms[i + 2])
            if (len > 1e-6f && abs(len) > 1e-6f) {
                norms[i] /= len; norms[i + 1] /= len; norms[i + 2] /= len
            } else {
                norms[i] = 0f; norms[i + 1] = 1f; norms[i + 2] = 0f
            }
            i += 3
        }
        return norms
    }
}
