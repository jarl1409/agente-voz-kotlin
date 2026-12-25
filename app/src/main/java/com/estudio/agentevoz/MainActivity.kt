package com.estudio.agentevoz

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.estudio.agentevoz.databinding.ActivityMainBinding
import kotlinx.coroutines.*

class MainActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMainBinding
    private val prefs by lazy { getSharedPreferences("agente_voz", MODE_PRIVATE) }
    private val scope = MainScope()
    private var job: Job? = null
    private var voice: SpeechManager? = null
    private lateinit var loaded: Config

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        with(ui) {
            profile.adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, Profile.entries)
            loaded = Config.load(prefs)
            profile.setSelection(loaded.profile.ordinal)
            strict.isChecked = loaded.strict
            networkVoice.isEnabled = !loaded.strict
            networkVoice.isChecked = prefs.getBoolean("network_voice", false)
            fill(loaded)
            profile.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (loaded.profile.ordinal != position) fill(Config.load(prefs, Profile.entries[position]))
                }
            }
            listOf(etBaseUrl, etApiKey, etModel, temperature, tokens, timeout).forEach { field ->
                field.doAfterTextChanged {
                    job?.cancel()
                    tvConnectionStatus.text = "Configuración modificada. Prueba la conexión."
                }
            }
            etBaseUrl.doAfterTextChanged {
                etApiKey.text.clear()
            }
            strict.setOnCheckedChangeListener { _, enabled ->
                job?.cancel()
                networkVoice.isEnabled = !enabled
                voice?.shutdown()
                voice = null
                FloatingMicService.stop(this@MainActivity)
                prefs.edit().putBoolean("strict", enabled).apply()
                tvConnectionStatus.text = "Modo cambiado. Activa de nuevo el micrófono."
            }
            networkVoice.setOnCheckedChangeListener { _, allowed ->
                voice?.shutdown()
                voice = null
                FloatingMicService.stop(this@MainActivity)
                prefs.edit().putBoolean("network_voice", allowed).apply()
                tvConnectionStatus.text = "Permiso de voz cambiado. Activa de nuevo el micrófono."
            }
            btnAccessibility.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            btnContacts.setOnClickListener {
                if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                } else requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 101)
            }
            btnTest.setOnClickListener {
                if (!mic()) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 100)
                FloatingMicService.stop(this@MainActivity)
                voice?.shutdown()
                voice = SpeechManager(this@MainActivity, strict.isChecked || !networkVoice.isChecked).apply {
                    onError = { toast(it) }
                    initTts { speak("Esta es una prueba de lectura en voz alta.") }
                }
            }
            btnConnection.setOnClickListener { checkProvider(false) }
            models.setOnClickListener { checkProvider(true) }
            btnStart.setOnClickListener {
                job?.cancel()
                val config = config() ?: return@setOnClickListener
                config.save(prefs)
                voice?.shutdown()
                voice = null
                when {
                    !VoiceAgentService.isRunning -> toast("Activa el servicio de accesibilidad.")
                    !mic() -> requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 100)
                    !Settings.canDrawOverlays(this@MainActivity) ->
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    else -> {
                        FloatingMicService.start(this@MainActivity)
                        toast("Micrófono activado.")
                    }
                }
                updateStatus()
            }
            stop.setOnClickListener {
                FloatingMicService.stop(this@MainActivity)
                root.postDelayed({ updateStatus() }, 300)
            }
            refresh.setOnClickListener { updateStatus() }
            viewReport.setOnClickListener { showReport() }
        }
    }

    private fun showReport() {
        updateStatus()
        val report = "Asistente ${BuildConfig.VERSION_NAME} · Android API ${android.os.Build.VERSION.SDK_INT}\n" +
            Diagnostics.incidents.report()
        AlertDialog.Builder(this)
            .setTitle("Historial de diagnóstico")
            .setMessage(report)
            .setPositiveButton("Copiar informe") { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Diagnóstico", report))
                toast("Informe copiado. Pégalo en el chat.")
            }
            .setNegativeButton("Cerrar", null)
            .setNeutralButton("Borrar") { _, _ ->
                AlertDialog.Builder(this)
                    .setMessage("¿Borrar el historial local de errores y bloqueos?")
                    .setPositiveButton("Borrar") { _, _ ->
                        Diagnostics.incidents.clear()
                        updateStatus()
                    }.setNegativeButton("Cancelar", null).show()
            }.show()
    }

    private fun fill(c: Config) = with(ui) {
        loaded = c
        etBaseUrl.setText(c.base)
        etApiKey.setText(c.key)
        etModel.setAdapter(ArrayAdapter<String>(this@MainActivity, android.R.layout.simple_dropdown_item_1line))
        etModel.setText(c.model, false)
        temperature.setText(c.temperature.toString())
        tokens.setText(c.tokens.toString())
        timeout.setText(c.timeout.toString())
    }

    private fun config(): Config? = with(ui) {
        val temp = temperature.text.toString().replace(',', '.').toDoubleOrNull()
        val max = tokens.text.toString().toIntOrNull()
        val seconds = timeout.text.toString().toIntOrNull()
        if (temp == null || temp !in 0.0..2.0 || max == null || max !in 8..1024 || seconds == null || seconds !in 1..300) {
            toast("Temperatura 0–2, tokens 8–1024 y tiempo 1–300 segundos.")
            return null
        }
        Config(loaded.profile, etBaseUrl.text.toString().trim(), etModel.text.toString().trim(),
            etApiKey.text.toString().trim(), strict.isChecked, temp, max, seconds, loaded.session)
    }

    private fun checkProvider(list: Boolean) {
        val config = config() ?: return
        if (runCatching { config.endpoint("models") }.isFailure) {
            ui.tvConnectionStatus.text = "URL inválida. Usa HTTPS externo o 127.0.0.1 en modo local."
            return
        }
        job?.cancel()
        config.save(prefs)
        val client = LlmClient(config)
        ui.tvConnectionStatus.text = "Consultando ${config.profile}…"
        job = scope.launch {
            try {
                if (list) {
                    val names = withContext(Dispatchers.IO) { client.models() }
                    ui.etModel.setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, names))
                    ui.etModel.requestFocus()
                    ui.etModel.showDropDown()
                    ui.tvConnectionStatus.text = "${names.size} modelos. También puedes escribir el identificador."
                } else {
                    val result = withContext(Dispatchers.IO) { client.interpret("Vuelve atrás", "", false) }
                    ui.tvConnectionStatus.text = when (result?.kind) {
                        Kind.BACK -> "Conectado. JSON válido para ${config.model}."
                        null -> Diagnostics.status
                        else -> {
                            Diagnostics.incidents.record(Issue.PRUEBA_INCORRECTA, result.kind)
                            "El modelo no interpretó la prueba correctamente."
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Diagnostics.incidents.record(Issue.LISTA_MODELOS)
                ui.tvConnectionStatus.text = "No pude consultar los modelos. Puedes escribir el identificador."
            }
            updateStatus()
        }
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun mic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() = with(ui) {
        btnContacts.text = if (checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED)
            "Contactos permitidos · Administrar" else "Permitir contactos para WhatsApp y llamadas"
        tvAccessibilityStatus.text = "Accesibilidad: " + if (VoiceAgentService.isRunning) "ACTIVA" else "NO ACTIVA"
        tvMicStatus.text = "Micrófono: " + if (mic()) "PERMITIDO" else "SIN PERMISO"
        tvOverlayStatus.text = "Superposición: " + if (Settings.canDrawOverlays(this@MainActivity)) "PERMITIDA" else "NO PERMITIDA"
        diagnostics.text = Diagnostics.display(Config.load(prefs))
    }

    override fun onDestroy() {
        scope.cancel()
        voice?.shutdown()
        super.onDestroy()
    }
}
