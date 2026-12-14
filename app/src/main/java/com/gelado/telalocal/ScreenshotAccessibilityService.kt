package com.gelado.telalocal

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream

/**
 * Modo "discreto": transmite a tela tirando capturas pela API de acessibilidade.
 * Vantagem: não mostra o indicador de captura de tela nem notificação fixa.
 * Desvantagem: taxa de quadros baixa (~1 a 3 fps) e precisa da permissão de Acessibilidade.
 */
class ScreenshotAccessibilityService : AccessibilityService() {

    companion object {
        private const val FRAME_DELAY_MS = 500L
        private const val MAX_WIDTH = 720
        private const val JPEG_QUALITY = 60

        @Volatile
        var instance: ScreenshotAccessibilityService? = null
            private set

        @Volatile
        var isStreaming: Boolean = false
            private set

        val isConnected: Boolean
            get() = instance != null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var streaming = false
    private var inFlight = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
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
        StreamServer.start()
        schedule(0L)
    }

    fun stopStreaming() {
        streaming = false
        isStreaming = false
        handler.removeCallbacksAndMessages(null)
        inFlight = false
        StreamServer.stop()
    }

    private fun schedule(delayMs: Long) {
        if (!streaming) return
        handler.postDelayed({ capture() }, delayMs)
    }

    private fun capture() {
        if (!streaming || inFlight) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        inFlight = true

        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            ContextCompat.getMainExecutor(this),
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    inFlight = false
                    try {
                        publish(result)
                    } catch (_: Throwable) {
                        // ignora frame com erro
                    }
                    schedule(FRAME_DELAY_MS)
                }

                override fun onFailure(errorCode: Int) {
                    inFlight = false
                    val wait = if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) 900L else 1500L
                    schedule(wait)
                }
            }
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun publish(result: ScreenshotResult) {
        val buffer = result.hardwareBuffer
        try {
            val hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return
            val softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
            hardwareBitmap.recycle()
            if (softwareBitmap != null) {
                StreamServer.latestFrame.set(toJpeg(softwareBitmap))
                softwareBitmap.recycle()
            }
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
