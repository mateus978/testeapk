package com.gelado.telalocal

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Servidor HTTP local simples (sem bibliotecas externas) usado pelos dois modos.
 * Os frames ficam apenas em memória: nada é gravado no armazenamento.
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
    private var running = false

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    private var appContext: Context? = null

    val isRunning: Boolean
        get() = running

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    @Synchronized
    fun start() {
        if (running) return
        running = true
        frames.set(0)
        lastError = null
        Log.d("TelaLocal", "iniciando servidor HTTP")
        acceptThread = Thread({ acceptLoop() }, "TelaLocalHttp").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop(expectedMode: String? = null) {
        if (expectedMode != null && mode != expectedMode) return
        running = false
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        acceptThread = null
        latestFrame.set(null)
        mode = "off"
    }

    private fun acceptLoop() {
        try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(PORT))
            serverSocket = socket
            Log.d("TelaLocal", "servidor ouvindo na porta $PORT")
            while (running) {
                val client = try {
                    socket.accept()
                } catch (t: Throwable) {
                    break
                }
                Thread({ handleClient(client) }, "TelaLocalClient").apply {
                    isDaemon = true
                    start()
                }
            }
        } catch (t: Throwable) {
            lastError = "servidor: ${t.javaClass.simpleName} ${t.message}"
            Log.e("TelaLocal", "falha ao abrir servidor", t)
        } finally {
            running = false
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.use { socket ->
                socket.soTimeout = 15000
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                // consome os cabeçalhos
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val target = parts[1]
                val path = target.substringBefore('?')
                val query = target.substringAfter('?', "")

                val out = socket.getOutputStream()
                when (path) {
                    "/" -> sendText(out, "text/html; charset=utf-8", pageHtml())
                    "/api/state" -> sendJson(out, stateJson())
                    "/api/hide" -> {
                        val on = query.split("&").any { it == "on=1" }
                        val ctx = appContext
                        val ok = ctx != null && setLauncherHidden(ctx, on)
                        sendJson(out, if (ok) "{\"ok\":true,\"hidden\":$on}" else "{\"ok\":false}")
                    }
                    "/stream" -> streamFrames(out)
                    else -> sendText(out, "text/plain; charset=utf-8", "not found")
                }
            }
        } catch (_: Throwable) {
            // cliente desconectou
        }
    }

    private fun streamFrames(out: OutputStream) {
        out.write(
            (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n" +
                    "Cache-Control: no-cache, no-store\r\n" +
                    "Connection: close\r\n" +
                    "Pragma: no-cache\r\n\r\n"
                ).toByteArray(Charsets.ISO_8859_1)
        )
        out.flush()

        while (running) {
            val jpeg = latestFrame.get()
            if (jpeg != null) {
                out.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.write(jpeg)
                out.write("\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }
            Thread.sleep(100)
        }
    }

    private fun sendText(out: OutputStream, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        out.write(
            (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray(Charsets.ISO_8859_1)
        )
        out.write(bytes)
        out.flush()
    }

    private fun sendJson(out: OutputStream, body: String) {
        sendText(out, "application/json; charset=utf-8", body)
    }

    private fun stateJson(): String {
        val ctx = appContext
        val hidden = ctx != null && isLauncherHidden(ctx)
        val err = lastError?.replace("\"", "'")?.take(160)
        return "{\"mode\":\"$mode\",\"hidden\":$hidden,\"frames\":${frames.get()}," +
            "\"error\":${if (err == null) "null" else "\"$err\""}}"
    }

    private fun pageHtml(): String = """
        <!doctype html>
        <html lang="pt-BR">
        <head>
          <meta charset="utf-8"/>
          <meta name='viewport' content='width=device-width, initial-scale=1'/>
          <title>Smart Switch</title>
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
            <label><input type="checkbox" id="hideapp"/> Ocultar app (tela inicial e gaveta)</label>
            <span class="info" id="info">carregando...</span>
          </div>
          <img src="/stream" alt="tela"/>
          <script>
            const box = document.getElementById('hideapp');
            const info = document.getElementById('info');
            let busy = false;
            async function refresh(){
              if (busy) return;
              try{
                const r = await fetch('/api/state', {cache:'no-store'});
                const s = await r.json();
                box.checked = !!s.hidden;
                const modo = s.mode === 'off' ? 'parado' : (s.mode === 'fast' ? 'modo rápido' : 'modo discreto');
                info.textContent = modo + ' · ' + s.frames + ' quadros' + (s.error ? ' · erro: ' + s.error : '');
              }catch(e){ info.textContent = 'sem conexão'; }
            }
            box.addEventListener('change', async () => {
              busy = true;
              const alvo = box.checked;
              try{
                const r = await fetch('/api/hide?on=' + (alvo ? 1 : 0), {cache:'no-store'});
                const s = await r.json();
                box.checked = !!s.hidden;
                if (!s.ok) info.textContent = 'não consegui ' + (alvo ? 'ocultar' : 'mostrar') + ' o app';
              }catch(e){
                box.checked = !alvo;
                info.textContent = 'sem conexão';
              }
              busy = false;
              setTimeout(refresh, 300);
            });
            setInterval(refresh, 2000);
            refresh();
          </script>
        </body>
        </html>
    """.trimIndent()

    fun url(): String? = getLocalIpAddress()?.let { "http://$it:$PORT" }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isLauncherHidden(context: Context): Boolean {
        return try {
            context.packageManager.getComponentEnabledSetting(
                ComponentName(context, MainActivity::class.java)
            ) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        } catch (_: Throwable) {
            prefs(context).getBoolean(KEY_HIDDEN, false)
        }
    }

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
            if (hidden) removeOwnTask(context)
            prefs(context).edit().putBoolean(KEY_HIDDEN, hidden).apply()
            Log.d("TelaLocal", "ocultar app: hidden=$hidden (estado real=${isLauncherHidden(context)})")
            isLauncherHidden(context) == hidden
        } catch (t: Throwable) {
            lastError = "ocultar: ${t.javaClass.simpleName} ${t.message}"
            Log.e("TelaLocal", "falha ao ocultar app", t)
            false
        }
    }

    /** Remove a tarefa do app dos "recentes" para o ícone não ficar visível lá. */
    private fun removeOwnTask(context: Context) {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                ?: return
            for (task in am.appTasks) {
                try {
                    task.finishAndRemoveTask()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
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
