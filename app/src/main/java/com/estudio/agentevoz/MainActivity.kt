package com.estudio.agentevoz

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.Editable
import android.text.TextWatcher
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var etBaseUrl: EditText
    private lateinit var etApiKey: EditText
    private lateinit var etModel: EditText
    private lateinit var tvConnectionStatus: TextView
    private lateinit var btnConnection: Button
    private lateinit var btnStart: Button
    private var connectionTestRunning = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("agente_voz", MODE_PRIVATE)

        etBaseUrl = findViewById(R.id.et_base_url)
        etApiKey = findViewById(R.id.et_api_key)
        etModel = findViewById(R.id.et_model)
        tvConnectionStatus = findViewById(R.id.tv_connection_status)
        val btnAccessibility = findViewById<Button>(R.id.btn_accessibility)
        val btnTest = findViewById<Button>(R.id.btn_test)
        btnConnection = findViewById(R.id.btn_connection)
        btnStart = findViewById(R.id.btn_start)

        etBaseUrl.setText(prefs.getString("base_url", LlmClient.DEFAULT_BASE_URL))
        etApiKey.setText(prefs.getString("api_key", ""))
        etModel.setText(prefs.getString("model", LlmClient.DEFAULT_MODEL))
        listOf(etBaseUrl, etApiKey, etModel).forEach { field ->
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    if (!connectionTestRunning) {
                        setConnectionStatus("Configuración modificada; prueba la conexión.", null)
                    }
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnTest.setOnClickListener {
            if (ensureMicPermission()) {
                speak("Hola, esto es una prueba de lectura en voz alta.")
            }
        }

        btnConnection.setOnClickListener {
            runConnectionTest(startServiceOnSuccess = false)
        }

        btnStart.setOnClickListener {
            saveConfig()
            if (!VoiceAgentService.isRunning) {
                setConnectionStatus(
                    "Accesibilidad no está activa. Activa Asistente de Voz en Ajustes.",
                    success = false
                )
                return@setOnClickListener
            }
            if (!ensureMicPermission()) return@setOnClickListener
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
                Toast.makeText(this, "Activa la superposición y vuelve aquí.", Toast.LENGTH_LONG).show()
            } else {
                runConnectionTest(startServiceOnSuccess = true)
            }
        }

        initTts()
        updateStatus()
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("es", "CO")
                tts?.setSpeechRate(0.85f)
                ttsReady = true
            }
        }
    }

    private fun speak(text: String) {
        if (ttsReady) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "test")
        } else {
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        }
    }

    private fun saveConfig() {
        prefs.edit()
            .putString("base_url", etBaseUrl.text.toString().trim())
            .putString("api_key", etApiKey.text.toString().trim())
            .putString("model", etModel.text.toString().trim())
            .apply()
    }

    private fun runConnectionTest(startServiceOnSuccess: Boolean) {
        if (connectionTestRunning) return
        saveConfig()
        connectionTestRunning = true
        btnConnection.isEnabled = false
        btnStart.isEnabled = false
        etBaseUrl.isEnabled = false
        etApiKey.isEnabled = false
        etModel.isEnabled = false
        setConnectionStatus("Probando conexión con OpenCode Go…", success = null)

        val client = LlmClient(
            baseUrl = etBaseUrl.text.toString().trim(),
            apiKey = etApiKey.text.toString().trim(),
            model = etModel.text.toString().trim(),
            sessionId = LlmClient.getOrCreateSessionId(this)
        )
        Thread {
            val result = client.testConnection()
            runOnUiThread {
                connectionTestRunning = false
                btnConnection.isEnabled = true
                btnStart.isEnabled = true
                etBaseUrl.isEnabled = true
                etApiKey.isEnabled = true
                etModel.isEnabled = true
                setConnectionStatus(result.message, result.success)
                if (result.success && startServiceOnSuccess) {
                    FloatingMicService.start(this)
                    Toast.makeText(
                        this,
                        "Conexión confirmada. Micrófono flotante activado.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    private fun setConnectionStatus(message: String, success: Boolean?) {
        tvConnectionStatus.text = message
        tvConnectionStatus.setTextColor(
            when (success) {
                true -> Color.rgb(27, 128, 57)
                false -> Color.rgb(183, 28, 28)
                null -> Color.DKGRAY
            }
        )
    }

    private fun ensureMicPermission(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            return true
        }
        ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 100)
        return false
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val tvAccessibility = findViewById<TextView>(R.id.tv_accessibility_status)
        val tvMic = findViewById<TextView>(R.id.tv_mic_status)
        val tvOverlay = findViewById<TextView>(R.id.tv_overlay_status)

        tvAccessibility.text = "Accesibilidad: " +
            if (VoiceAgentService.isRunning) "ACTIVA" else "NO ACTIVA"

        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        tvMic.text = "Micrófono: " + if (micGranted) "PERMITIDO" else "SIN PERMISO"

        tvOverlay.text = "Superposición: " +
            if (Settings.canDrawOverlays(this)) "PERMITIDA" else "NO PERMITIDA"
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
    }
}
