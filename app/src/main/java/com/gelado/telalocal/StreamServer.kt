package com.gelado.telalocal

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
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference

/**
 * Servidor HTTP local compartilhado pelos dois modos de captura.
 * O frame fica apenas em memória (nada é gravado no armazenamento).
 */
object StreamServer {

    const val PORT = 8080

    val latestFrame = AtomicReference<ByteArray?>(null)

    @Volatile
    private var engine: ApplicationEngine? = null

    val isRunning: Boolean
        get() = engine != null

    @Synchronized
    fun start() {
        if (engine != null) return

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

        engine = embeddedServer(CIO, host = "0.0.0.0", port = PORT) {
            routing {
                get("/") {
                    call.respondText(html, ContentType.Text.Html)
                }
                get("/stream") {
                    call.respondBytesWriter(ContentType.parse("multipart/x-mixed-replace; boundary=frame")) {
                        while (true) {
                            val jpeg = latestFrame.get()
                            if (jpeg != null) {
                                writeStringUtf8("--frame\r\n")
                                writeStringUtf8("Content-Type: image/jpeg\r\n")
                                writeStringUtf8("Content-Length: ${jpeg.size}\r\n\r\n")
                                writeFully(jpeg, 0, jpeg.size)
                                writeStringUtf8("\r\n")
                                flush()
                            }
                            delay(100)
                        }
                    }
                }
            }
        }.also { it.start(wait = false) }
    }

    @Synchronized
    fun stop() {
        try { engine?.stop(500, 1000) } catch (_: Throwable) {}
        engine = null
        latestFrame.set(null)
    }

    fun url(): String? = getLocalIpAddress()?.let { "http://$it:$PORT" }

    private fun getLocalIpAddress(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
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
}
