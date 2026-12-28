package id.scrollcap.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Typeface
import android.view.WindowManager.LayoutParams
import android.net.Uri
import java.util.concurrent.Executors

class CaptureService : Service() {
    companion object {
        const val ACTION_START = "id.scrollcap.START"
        const val ACTION_CAPTURE = "id.scrollcap.CAPTURE"
        const val ACTION_FINISH = "id.scrollcap.FINISH"
        const val ACTION_CLEAR = "id.scrollcap.CLEAR"
        const val ACTION_SHOW_OVERLAY = "id.scrollcap.SHOW_OVERLAY"
        const val ACTION_EVENT = "id.scrollcap.EVENT"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        private const val CHANNEL_ID = "scrollcap_capture"
        private const val NOTIFICATION_ID = 4021
    }

    private lateinit var workerThread: HandlerThread
    private lateinit var worker: Handler
    private val mainHandler = Handler(android.os.Looper.getMainLooper())
    private val stitchExecutor = Executors.newSingleThreadExecutor()
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var width = 0
    private var height = 0
    private var density = 0
    // Newest mirrored frame: a static screen sends no new ones, so it must be kept.
    @Volatile private var latestFrame: Image? = null
    @Volatile private var finishing = false

    private var windowManager: WindowManager? = null
    private var bubbleView: TextView? = null
    private var panelView: LinearLayout? = null
    private var bubbleParams: LayoutParams? = null
    private var panelParams: LayoutParams? = null
    private var downRawX = 0f
    private var downRawY = 0f
    private var downViewX = 0
    private var downViewY = 0
    private var dragged = false

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("ScrollCapFrameReader").apply { start() }
        worker = Handler(workerThread.looper)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCaptureSession(intent)
            ACTION_CAPTURE -> requestFrameCapture()
            ACTION_FINISH -> finishCaptureSession()
            ACTION_CLEAR -> {
                CaptureRepository.clear()
                emit("cleared", 0, "Daftar screenshot dikosongkan.")
                refreshPanel()
            }
            ACTION_SHOW_OVERLAY -> {
                if (projection != null) showBubble()
                else emit("error", CaptureRepository.count(), "Mulai sesi capture terlebih dahulu untuk mengaktifkan tombol melayang.")
            }
        }
        return START_NOT_STICKY
    }

    private fun startCaptureSession(intent: Intent) {
        if (projection != null) {
            showBubble()
            return
        }
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultData == null) {
            emit("error", 0, "Izin perekaman layar tidak diterima.")
            stopSelf()
            return
        }

        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager?.defaultDisplay?.getRealMetrics(metrics)
            width = metrics.widthPixels
            height = metrics.heightPixels
            density = metrics.densityDpi
            CaptureRepository.begin(this)

            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (!finishing) {
                        emit("stopped", CaptureRepository.count(), "Sesi perekaman layar dihentikan.")
                        stopSelf()
                    }
                }
            }, mainHandler)

            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).also { reader ->
                reader.setOnImageAvailableListener({ source -> onFrameAvailable(source) }, worker)
            }
            virtualDisplay = projection?.createVirtualDisplay(
                "ScrollCapDisplay",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                worker
            )

            if (Settings.canDrawOverlays(this)) showBubble()
            emit("started", 0, "Perekaman aktif. Buka chat, gulir, lalu tekan Ambil pada tombol melayang.")
        } catch (error: Throwable) {
            emit("error", 0, "Tidak bisa memulai perekaman: ${error.message ?: "kesalahan Android"}")
            stopSelf()
        }
    }

    private fun requestFrameCapture() {
        if (projection == null || finishing) {
            emit("error", CaptureRepository.count(), "Mulai sesi perekaman dahulu.")
            return
        }
        hideOverlay()
        emit("capturing", CaptureRepository.count(), "Mengambil layar…")
        // Hide the floating controls before the next ImageReader frame is copied.
        worker.postDelayed({ saveLatestFrame() }, 280L)
    }

    private fun onFrameAvailable(source: ImageReader) {
        val image: Image = try {
            source.acquireLatestImage() ?: return
        } catch (_: Throwable) {
            return
        }
        latestFrame?.close()
        latestFrame = image
    }

    private fun saveLatestFrame() {
        if (finishing) return
        val frame = latestFrame
        if (frame == null) {
            emit("error", CaptureRepository.count(), "Layar belum siap. Coba tekan Ambil lagi.")
            showBubble()
            return
        }
        try {
            val plane = frame.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val paddedWidth = rowStride / pixelStride
            val buffer = plane.buffer.apply { rewind() } // the same frame may be saved twice
            val padded = Bitmap.createBitmap(paddedWidth, frame.height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(padded, 0, 0, frame.width, frame.height)
            if (cropped !== padded) padded.recycle()
            val count = CaptureRepository.add(this, cropped)
            cropped.recycle()
            emit("captured", count, "Bagian $count berhasil ditangkap.")
            mainHandler.post { showBubble() }
        } catch (error: Throwable) {
            emit("error", CaptureRepository.count(), "Gagal menyimpan screenshot: ${error.message ?: "memori tidak cukup"}")
            mainHandler.post { showBubble() }
        }
    }

    private fun finishCaptureSession() {
        if (finishing) return
        finishing = true
        hideOverlay()
        val files = CaptureRepository.snapshot()
        if (files.isEmpty()) {
            finishing = false
            emit("error", 0, "Ambil minimal satu bagian layar sebelum menyimpan.")
            showBubble()
            return
        }
        emit("stitching", files.size, "Menggabungkan ${files.size} bagian screenshot…")
        // Stop mirroring before image processing; the saved frames remain in the app cache.
        stopProjectionOnly()
        stitchExecutor.execute {
            try {
                val uri: Uri = Stitcher.stitchAndSave(this, files)
                CaptureRepository.clear()
                emit("finished", files.size, "Screenshot panjang tersimpan di Galeri > Pictures > ScrollCap.", uri.toString())
            } catch (error: Throwable) {
                emit("error", files.size, "Penggabungan gagal: ${error.message ?: "memori tidak cukup"}. Coba kurangi jumlah bagian.")
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun stopProjectionOnly() {
        try { virtualDisplay?.release() } catch (_: Throwable) { }
        virtualDisplay = null
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) { }
        try { imageReader?.close() } catch (_: Throwable) { }
        imageReader = null
        latestFrame = null // closed together with the reader
        try { projection?.stop() } catch (_: Throwable) { }
        projection = null
    }

    private fun emit(event: String, count: Int, message: String, uri: String? = null) {
        val intent = Intent(ACTION_EVENT).setPackage(packageName)
            .putExtra("event", event)
            .putExtra("count", count)
            .putExtra("message", message)
        if (uri != null) intent.putExtra("uri", uri)
        sendBroadcast(intent)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL_ID, "ScrollCap screen capture", NotificationManager.IMPORTANCE_LOW)
            channel.description = "Ditampilkan selama sesi screenshot lintas aplikasi aktif."
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, CaptureService::class.java).setAction(ACTION_FINISH)
        val pending = PendingIntent.getService(this, 9, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("ScrollCap sedang aktif")
            .setContentText("Buka chat, gulir, lalu gunakan tombol melayang untuk menangkap bagian layar.")
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_save, "Selesai", pending)
            .build()
    }

    // --- Floating controls ---
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun overlayParams(width: Int, height: Int): LayoutParams = LayoutParams(
        width,
        height,
        LayoutParams.TYPE_APPLICATION_OVERLAY,
        LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun showBubble() {
        if (!Settings.canDrawOverlays(this) || finishing) return
        mainHandler.post {
            if (bubbleView != null) return@post
            val bubble = TextView(this).apply {
                text = "SC"
                textSize = 16f
                setTextColor(Color.WHITE)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.rgb(64, 105, 255))
                    setStroke(dp(2), Color.WHITE)
                }
                elevation = dp(8).toFloat()
            }
            val params = overlayParams(dp(58), dp(58)).apply {
                x = dp(10)
                y = (resources.displayMetrics.heightPixels * 0.42f).toInt()
            }
            bubble.setOnTouchListener { view, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        downViewX = params.x
                        downViewY = params.y
                        dragged = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downRawX).toInt()
                        val dy = (event.rawY - downRawY).toInt()
                        if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > dp(7)) dragged = true
                        params.x = (downViewX + dx).coerceAtLeast(0)
                        params.y = (downViewY + dy).coerceAtLeast(0)
                        try { windowManager?.updateViewLayout(view, params) } catch (_: Throwable) { }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragged) showPanel()
                        true
                    }
                    else -> true
                }
            }
            bubbleView = bubble
            bubbleParams = params
            try { windowManager?.addView(bubble, params) } catch (_: Throwable) { bubbleView = null }
        }
    }

    private fun showPanel() {
        if (panelView != null) {
            hidePanel()
            return
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(20, 27, 43))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.rgb(86, 105, 145))
            }
            elevation = dp(12).toFloat()
        }
        val title = TextView(this).apply {
            text = "SCROLLCAP  •  ${CaptureRepository.count()} bagian"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(2), 0, dp(2), dp(8))
        }
        panel.addView(title)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(panelButton("📸 Ambil") { requestFrameCapture() }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(5) })
        row.addView(panelButton("Selesai") { finishCaptureSession() }, LinearLayout.LayoutParams(0, dp(42), 1f).apply { marginEnd = dp(5) })
        row.addView(panelButton("Tutup") { hideOverlay() }, LinearLayout.LayoutParams(dp(58), dp(42)))
        panel.addView(row)

        val p = overlayParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
        val metrics = resources.displayMetrics
        val bubbleX = bubbleParams?.x ?: dp(10)
        p.x = if (bubbleX > metrics.widthPixels / 2) (bubbleX - dp(270)).coerceAtLeast(0) else (bubbleX + dp(66)).coerceAtMost(metrics.widthPixels - dp(250))
        p.y = (bubbleParams?.y ?: dp(250)).coerceAtLeast(dp(10))
        panelView = panel
        panelParams = p
        try { windowManager?.addView(panel, p) } catch (_: Throwable) { panelView = null }
    }

    private fun panelButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 11f
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(11).toFloat()
            setColor(Color.rgb(55, 76, 122))
        }
        setOnClickListener { action() }
    }

    private fun refreshPanel() {
        mainHandler.post {
            if (panelView != null) {
                hidePanel()
                showPanel()
            }
        }
    }

    private fun hidePanel() {
        panelView?.let { try { windowManager?.removeView(it) } catch (_: Throwable) { } }
        panelView = null
        panelParams = null
    }

    private fun hideOverlay() {
        mainHandler.post {
            hidePanel()
            bubbleView?.let { try { windowManager?.removeView(it) } catch (_: Throwable) { } }
            bubbleView = null
            bubbleParams = null
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        hideOverlay()
        stopProjectionOnly()
        stitchExecutor.shutdown()
        workerThread.quitSafely()
        super.onDestroy()
    }
}
