package com.estudio.agentevoz

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.text.Normalizer
import java.util.Locale

class AgentOrchestrator(
    private val context: Context,
    private val speech: SpeechManager,
    private val llm: LlmClient
) {

    private var pendingAction: LlmAction? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val riskyKeywords = listOf(
        "pagar", "transferir", "borrar", "eliminar", "enviar", "comprar",
        "contraseña", "banco", "cuenta", "dinero", "pago"
    )

    private val helpText = "Puedes pedirme abrir una aplicación por su nombre, pulsar un botón, " +
        "volver atrás o ir al inicio. También puedes preguntarme qué aparece en la pantalla. " +
        "Di ayuda cuando quieras."

    fun onUserSpoke(intent: String) {
        val trimmed = intent.trim().lowercase()

        if (isHelpRequest(trimmed)) {
            pendingAction = null
            speech.speak(helpText) { speech.listen() }
            return
        }

        if (pendingAction != null && isConfirmation(trimmed)) {
            val action = pendingAction!!
            pendingAction = null
            speech.speak("Voy a ${actionText(action)}.") { afterAction(action) }
            return
        }
        if (pendingAction != null && isCancellation(trimmed)) {
            pendingAction = null
            speech.speak("De acuerdo, no hago nada.") { speech.listen() }
            return
        }
        pendingAction = null

        val summary = VoiceAgentService.instance?.getScreenSummary() ?: "Sin acceso a la pantalla."

        Thread {
            val result = llm.ask(summary, intent)
            mainHandler.post { handleResult(result) }
        }.start()
    }

    private fun handleResult(result: LlmAction) {
        val needsConfirm = result.needsConfirmation || isRisky(result)

        if (needsConfirm) {
            pendingAction = result
            speech.speak("${result.say} ¿Confirmo que lo haga?") { speech.listen() }
        } else {
            speech.speak(result.say) { afterAction(result) }
        }
    }

    private data class ActionOutcome(
        val readScreen: Boolean,
        val message: String? = null
    )

    private fun afterAction(action: LlmAction) {
        mainHandler.post {
            val outcome = performAction(action)
            if (!outcome.readScreen) {
                val message = outcome.message
                if (message.isNullOrBlank()) {
                    speech.listen()
                } else {
                    speech.speak(message) { speech.listen() }
                }
                return@post
            }

            // Deja tiempo a la app destino para terminar su transición de pantalla.
            mainHandler.postDelayed({
                val summary = VoiceAgentService.instance?.getSpeakableSummary()
                    ?: "No pude leer la pantalla nueva."
                val spoken = listOfNotNull(outcome.message, summary)
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                speech.speak(spoken) { speech.listen() }
            }, 650)
        }
    }

    private fun performAction(action: LlmAction): ActionOutcome {
        val service = VoiceAgentService.instance
        when (action.action) {
            "click" -> {
                val ok = service?.clickByText(action.target) ?: false
                return if (ok) {
                    ActionOutcome(readScreen = true)
                } else {
                    ActionOutcome(false, "No encontré el elemento ${action.target} para pulsar.")
                }
            }
            "back" -> {
                val ok = service?.goBack() ?: false
                return if (ok) ActionOutcome(true) else ActionOutcome(false, "No pude volver atrás.")
            }
            "home" -> {
                val ok = service?.goHome() ?: false
                return if (ok) ActionOutcome(true) else ActionOutcome(false, "No pude ir al inicio.")
            }
            "open_app" -> {
                val result = service?.openAppByName(context, action.target)
                    ?: return ActionOutcome(false, "No tengo acceso para abrir aplicaciones.")
                if (result.opened) return ActionOutcome(readScreen = true)

                val suggestions = result.suggestions
                val message = if (suggestions.isEmpty()) {
                    "No encontré la aplicación ${result.requestedName}. Di el nombre tal como aparece en el teléfono."
                } else {
                    "No encontré ${result.requestedName}. Algunas aplicaciones que puedes abrir son: " +
                        suggestions.joinToString(", ") + "."
                }
                return ActionOutcome(false, message)
            }
            else -> return ActionOutcome(readScreen = false)
        }
    }

    private fun isHelpRequest(text: String): Boolean {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase(Locale.ROOT)
        return normalized.contains("ayuda") || normalized.contains("ayudame") ||
            normalized.contains("que puedes hacer") || normalized == "comandos"
    }

    private fun isConfirmation(text: String): Boolean =
        text == "sí" || text == "si" || text.contains("confirmar") ||
            text.contains("dale") || text.contains("adelante") ||
            text == "claro" || text == "ok" || text == "de acuerdo"

    private fun isCancellation(text: String): Boolean =
        text == "no" || text.contains("cancelar") || text.contains("para")

    private fun isRisky(action: LlmAction): Boolean {
        val text = (action.target + " " + action.say).lowercase()
        return riskyKeywords.any { text.contains(it) }
    }

    private fun actionText(action: LlmAction): String = when (action.action) {
        "click" -> "pulsar ${action.target}"
        "back" -> "volver atrás"
        "home" -> "ir al inicio"
        "open_app" -> "abrir ${action.target}"
        else -> "hacer lo que pediste"
    }
}
