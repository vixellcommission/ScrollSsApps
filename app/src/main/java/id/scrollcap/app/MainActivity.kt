package id.scrollcap.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private var waitingForOverlayPermission = false
    private var receiverRegistered = false

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != CaptureService.ACTION_EVENT) return
            val event = intent.getStringExtra("event") ?: "info"
            val count = intent.getIntExtra("count", 0)
            val message = intent.getStringExtra("message") ?: ""
            val uri = intent.getStringExtra("uri")
            sendEventToPage(event, count, message, uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(15, 19, 31))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    sendEventToPage("ready", CaptureRepository.count(), "Siap digunakan.")
                }
            }
            addJavascriptInterface(Bridge(), "ScrollCap")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)

        val filter = IntentFilter(CaptureService.ACTION_EVENT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(eventReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(eventReceiver, filter)
        }
        receiverRegistered = true
    }

    private inner class Bridge {
        @JavascriptInterface
        fun beginCapture() {
            runOnUiThread { beginCaptureFlow() }
        }

        @JavascriptInterface
        fun finishCapture() {
            runOnUiThread {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_FINISH))
            }
        }

        @JavascriptInterface
        fun clearCaptures() {
            runOnUiThread {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_CLEAR))
            }
        }

        @JavascriptInterface
        fun showFloatingButton() {
            runOnUiThread {
                startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_SHOW_OVERLAY))
            }
        }

        @JavascriptInterface
        fun overlayPermissionGranted(): Boolean = Settings.canDrawOverlays(this@MainActivity)
    }

    private fun beginCaptureFlow() {
        if (!Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = true
            sendEventToPage("permission", CaptureRepository.count(), "Izinkan ScrollCap tampil di atas aplikasi lain.")
            val permissionIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            startActivity(permissionIntent)
            return
        }
        requestScreenCapturePermission()
    }

    private fun requestScreenCapturePermission() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_SCREEN_CAPTURE)
    }

    override fun onResume() {
        super.onResume()
        if (waitingForOverlayPermission && Settings.canDrawOverlays(this)) {
            waitingForOverlayPermission = false
            requestScreenCapturePermission()
        }
    }

    @Deprecated("Deprecated in Android API; kept for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SCREEN_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) {
                val serviceIntent = Intent(this, CaptureService::class.java).apply {
                    action = CaptureService.ACTION_START
                    putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                    putExtra(CaptureService.EXTRA_RESULT_DATA, data)
                }
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent) else startService(serviceIntent)
            } else {
                sendEventToPage("cancelled", CaptureRepository.count(), "Izin perekaman layar dibatalkan.")
                Toast.makeText(this, "Izin perekaman layar diperlukan untuk menangkap aplikasi lain.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun sendEventToPage(event: String, count: Int, message: String, uri: String? = null) {
        val payload = JSONObject().apply {
            put("event", event)
            put("count", count)
            put("message", message)
            if (uri != null) put("uri", uri)
        }.toString()
        if (::webView.isInitialized) {
            webView.post { webView.evaluateJavascript("window.nativeEvent && window.nativeEvent($payload);", null) }
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try { unregisterReceiver(eventReceiver) } catch (_: Throwable) { }
        }
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_SCREEN_CAPTURE = 7012
    }
}
