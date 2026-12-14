package com.gelado.telalocal

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Servidor HTTP local compartilhado pelos dois modos de captura.
 * Os frames ficam apenas em memória (nada é gravado no armazenamento).
 */
object StreamServer {

    const val PORT = 8080
    private const val PREFS = "tela_local"
    private const val KEY_HIDDEN = "launcher_hidden"

    val latestFrame = AtomicReference<ByteArray?>(null)
    val frames = AtomicLong(0)

    @Volatile
    var lastError: String? = null

    @Volatile
    var mode: String = "off"

    @Volatile
    private var engine: ApplicationEngine? = null

    private var appContext: Context? = null

    val isRunning: Boolean
        get() = engine != null

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    @Synchronized
    fun start() {
        if (engine != null) return
        frames.set(0)
        lastError = null

        val page = """
            <!doctype html>
            <html lang="pt-BR">
            <head>
              <meta charset="utf-8"/>
              <meta name='viewport' content='width=device-width, initial-scale=1'/>
              <title>Tela Local</title>
              <style>
                *{box-sizing:border-box}
                body{margin:0;background:#0b0b0d;color:#e9e9ec;font-family:system-ui,-apple-system,sans-serif}
                .top{display:flex;flex-wrap:wrap;gap:14px;align-items:center;padding:10px 14px;background:#16171b;border-bottom:1px solid #2a2c33;position:sticky;top:0;z-index:5}
                .top label{display:flex;gap:8px;align-items:center;font-size:14px;cursor:pointer;user-select:none}
                input[type=checkbox]{width:18px;height:18px;accent-color:#3b82f6}
                .info{font-size:12px;opacity:.65;margin-left:auto}
                img{width:100%;height:auto;display:block}
              </style>
            </head>
            <body>
              <div class="top">
                <label><input type="checkbox" id="hideapp"/> Ocultar app da tela inicial</label>
                <span class="info" id="info">carregando...</span>
              </div>
              <img src="/stream" alt="tela"/>
              <script>
                const box = document.getElementById('hideapp');
                const info = document.getElementById('info');
                async function refresh(){
                  try{
                    const r = await fetch('/api/state', {cache:'no-store'});
                    const s = await r.json();
                    box.checked = !!s.hidden;
                    const modo = s.mode === 'off' ? 'parado' : (s.mode === 'fast' ? 'modo rápido' : 'modo discreto');
                    info.textContent = modo + ' · ' + s.frames + ' quadros' + (s.error ? ' · erro: ' + s.error : '');
                  }catch(e){ info.textContent = 'sem conexão'; }
                }
                box.addEventListener('change', async () => {
                  try{
                    await fetch('/api/hide?on=' + (box.checked ? 1 : 0));
                  }catch(e){}
                  setTimeout(refresh, 400);
                });
                setInterval(refresh, 2000);
                refresh();
              </script>
            </body>
            </html>
        """.trimIndent()

        engine = embeddedServer(CIO, host = "0.0.0.0", port = PORT) {
            routing {
                get("/") {
                    call.respondText(page, ContentType.Text.Html)
                }

                get("/api/state") {
                    val ctx = appContext
                    val hidden = ctx != null && isLauncherHidden(ctx)
                    val err = lastError?.replace("\\", " " )?.replace("\"", "'")?.take(160)
                    val json = buildString {
                        append("{")
                        append("\"mode\":\"").append(mode).append("\",")
                        append("\"hidden\":").append(hidden).append(",")
                        append("\"frames\":").append(frames.get()).append(",")
                        append("\"error\":").append(if (err == null) "null" else "\"$err\"")
                        append("}")
                    }
                    call.respondText(json, ContentType.Application.Json)
                }

                get("/api/hide") {
                    val on = call.request.queryParameters["on"] == "1"
                    val ctx = appContext
                    val ok = if (ctx != null) setLauncherHidden(ctx, on) else false
                    call.respondText(
                        if (ok) """{"ok":true,"hidden":$on}""" else """{"ok":false}""",
                        ContentType.Application.Json
                    )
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
    fun stop(expectedMode: String? = null) {
        if (expectedMode != null && mode != expectedMode) return
        try { engine?.stop(500, 1000) } catch (_: Throwable) {}
        engine = null
        latestFrame.set(null)
        mode = "off"
    }

    fun url(): String? = getLocalIpAddress()?.let { "http://$it:$PORT" }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isLauncherHidden(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HIDDEN, false)

    fun setLauncherHidden(context: Context, hidden: Boolean): Boolean {
        return try {
            val component = ComponentName(context, MainActivity::class.java)
            val newState = if (hidden) {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            }
            context.packageManager.setComponentEnabledSetting(
                component,
                newState,
                PackageManager.DONT_KILL_APP
            )
            prefs(context).edit().putBoolean(KEY_HIDDEN, hidden).apply()
            true
        } catch (t: Throwable) {
            lastError = "ocultar: ${t.message}"
            false
        }
    }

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
