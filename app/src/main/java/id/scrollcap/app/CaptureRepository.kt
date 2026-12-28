package id.scrollcap.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Temporary screenshot storage. Screens are written to disk immediately to limit RAM use. */
object CaptureRepository {
    private val lock = Any()
    private val frames = mutableListOf<File>()
    private var sessionDir: File? = null

    fun begin(context: Context) = synchronized(lock) {
        sessionDir?.deleteRecursively()
        frames.clear()
        sessionDir = File(context.cacheDir, "scrollcap-session").apply { mkdirs() }
    }

    fun add(context: Context, bitmap: Bitmap): Int = synchronized(lock) {
        if (sessionDir == null) begin(context)
        val file = File(sessionDir!!, "frame_${(frames.size + 1).toString().padStart(3, '0')}.png")
        file.outputStream().buffered().use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Gagal menyimpan gambar sementara." }
        }
        frames.add(file)
        frames.size
    }

    fun snapshot(): List<File> = synchronized(lock) { frames.toList() }
    fun count(): Int = synchronized(lock) { frames.size }

    fun clear() = synchronized(lock) {
        frames.clear()
        sessionDir?.deleteRecursively()
        sessionDir = null
    }
}

object Stitcher {
    private const val MAX_OUTPUT_HEIGHT = 22_000
    private const val MAX_OUTPUT_PIXELS = 32_000_000L

    /** Finds the shared vertical area between two consecutive manual captures. */
    private fun findOverlap(previous: Bitmap, current: Bitmap): Int {
        val width = previous.width
        val height = previous.height
        if (current.width != width || current.height != height || height < 200) return 0

        val minOverlap = (height * 0.08f).toInt().coerceAtLeast(40)
        val maxOverlap = (height * 0.90f).toInt()
        val xStep = (width / 36).coerceAtLeast(1)
        val xSamples = (xStep / 2 until width step xStep).toList()
        var bestOverlap = 0
        var bestScore = Double.MAX_VALUE

        for (overlap in minOverlap..maxOverlap) {
            var total = 0L
            var samples = 0
            // Several rows across the overlap help avoid matching one repeated toolbar row.
            for (sampleRow in 0..8) {
                val offset = ((overlap - 1) * sampleRow) / 8
                val yPrevious = height - overlap + offset
                val yCurrent = offset
                for (x in xSamples) {
                    val a = previous.getPixel(x, yPrevious)
                    val b = current.getPixel(x, yCurrent)
                    val la = (((a shr 16) and 0xff) * 30 + ((a shr 8) and 0xff) * 59 + (a and 0xff) * 11) / 100
                    val lb = (((b shr 16) and 0xff) * 30 + ((b shr 8) and 0xff) * 59 + (b and 0xff) * 11) / 100
                    total += kotlin.math.abs(la - lb)
                    samples++
                }
            }
            val score = total.toDouble() / samples.coerceAtLeast(1)
            if (score < bestScore) {
                bestScore = score
                bestOverlap = overlap
            }
        }
        // If there is no convincing match, append the whole frame rather than cutting content.
        return if (bestScore <= 30.0) bestOverlap else 0
    }

    fun stitchAndSave(context: Context, files: List<File>): Uri {
        require(files.isNotEmpty()) { "Belum ada screenshot yang diambil." }

        val overlaps = MutableList(files.size) { 0 }
        var previous: Bitmap? = null
        var baseWidth = 0
        var baseHeight = 0
        var combinedHeight = 0

        // First pass: compute overlaps without keeping every source bitmap in memory.
        files.forEachIndexed { index, file ->
            val bitmap = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                ?: throw IllegalStateException("Frame ${index + 1} tidak bisa dibaca.")
            if (index == 0) {
                baseWidth = bitmap.width
                baseHeight = bitmap.height
                combinedHeight = bitmap.height
            } else {
                val prev = previous ?: throw IllegalStateException("Data frame sebelumnya hilang.")
                require(bitmap.width == baseWidth && bitmap.height == baseHeight) {
                    "Ukuran layar berubah. Ulangi sesi dengan orientasi layar yang sama."
                }
                val overlap = findOverlap(prev, bitmap)
                overlaps[index] = overlap
                combinedHeight += (bitmap.height - overlap)
            }
            previous?.recycle()
            previous = bitmap
        }
        previous?.recycle()

        val safeHeight = combinedHeight.coerceAtMost(MAX_OUTPUT_HEIGHT)
        var scale = safeHeight.toFloat() / combinedHeight.toFloat()
        val projectedPixels = baseWidth.toDouble() * combinedHeight.toDouble() * scale.toDouble() * scale.toDouble()
        if (projectedPixels > MAX_OUTPUT_PIXELS) {
            scale *= kotlin.math.sqrt(MAX_OUTPUT_PIXELS.toDouble() / projectedPixels).toFloat()
        }
        val outWidth = (baseWidth * scale).toInt().coerceAtLeast(1)
        val outHeight = (combinedHeight * scale).toInt().coerceAtLeast(1)
        val output = Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(output)
        canvas.drawColor(android.graphics.Color.WHITE)
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG)
        var cursor = 0

        try {
            files.forEachIndexed { index, file ->
                val bitmap = android.graphics.BitmapFactory.decodeFile(file.absolutePath)
                    ?: throw IllegalStateException("Frame ${index + 1} tidak bisa dibaca saat penggabungan.")
                val sourceTop = overlaps[index]
                val source = android.graphics.Rect(0, sourceTop, bitmap.width, bitmap.height)
                val pieceHeight = bitmap.height - sourceTop
                val destination = android.graphics.Rect(
                    0,
                    (cursor * scale).toInt(),
                    outWidth,
                    ((cursor + pieceHeight) * scale).toInt()
                )
                canvas.drawBitmap(bitmap, source, destination, paint)
                cursor += pieceHeight
                bitmap.recycle()
            }

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "ScrollCap_$stamp.png")
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ScrollCap")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Tidak bisa membuat file di Galeri.")
            try {
                resolver.openOutputStream(uri)?.use { stream ->
                    check(output.compress(Bitmap.CompressFormat.PNG, 100, stream)) { "Gagal menulis PNG." }
                } ?: throw IllegalStateException("Tidak bisa membuka file hasil.")
                if (Build.VERSION.SDK_INT >= 29) {
                    val ready = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                    resolver.update(uri, ready, null, null)
                }
                return uri
            } catch (error: Throwable) {
                resolver.delete(uri, null, null)
                throw error
            }
        } finally {
            output.recycle()
        }
    }
}
