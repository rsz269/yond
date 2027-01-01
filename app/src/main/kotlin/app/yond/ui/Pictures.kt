package app.yond.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import android.util.LruCache
import app.yond.Attached
import app.yond.Backend
import app.yond.core.Attachment
import app.yond.core.Picture
import app.yond.core.RpcException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Small versions of pictures, as many as there is a little memory for. */
class Thumbnails(private val backend: Backend) {
    private val memory = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 16).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    /** If we have it at hand. */
    operator fun get(id: String?, picture: Picture): Bitmap? = memory[key(id, picture)]

    /** Takes as long as it takes to get a connection. Fails with an [RpcException], a ConnectionException or an [IOException]. */
    suspend fun load(id: String, picture: Picture): Bitmap {
        val data = backend.thumbnail(id, picture)
        val bitmap = withContext(Dispatchers.Default) { decodePicture(data, 2_000) }
        memory.put(key(id, picture), bitmap)
        return bitmap
    }

    /** Makes a picture ready to be sent. Fails with an [IOException] if it is none. */
    suspend fun attach(file: ByteArray): Attached = withContext(Dispatchers.Default) {
        val (attachment, bitmap) = attachment(file)
        val attached = Attached(attachment)
        val scale = 400f / max(bitmap.height, 400)
        memory.put(key(null, attached.picture), Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true))
        attached
    }

    private fun key(id: String?, picture: Picture) = picture.blob ?: "$id ${picture.occasion} ${picture.path}"
}

/** Upright, and smaller if it would be longer or wider than [limit]. Fails with an [IOException]. */
fun decodePicture(data: ByteArray, limit: Int): Bitmap {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val (width, height) = info.size.width to info.size.height
            val longest = max(width, height)
            if (longest > limit) decoder.setTargetSize((width.toLong() * limit / longest).toInt().coerceAtLeast(1), (height.toLong() * limit / longest).toInt().coerceAtLeast(1))
        }
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, options)
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (max(options.outWidth, options.outHeight) / options.inSampleSize > limit) options.inSampleSize *= 2
    val bitmap = BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: throw IOException("not a picture")
    val degrees = when (ExifInterface(data.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> return bitmap
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true)
}

/** As the agent gets it: no larger than it needs, and without what else the file tells, such as where a photo was taken. */
private fun attachment(file: ByteArray): Pair<Attachment, Bitmap> {
    var bitmap = decodePicture(file, MAX_SENT)
    if (bitmap.hasAlpha()) {
        val opaque = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        Canvas(opaque).run {
            drawColor(Color.WHITE)
            drawBitmap(bitmap, 0f, 0f, null)
        }
        bitmap = opaque
    }
    val data = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    return Attachment("image/jpeg", data) to bitmap
}

private const val MAX_SENT = 2_400 // most phones' screenshots stay as they are
