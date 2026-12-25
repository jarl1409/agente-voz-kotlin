package com.estudio.agentevoz

import android.app.Application
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class VoiceApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences("diagnostico", MODE_PRIVATE)
        Diagnostics.incidents.restore(prefs.getString("events", "").orEmpty()) { encoded ->
            prefs.edit().putString("events", encoded).apply()
        }
    }
}

// Solo códigos predefinidos. No aceptar texto del usuario, de la pantalla ni de excepciones.
enum class Issue(val blocked: Boolean = false) {
    EXPIRADA(true), SIN_CONFIRMACION_PENDIENTE(true), PANTALLA_CAMBIO(true),
    CONFIRMACION_RECHAZADA(true), RESPUESTA_INVALIDA(true), SEGURIDAD(true),
    PANTALLA_PROTEGIDA(true), PANTALLA_INCOMPLETA(true), ORDEN_INVALIDA(true),
    MODELO_NO_COINCIDE(true), APP_YA_ABIERTA(true), BOTON_AUSENTE(true),
    BOTON_AMBIGUO(true), CONTACTO_INVALIDO(true), CONTACTOS_AMBIGUOS(true),
    APP_CAMBIO(true), REPETICION(true), CONTROL_SENSIBLE(true), EJECUCION_RECHAZADA(true),
    SIN_PANTALLA, SIN_CONTACTOS, CONTACTO_AUSENTE, PERFIL_AUSENTE, PERFIL_AMBIGUO, INTENCION_DESCONOCIDA,
    MODELO_JSON, MODELO_HTTP, MODELO_TIMEOUT, MODELO_RED, MODELO_CONFIGURACION,
    MODELO_RESPUESTA, MODELO_TRUNCADO, LISTA_MODELOS, PRUEBA_INCORRECTA,
    RECONOCIMIENTO_LOCAL, RECONOCIMIENTO_SISTEMA, SINTESIS, SERVICIO_VOZ, PROCESAMIENTO
}

class IncidentLog {
    private data class Event(val time: Long, val issue: Issue, val kind: Kind?, val code: Int?)
    private val events = ArrayDeque<Event>()
    private var save: (String) -> Unit = {}
    private val date = DateTimeFormatter.ofPattern("dd/MM HH:mm:ss").withZone(ZoneId.systemDefault())

    @Synchronized fun restore(encoded: String, persist: (String) -> Unit) {
        save = persist
        events.clear()
        encoded.lines().takeLast(50).forEach { line ->
            val fields = line.split('|')
            if (fields.size != 4) return@forEach
            val time = fields[0].toLongOrNull()?.takeIf { it > 0 } ?: return@forEach
            val issue = Issue.entries.find { it.name == fields[1] } ?: return@forEach
            events.addLast(Event(time, issue, Kind.entries.find { it.name == fields[2] },
                fields[3].toIntOrNull()?.takeIf { it in 0..599 }))
        }
    }

    @Synchronized fun record(issue: Issue, kind: Kind? = null, code: Int? = null) {
        if (events.size == 50) events.removeFirst()
        events.addLast(Event(System.currentTimeMillis(), issue, kind, code?.takeIf { it in 0..599 }))
        save(events.joinToString("\n") { "${it.time}|${it.issue.name}|${it.kind?.name.orEmpty()}|${it.code ?: ""}" })
    }

    @Synchronized fun clear() {
        events.clear()
        save("")
    }

    @Synchronized fun summary(): String {
        val blocks = events.count { it.issue.blocked }
        return "Errores: ${events.size - blocks} · Bloqueos: $blocks (últimos 50)"
    }

    @Synchronized fun report(): String = buildString {
        appendLine(summary())
        if (events.isEmpty()) appendLine("Sin incidentes registrados.")
        for (event in events.asReversed()) {
            append(date.format(Instant.ofEpochMilli(event.time)))
            append(if (event.issue.blocked) " BLOQUEO " else " ERROR ")
            append(event.issue.name)
            event.code?.let { append(" ($it)") }
            event.kind?.let { append(" · ${it.name}") }
            appendLine()
        }
    }
}
