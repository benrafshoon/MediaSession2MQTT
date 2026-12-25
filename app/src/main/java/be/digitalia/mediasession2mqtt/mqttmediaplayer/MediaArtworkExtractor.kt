package be.digitalia.mediasession2mqtt.mqttmediaplayer

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.media.MediaMetadata
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlin.math.max
import kotlin.math.roundToInt

private const val MAX_ARTWORK_SIZE_PX = 256
private const val MAX_DOWNLOAD_BYTES = 5 * 1024 * 1024
private const val HTTP_TIMEOUT_MS = 5000

private val BITMAP_KEYS = arrayOf(
    MediaMetadata.METADATA_KEY_DISPLAY_ICON,
    MediaMetadata.METADATA_KEY_ART,
    MediaMetadata.METADATA_KEY_ALBUM_ART
)

private val URI_KEYS = arrayOf(
    MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
    MediaMetadata.METADATA_KEY_ART_URI,
    MediaMetadata.METADATA_KEY_ALBUM_ART_URI
)

sealed interface ArtworkSource {
    data object None : ArtworkSource
    data class EmbeddedBitmap(val bitmap: Bitmap, val fallbackPackageName: String) : ArtworkSource
    data class UriSource(val uri: String, val fallbackPackageName: String) : ArtworkSource
    data class AppIcon(val packageName: String) : ArtworkSource
}

fun MediaMetadata?.toArtworkSource(packageName: String): ArtworkSource {
    if (this != null) {
        for (key in BITMAP_KEYS) {
            val bitmap = getBitmap(key)
            if (bitmap != null && !bitmap.isRecycled) {
                return ArtworkSource.EmbeddedBitmap(bitmap, packageName)
            }
        }
        for (key in URI_KEYS) {
            val uri = getString(key)
            if (!uri.isNullOrEmpty()) {
                return ArtworkSource.UriSource(uri, packageName)
            }
        }
    }
    return if (packageName.isNotEmpty()) {
        ArtworkSource.AppIcon(packageName)
    } else {
        ArtworkSource.None
    }
}

suspend fun resolveArtworkPng(context: Context, source: ArtworkSource): ByteArray =
    withContext(Dispatchers.IO) {
        when (source) {
            ArtworkSource.None -> ByteArray(0)
            is ArtworkSource.EmbeddedBitmap -> {
                if (!source.bitmap.isRecycled) {
                    encodeBitmapToPng(source.bitmap, recycleInput = false)
                } else {
                    loadAppIconPng(context, source.fallbackPackageName)
                }
            }
            is ArtworkSource.UriSource -> {
                val downloaded = loadBitmapFromUri(context, source.uri)
                if (downloaded != null) {
                    encodeBitmapToPng(downloaded, recycleInput = true)
                } else {
                    loadAppIconPng(context, source.fallbackPackageName)
                }
            }
            is ArtworkSource.AppIcon -> loadAppIconPng(context, source.packageName)
        }
    }

private fun loadBitmapFromUri(context: Context, uriString: String): Bitmap? {
    return try {
        val bytes = when {
            uriString.startsWith("http://", ignoreCase = true) ||
                uriString.startsWith("https://", ignoreCase = true) -> downloadHttpBytes(uriString)
            else -> context.contentResolver.openInputStream(Uri.parse(uriString))?.use {
                readBoundedBytes(it)
            }
        } ?: return null
        decodeSampledBitmap(bytes)
    } catch (_: Exception) {
        null
    }
}

private fun downloadHttpBytes(urlString: String): ByteArray? {
    val connection = (URI(urlString).toURL().openConnection() as? HttpURLConnection) ?: return null
    return try {
        connection.connectTimeout = HTTP_TIMEOUT_MS
        connection.readTimeout = HTTP_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        if (connection.responseCode != HttpURLConnection.HTTP_OK) {
            return null
        }
        connection.inputStream.use { readBoundedBytes(it) }
    } finally {
        connection.disconnect()
    }
}

private fun readBoundedBytes(stream: InputStream): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val read = stream.read(buffer)
        if (read <= 0) break
        total += read
        if (total > MAX_DOWNLOAD_BYTES) return null
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private fun decodeSampledBitmap(bytes: ByteArray): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

    var sampleSize = 1
    var maxDim = max(bounds.outWidth, bounds.outHeight)
    while (maxDim / 2 >= MAX_ARTWORK_SIZE_PX) {
        sampleSize *= 2
        maxDim /= 2
    }

    val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
}

private fun loadAppIconPng(context: Context, packageName: String): ByteArray {
    if (packageName.isEmpty()) return ByteArray(0)
    return try {
        val drawable = context.packageManager.getApplicationIcon(packageName)
        val bitmap = Bitmap.createBitmap(
            MAX_ARTWORK_SIZE_PX,
            MAX_ARTWORK_SIZE_PX,
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        encodeBitmapToPng(bitmap, recycleInput = true)
    } catch (_: PackageManager.NameNotFoundException) {
        ByteArray(0)
    }
}

private fun encodeBitmapToPng(bitmap: Bitmap, recycleInput: Boolean): ByteArray {
    val maxDim = max(bitmap.width, bitmap.height)
    val outputBitmap = if (maxDim > MAX_ARTWORK_SIZE_PX) {
        val scale = MAX_ARTWORK_SIZE_PX.toFloat() / maxDim
        val width = max(1, (bitmap.width * scale).roundToInt())
        val height = max(1, (bitmap.height * scale).roundToInt())
        Bitmap.createScaledBitmap(bitmap, width, height, true)
    } else {
        bitmap
    }

    return try {
        val out = ByteArrayOutputStream()
        outputBitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    } finally {
        if (outputBitmap !== bitmap) {
            outputBitmap.recycle()
        }
        if (recycleInput) {
            bitmap.recycle()
        }
    }
}
