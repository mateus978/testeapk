package com.gelado.telalocal

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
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
import android.os.Process
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import io.ktor.http.ContentType
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.gelado.telalocal.action.START"
        const val ACTION_STOP = "com.gelado.telalocal.action.STOP"
        const val ACTION_QUERY_STATUS = "com.gelado.telalocal.action.QUERY_STATUS"
        const val ACTION_STATUS = "com.gelado.telalocal.action.STATUS"

        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_RUNNING = "running"
        const val EXTRA_URL = "url"

        private const val CHANNEL_ID = "screen_share"
        private const val NOTIF_ID = 1001
        private const val PORT = 8080
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var server: ApplicationEngine? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null

    @Volatile
    private var running = false

    // Guarda SOMENTE o último frame em memória (não grava no armazenamento).
    private val latestFrame = AtomicReference<ByteArray?>(null)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopSharing()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                if (data != null) startSharing(resultCode, data)
            }
            ACTION_STOP -> stopSharing()
            ACTION_QUERY_STATUS -> broadcastStatus()
        }
        return START_STICKY
    }

    private fun startSharing(resultCode: Int, data: Intent) {
        if (running) {
            broadcastStatus()
            return
        }

        startForegroundWithNotification()

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mgr.getMediaProjection(resultCode, data)
        mediaProjection?.registerCallback(projectionCallback, null)

        val metrics = getDisplayMetrics()
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        handlerThread = HandlerThread("ScreenCapture", Process.THREAD_PRIORITY_BACKGROUND).also { it.start() }
        handler = Handler(handlerThread!!.looper)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    latestFrame.set(imageToJpeg(image))
                } catch (_: Throwable) {
                    // ignora frame com erro para não travar a transmissão
                } finally {
                    image.close()
                }
            }, handler)
        }

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "TelaLocal",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            handler
        )

        startHttpServer()
        running = true
        broadcastStatus()
    }

    private fun stopSharing() {
        if (!running && server == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        running = false
        latestFrame.set(null)

        try { server?.stop(1000, 2000) } catch (_: Throwable) {}
        server = null

        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null

        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null

        try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Throwable) {}
        try { mediaProjection?.stop() } catch (_: Throwable) {}
        mediaProjection = null

        try { handlerThread?.quitSafely() } catch (_: Throwable) {}
        handlerThread = null
        handler = null

        broadcastStatus()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startHttpServer() {
        val html = """
            <!doctype html>
            <html>
            <head>
              <meta name='viewport' content='width=device-width, initial-scale=1'/>
              <title>Tela Local</title>
              <style>
                body{margin:0;background:#111;color:#eee;font-family:sans-serif;text-align:center}
                img{max-width:100%;height:auto;display:block;margin:0 auto}
                .bar{padding:8px;font-size:14px}
              </style>
            </head>
            <body>
              <div class='bar'>Tela do celular (rede local)</div>
              <img src='/stream' />
            </body>
            </html>
        """.trimIndent()

        server = embeddedServer(CIO, host = "0.0.0.0", port = PORT) {
            routing {
                get("/") {
                    call.respondText(html, ContentType.Text.Html)
                }
                get("/stream") {
                    call.respondBytesWriter(ContentType.parse("multipart/x-mixed-replace; boundary=frame")) {
                        while (running) {
                            val jpeg = latestFrame.get()
                            if (jpeg != null) {
                                writeStringUtf8("--frame\r\n")
                                writeStringUtf8("Content-Type: image/jpeg\r\n")
                                writeStringUtf8("Content-Length: ${jpeg.size}\r\n\r\n")
                                writeFully(jpeg, 0, jpeg.size)
                                writeStringUtf8("\r\n")
                                flush()
                            }
                            delay(100) // ~10 fps; ajuste se quiser
                        }
                    }
                }
            }
        }.also { it.start(wait = false) }
    }

    private fun imageToJpeg(image: Image): ByteArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width

        val bitmapWidth = image.width + rowPadding / pixelStride
        val bitmap = Bitmap.createBitmap(bitmapWidth, image.height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(buffer)

        val cropped = if (bitmapWidth == image.width) {
            bitmap
        } else {
            Bitmap.createBitmap(bitmap, 0, 0, image.width, image.height)
        }

        val out = ByteArrayOutputStream()
        cropped.compress(Bitmap.CompressFormat.JPEG, 60, out)
        if (cropped !== bitmap) bitmap.recycle()
        cropped.recycle()
        return out.toByteArray()
    }

    private fun getDisplayMetrics(): DisplayMetrics {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            DisplayMetrics().apply {
                widthPixels = bounds.width()
                heightPixels = bounds.height()
                densityDpi = resources.configuration.densityDpi
            }
        } else {
            @Suppress("DEPRECATION")
            DisplayMetrics().also { wm.defaultDisplay.getRealMetrics(it) }
        }
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Compartilhamento de tela", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Mantém o compartilhamento ativo"
            nm.createNotificationChannel(ch)
        }

        val stopIntent = Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 2, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Tela Local ativa")
            .setContentText("Acesse: http://${getLocalIpAddress() ?: "seu-ip"}:$PORT")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Parar", stopPending)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun broadcastStatus() {
        val url = if (running) "http://${getLocalIpAddress() ?: "IP_DO_CELULAR"}:$PORT" else null
        val i = Intent(ACTION_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, running)
            putExtra(EXTRA_URL, url)
        }
        sendBroadcast(i)
    }

    private fun getLocalIpAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                val addrs = intf.inetAddresses
                for (addr in addrs) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr.hostAddress
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    override fun onDestroy() {
        if (running) {
            running = false
            try { server?.stop(1000, 2000) } catch (_: Throwable) {}
            try { virtualDisplay?.release() } catch (_: Throwable) {}
            try { imageReader?.close() } catch (_: Throwable) {}
            try { mediaProjection?.stop() } catch (_: Throwable) {}
            try { handlerThread?.quitSafely() } catch (_: Throwable) {}
        }
        super.onDestroy()
    }
}

