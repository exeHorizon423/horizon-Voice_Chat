package dev.horizonvoice.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * A player's Minecraft head, like in Simple Voice Chat. It is downloaded once per name from the
 * public skin service minotar.net (the name is sent to that service), kept in memory and in the
 * app's cache folder for a week, and drawn as a circle. Without internet, or for a name that has
 * no account, the picture is a letter in a circle instead, so a call never waits for it.
 */
object Heads {
    private const val WEEK_MS = 7L * 24 * 3600 * 1000
    private const val RETRY_MS = 10L * 60 * 1000
    private val memory = object : LruCache<String, Bitmap>(64) {}
    private val failedAt = HashMap<String, Long>()

    private fun key(name: String) = name.lowercase().filter { it.isLetterOrDigit() || it == '_' }

    suspend fun load(ctx: Context, name: String): Bitmap? = withContext(Dispatchers.IO) {
        val k = key(name)
        if (k.isEmpty()) return@withContext null
        memory.get(k)?.let { return@withContext it }
        val file = File(File(ctx.cacheDir, "heads").apply { mkdirs() }, "$k.png")
        if (file.exists() && System.currentTimeMillis() - file.lastModified() < WEEK_MS) {
            BitmapFactory.decodeFile(file.path)?.let { memory.put(k, it); return@withContext it }
        }
        synchronized(failedAt) {
            val t = failedAt[k]
            if (t != null && System.currentTimeMillis() - t < RETRY_MS) return@withContext fallback(file, k)
        }
        try {
            val c = URL("https://minotar.net/helm/" + URLEncoder.encode(name.trim(), "UTF-8") + "/96.png").openConnection() as HttpURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 4000
            c.setRequestProperty("User-Agent", "HorizonVoiceChat")
            if (c.responseCode != 200) throw java.io.IOException("http " + c.responseCode)
            val bytes = c.inputStream.use { it.readBytes() }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: throw java.io.IOException("not a picture")
            try { file.writeBytes(bytes) } catch (_: Exception) {}
            memory.put(k, bmp)
            bmp
        } catch (_: Exception) {
            synchronized(failedAt) { failedAt[k] = System.currentTimeMillis() }
            fallback(file, k)
        }
    }

    /** An old cached head is better than a letter when the network is down. */
    private fun fallback(file: File, k: String): Bitmap? =
        if (file.exists()) BitmapFactory.decodeFile(file.path)?.also { memory.put(k, it) } else null
}

/** The head of [name] as a circle of [size], or its first letter until (or unless) the head is there. */
@Composable
fun PlayerHead(name: String, size: Dp, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current.applicationContext
    val bmp by produceState<Bitmap?>(null, name) { value = Heads.load(ctx, name) }
    Box(modifier.size(size).clip(CircleShape), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) {
            Image(
                bitmap = b.asImageBitmap(),
                contentDescription = name,
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.None, // keep the pixels of a Minecraft head sharp
                modifier = Modifier.size(size),
            )
        } else {
            Text(name.take(1).uppercase(), fontSize = (size.value * 0.42f).sp)
        }
    }
}
