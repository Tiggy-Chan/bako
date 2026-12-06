package com.tiggy.bako.pets

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Memory-bounded bitmap loader & cache for bundled `assets/pets/...` and user `custom_pets/...` WebP/PNG sprites.
 */
object PetBitmapCache {
    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun loadBitmapSync(context: Context, pack: PetPack, ref: String, maxSidePx: Int = 512): Bitmap? {
        val key = "${if (pack.isAssetBacked) "asset" else "file"}:$ref@$maxSidePx"
        cache.get(key)?.takeIf { !it.isRecycled }?.let { return it }

        val bmp = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (pack.isAssetBacked) {
                context.assets.open(ref).use { BitmapFactory.decodeStream(it, null, bounds) }
            } else {
                BitmapFactory.decodeFile(ref, bounds)
            }
            var sample = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest > 0 && longest / (sample * 2) >= maxSidePx) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            if (pack.isAssetBacked) {
                context.assets.open(ref).use { BitmapFactory.decodeStream(it, null, opts) }
            } else {
                val f = File(ref)
                if (!f.isFile) null else BitmapFactory.decodeFile(f.absolutePath, opts)
            }
        }.getOrNull()

        if (bmp != null) cache.put(key, bmp)
        return bmp
    }

    suspend fun loadSpriteImage(context: Context, pack: PetPack, mood: PetMood, maxSidePx: Int = 384): ImageBitmap? =
        withContext(Dispatchers.IO) {
            loadBitmapSync(context, pack, pack.resolveSpriteRef(mood), maxSidePx)?.asImageBitmap()
        }

    suspend fun loadPortraitImage(context: Context, pack: PetPack, maxSidePx: Int = 1024): ImageBitmap? =
        withContext(Dispatchers.IO) {
            loadBitmapSync(context, pack, pack.resolvePortraitRef(), maxSidePx)?.asImageBitmap()
        }
}
