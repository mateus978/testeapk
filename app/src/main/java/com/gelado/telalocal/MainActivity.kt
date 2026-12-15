package com.gelado.telalocal

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private companion object {
        const val SENHA_COMPARTILHAR = "compartilhar123"
    }

    private lateinit var statusText: TextView
    private lateinit var urlText: TextView
    private lateinit var modoRapido: Button
    private lateinit var modoDiscreto: Button
    private lateinit var parar: Button

    private val uiHandler = Handler(Looper.getMainLooper())
    private val refreshTask = object : Runnable {
        override fun run() {
            refreshUi()
            uiHandler.postDelayed(this, 1000)
        }
    }

    private var pendingStart: (() -> Unit)? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            ensureNotificationPermissionThenStart(result.resultCode, data)
        } else {
            toast("Permissão de captura negada")
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        pendingStart?.invoke()
        pendingStart = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        urlText = findViewById(R.id.urlText)
        modoRapido = findViewById(R.id.modoRapido)
        modoDiscreto = findViewById(R.id.modoDiscreto)
        parar = findViewById(R.id.pararButton)

        modoRapido.setOnClickListener {
            pedirSenha("Iniciar compartilhamento") {
                ScreenshotAccessibilityService.instance?.stopStreaming()
                requestProjection()
            }
        }

        modoDiscreto.setOnClickListener {
            pedirSenha("Iniciar compartilhamento") {
                startDiscreteMode()
            }
        }

        parar.setOnClickListener {
            pedirSenha("Parar compartilhamento") {
                stopFastMode()
                ScreenshotAccessibilityService.instance?.stopStreaming()
                refreshUi()
            }
        }

        handleStopPasswordIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        uiHandler.removeCallbacks(refreshTask)
        uiHandler.post(refreshTask)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(refreshTask)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleStopPasswordIntent(intent)
    }

    private fun handleStopPasswordIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(ScreenCaptureService.EXTRA_ASK_STOP_PASSWORD, false) == true) {
            intent.removeExtra(ScreenCaptureService.EXTRA_ASK_STOP_PASSWORD)
            uiHandler.post { pedirSenha("Parar compartilhamento") {
                stopFastMode()
                ScreenshotAccessibilityService.instance?.stopStreaming()
                refreshUi()
            } }
        }
    }

    private fun refreshUi() {
        val fast = ScreenCaptureService.isRunning
        val discrete = ScreenshotAccessibilityService.isStreaming
        val streaming = fast || discrete

        val base = when {
            fast -> "Transmitindo · modo rápido (com indicador do Android)"
            discrete -> "Transmitindo · modo discreto (sem indicador)"
            isAccessibilityEnabled() -> "Parado · acessibilidade já ativada"
            else -> "Parado"
        }
        val extra = StreamServer.lastError?.let { " · $it" } ?: ""
        statusText.text = base + extra

        val url = if (streaming) StreamServer.url() else null
        urlText.text = if (url != null) "Link: $url" else "Link: -"

        modoRapido.isEnabled = !streaming
        modoDiscreto.isEnabled = !streaming
        parar.isEnabled = streaming
    }

    private fun requestProjection() {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun ensureNotificationPermissionThenStart(resultCode: Int, data: Intent) {
        val start: () -> Unit = {
            val i = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, data)
            }
            ContextCompat.startForegroundService(this, i)
            uiHandler.postDelayed({ refreshUi() }, 600)
        }

        if (Build.VERSION.SDK_INT >= 33) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingStart = start
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        start()
    }

    private fun startDiscreteMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            toast("Este modo precisa de Android 11 ou superior")
            return
        }

        if (!isAccessibilityEnabled()) {
            toast("Ative o serviço \"Smart Switch\" em Acessibilidade")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        val service = ScreenshotAccessibilityService.instance
        if (service == null) {
            toast("Serviço de acessibilidade iniciando, tente de novo em instantes")
            return
        }

        stopFastMode()
        service.startStreaming()
        uiHandler.postDelayed({ refreshUi() }, 500)
    }

    private fun stopFastMode() {
        val i = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        startService(i)
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = "$packageName/${ScreenshotAccessibilityService::class.java.name}"
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun pedirSenha(titulo: String, aoConfirmar: () -> Unit) {
        val input = EditText(this).apply {
            hint = "Senha"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val container = android.widget.FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(titulo)
            .setMessage("Digite a senha para continuar.")
            .setView(container)
            .setPositiveButton("Confirmar") { _, _ ->
                val senha = input.text?.toString().orEmpty()
                if (senha == SENHA_COMPARTILHAR) {
                    aoConfirmar()
                } else {
                    toast("Senha incorreta")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
