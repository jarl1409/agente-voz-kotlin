package com.estudio.agentevoz

import org.junit.Assert.*
import org.junit.Test

class IncidentLogTest {
    @Test fun recentEventsSurviveRestartAndCanBeCleared() {
        var saved = ""
        val log = IncidentLog()
        log.restore("") { saved = it }
        log.record(Issue.PANTALLA_CAMBIO, Kind.CLICK)
        log.record(Issue.MODELO_HTTP, code = 503)
        log.record(Issue.RECONOCIMIENTO_LOCAL, code = 11)
        val restored = IncidentLog()
        restored.restore(saved) { saved = it }
        val report = restored.report()
        assertEquals(log.report(), report)
        assertTrue(report.contains("Errores: 2 · Bloqueos: 1"))
        assertTrue(report.contains("MODELO_HTTP (503)"))
        assertTrue(report.contains("PANTALLA_CAMBIO · CLICK"))
        assertTrue(report.indexOf("RECONOCIMIENTO_LOCAL (11)") < report.indexOf("MODELO_HTTP"))
        restored.clear()
        assertEquals("", saved)
        assertTrue(restored.report().contains("Sin incidentes"))
    }

    @Test fun onlyLastFiftyAreCounted() {
        val log = IncidentLog()
        log.record(Issue.SEGURIDAD)
        repeat(50) { log.record(Issue.MODELO_RED) }
        assertFalse(log.report().contains("SEGURIDAD"))
        assertTrue(log.summary().contains("Errores: 50 · Bloqueos: 0"))
    }

    @Test fun persistedFreeTextIsNeverExported() {
        val log = IncidentLog()
        log.restore("123|María|CLICK|9\n456|MODELO_HTTP|secreto|123456\ntexto privado") {}
        val report = log.report()
        assertTrue(report.contains("MODELO_HTTP"))
        listOf("María", "secreto", "123456", "texto privado").forEach { assertFalse(report.contains(it)) }
    }
}
