package com.estudio.agentevoz

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.tts.TextToSpeech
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
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("agente_voz", MODE_PRIVATE)

        etBaseUrl = findViewById(R.id.et_base_url)
        etApiKey = findViewById(R.id.et_api_key)
        val btnAccessibility = findViewById<Button>(R.id.btn_accessibility)
        val btnTest = findViewById<Button>(R.id.btn_test)
        val btnStart = findViewById<Button>(R.id.btn_start)

        etBaseUrl.setText(prefs.getString("base_url", ""))
        etApiKey.setText(prefs.getString("api_key", ""))

        btnAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnTest.setOnClickListener {
            saveConfig()
            if (ensureMicPermission()) {
                speak("Hola, esto es una prueba de lectura en voz alta.")
            }
        }

        btnStart.setOnClickListener {
            saveConfig()
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
                Toast.makeText(this, "Activa la superposición y vuelve aquí.", Toast.LENGTH_LONG).show()
            } else {
                FloatingMicService.start(this)
                Toast.makeText(this, "Botón flotante activado.", Toast.LENGTH_SHORT).show()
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
            .apply()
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
