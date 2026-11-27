package com.example.linestampreplacer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

/**
 * LINE のファイルを Shizuku 経由でアプリ外ストレージのキャッシュへコピーし、
 * Bitmap にデコードして一覧に表示する。
 */
class ThumbnailLoader(
    private val cacheDir: File,
    private val shellProvider: () -> ShellClient?,
    private val uiHandler: Handler,
    private val onCacheReady: () -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "thumb-loader") }
    private val bitmaps = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val pending = Collections.synchronizedSet(HashSet<String>())
    private var generation = 0

    fun shutdown() {
        executor.shutdownNow()
    }

    fun reset() {
        generation++
        bitmaps.evictAll()
        pending.clear()
        cacheDir.deleteRecursively()
        cacheDir.mkdirs()
    }

    /**
     * ページ移動時に呼ぶ。前ページの Bitmap とキャッシュファイルを破棄し、
     * 進行中の読み込みが完了しても一覧に反映されないようにする。
     */
    fun preparePage(items: List<StickerFile>) {
        generation++
        bitmaps.evictAll()
        pending.clear()
        cacheDir.mkdirs()
        val keep = items.map { cacheFileFor(it).name }.toSet()
        cacheDir.listFiles()?.forEach { file ->
            if (!keep.contains(file.name)) file.delete()
        }
    }

    fun cacheFileFor(item: StickerFile): File {
        val safe = item.relativePath.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
        return File(cacheDir, "${safe}_${abs(item.path.hashCode())}.img")
    }

    fun bind(item: StickerFile, imageView: ImageView) {
        bitmaps.get(item.path)?.let {
            imageView.setImageBitmap(it)
            return
        }

        val cached = cacheFileFor(item)
        if (cached.exists() && cached.length() > 0 && cached.length() == item.size) {
            decode(cached, THUMB_SIZE)?.let {
                bitmaps.put(item.path, it)
                imageView.setImageBitmap(it)
                return
            }
        }

        imageView.setImageResource(R.drawable.ic_image_placeholder)
        request(item)
    }

    fun loadLarge(item: StickerFile, callback: (Bitmap?) -> Unit) {
        val requestedGeneration = generation
        executor.execute {
            val bitmap = ensureCached(item)?.let { decode(it, LARGE_SIZE) }
            uiHandler.post {
                if (requestedGeneration == generation) callback(bitmap)
            }
        }
    }

    private fun request(item: StickerFile) {
        if (!pending.add(item.path)) return
        val requestedGeneration = generation
        executor.execute {
            try {
                ensureCached(item)
            } catch (_: Throwable) {
                // 一覧の読み込み失敗は次の再描画で再試行される
            } finally {
                pending.remove(item.path)
                if (requestedGeneration == generation) {
                    uiHandler.post { onCacheReady() }
                } else {
                    cacheFileFor(item).delete()
                }
            }
        }
    }

    private fun ensureCached(item: StickerFile): File? {
        val file = cacheFileFor(item)
        if (file.exists() && file.length() > 0 && file.length() == item.size) return file

        val shell = shellProvider() ?: return null
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        shell.execOk("cp ${shellQuote(item.path)} ${shellQuote(file.path)}")
        if (!file.exists() || file.length() == 0L) {
            throw IllegalStateException("サムネイルを取得できませんでした: ${item.relativePath}")
        }
        return file
    }

    private fun decode(file: File, maxSize: Int): Bitmap? {
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > maxSize * 2) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.path, options)
    }

    private companion object {
        const val THUMB_SIZE = 200
        const val LARGE_SIZE = 640
    }
}
