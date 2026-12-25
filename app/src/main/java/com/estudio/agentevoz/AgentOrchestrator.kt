package com.estudio.agentevoz

import android.content.Context
import android.os.Handler
import android.os.Looper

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

    fun onUserSpoke(intent: String) {
        val trimmed = intent.trim().lowercase()

        if (pendingAction != null && isConfirmation(trimmed)) {
            val action = pendingAction!!
            pendingAction = null
            speech.speak("Voy a ${actionText(action)}.") {
                execute(action)
                speech.listen()
            }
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
            speech.speak(result.say) {
                execute(result)
                speech.listen()
            }
        }
    }

    private fun execute(action: LlmAction) {
        val service = VoiceAgentService.instance
        when (action.action) {
            "click" -> {
                val ok = service?.clickByText(action.target) ?: false
                if (!ok) speech.speak("No encontré el elemento para pulsar.")
            }
            "back" -> service?.goBack()
            "home" -> service?.goHome()
            "open_app" -> {
                val ok = service?.openAppByName(context, action.target) ?: false
                if (!ok) speech.speak("No encontré la aplicación ${action.target}.")
            }
            else -> Unit
        }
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
