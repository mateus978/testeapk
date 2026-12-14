package com.gelado.telalocal

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream

/**
 * Modo "discreto": transmite a tela tirando capturas pela API de acessibilidade.
 * Vantagem: não mostra o indicador de captura de tela nem notificação fixa.
 * Desvantagem: taxa de quadros baixa (~1 a 2 fps) e precisa da permissão de Acessibilidade.
 */
class ScreenshotAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "TelaLocal"
        private const val MIN_DELAY_MS = 400L
        private const val MAX_DELAY_MS = 3000L
        private const val MAX_WIDTH = 720
        private const val JPEG_QUALITY = 60

        @Volatile
        var instance: ScreenshotAccessibilityService? = null
            private set

        @Volatile
        var isStreaming: Boolean = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private var streaming = false
    private var inFlight = false
    private var delayMs = MIN_DELAY_MS
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        StreamServer.init(applicationContext)
        Log.d(TAG, "serviço de acessibilidade conectado")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        stopStreaming()
        instance = null
        super.onDestroy()
    }

    fun startStreaming() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (streaming) return
        streaming = true
        isStreaming = true
        delayMs = MIN_DELAY_MS
        StreamServer.init(applicationContext)
        StreamServer.mode = "discrete"
        StreamServer.lastError = null
        StreamServer.start()
        acquireWakeLock()
        Log.d(TAG, "iniciando stream discreto")
        schedule(0L)
    }

    /**
     * Mantém a tela ligada: a API de captura não funciona com o aparelho bloqueado/desligado.
     */
    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = pm.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "TelaLocal:discrete"
            )
            lock.setReferenceCounted(false)
            lock.acquire()
            wakeLock = lock
        } catch (t: Throwable) {
            Log.w(TAG, "não foi possível manter a tela ligada", t)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    fun stopStreaming() {
        streaming = false
        isStreaming = false
        handler.removeCallbacksAndMessages(null)
        inFlight = false
        releaseWakeLock()
        StreamServer.stop()
        Log.d(TAG, "stream discreto parado")
    }

    private fun schedule(delay: Long) {
        if (!streaming) return
        handler.postDelayed({ capture() }, delay)
    }

    private fun capture() {
        if (!streaming || inFlight) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        inFlight = true

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                ContextCompat.getMainExecutor(this),
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        inFlight = false
                        try {
                            publish(result)
                            StreamServer.lastError = null
                            delayMs = MIN_DELAY_MS
                        } catch (t: Throwable) {
                            StreamServer.lastError = "frame: ${t.javaClass.simpleName} ${t.message}"
                            Log.w(TAG, "erro ao publicar frame", t)
                        }
                        schedule(delayMs)
                    }

                    override fun onFailure(errorCode: Int) {
                        inFlight = false
                        val msg = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "intervalo curto"
                            ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "display inválido"
                            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "sem acesso"
                            else -> "erro $errorCode"
                        }
                        StreamServer.lastError = msg
                        Log.w(TAG, "takeScreenshot falhou: $msg")

                        delayMs = if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            (delayMs * 3 / 2).coerceAtMost(MAX_DELAY_MS)
                        } else {
                            1500L
                        }
                        schedule(delayMs)
                    }
                }
            )
        } catch (t: Throwable) {
            inFlight = false
            StreamServer.lastError = "chamada: ${t.javaClass.simpleName} ${t.message}"
            Log.e(TAG, "erro ao chamar takeScreenshot", t)
            delayMs = (delayMs * 3 / 2).coerceAtMost(MAX_DELAY_MS)
            schedule(delayMs)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun publish(result: ScreenshotResult) {
        val buffer = result.hardwareBuffer
        try {
            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                ?: throw IllegalStateException("wrapHardwareBuffer retornou null")
            val softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("copy retornou null")
            hardwareBitmap.recycle()
            StreamServer.latestFrame.set(toJpeg(softwareBitmap))
            softwareBitmap.recycle()
            StreamServer.frames.incrementAndGet()
        } finally {
            buffer.close()
        }
    }

    private fun toJpeg(source: Bitmap): ByteArray {
        val scaled = if (source.width > MAX_WIDTH) {
            val ratio = MAX_WIDTH.toFloat() / source.width
            Bitmap.createScaledBitmap(
                source,
                MAX_WIDTH,
                (source.height * ratio).toInt().coerceAtLeast(1),
                true
            )
        } else {
            source
        }

        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        if (scaled !== source) scaled.recycle()
        return out.toByteArray()
    }
}
