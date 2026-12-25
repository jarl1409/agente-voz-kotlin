package com.estudio.agentevoz

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

interface Phone {
    fun screen(): Screen?
    fun apps(): List<App>
    fun execute(action: Action, expected: Screen, stillValid: () -> Boolean): Boolean
}

interface LlmProvider {
    suspend fun interpret(text: String, screen: String, explain: Boolean): Command?
}

enum class Phase { IDLE, LISTENING, PROCESSING, WAITING_CLARIFICATION, WAITING_CONFIRMATION, EXECUTING, SPEAKING, ERROR }
data class Pending(
    val screen: Screen, val expires: Long, val command: Command,
    val options: List<Element> = emptyList(), val action: Action? = null
)
class ConversationState {
    var phase = Phase.IDLE
    var pending: Pending? = null
    var last: Command? = null
    var activeApp: String? = null
    var spoken = ""
    val history = ArrayDeque<Pair<Action, Long>>()

    fun nextTurn() = ConversationState().also {
        it.pending = pending
        it.last = last
        it.activeApp = activeApp
        it.spoken = spoken
        it.history.addAll(history)
    }
}

data class Reply(val text: String, val readAfter: Boolean = false)

class AgentOrchestrator(
    private val phone: Phone,
    private val provider: LlmProvider,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    var state = ConversationState()
        private set

    fun nextTurn() = AgentOrchestrator(phone, provider, now).also { it.state = state.nextTurn() }
    private fun blocked(reason: String): Reply {
        Diagnostics.blocked.incrementAndGet()
        return Reply(reason)
    }

    suspend fun respond(raw: String): Reply {
        state.phase = Phase.PROCESSING
        val local = LocalCommandProcessor.parse(raw)
        val pending = state.pending
        state.pending = null
        if (local != null || pending != null) Diagnostics.local.incrementAndGet()
        when (local?.kind) {
            Kind.CANCEL -> return Reply("De acuerdo, cancelado.")
            Kind.HELP -> return Reply("Puedes decir abre WhatsApp, toca un botón por su nombre, vuelve atrás, léeme la pantalla o cancela.")
            Kind.REPEAT -> {
                state.pending = pending?.takeIf { now() < it.expires }
                return Reply(if (pending != state.pending) "La solicitud venció." else state.spoken.ifBlank { "Aún no he dicho nada." })
            }
            Kind.CLARIFY -> return Reply(local.message)
            else -> Unit
        }
        if (pending != null && now() >= pending.expires) return blocked("Se acabó el tiempo. Pídemelo de nuevo.")
        if (pending == null && local?.kind == Kind.CONFIRM) return blocked("No hay nada que confirmar.")
        val screen = phone.screen() ?: return Reply("No tengo acceso a la pantalla.")
        state.activeApp = screen.app
        if (pending != null) {
            if (!ActionValidator.unchanged(pending.screen, screen)) return blocked("La pantalla cambió. Pídemelo de nuevo.")
            pending.action?.let {
                if (local?.kind != Kind.CONFIRM) return blocked("No confirmé la acción. Queda cancelada.")
                return execute(it, screen, pending.expires, confirmed = true)
            }
            val choice = ContactResolver.choose(raw, pending.options)
            if (choice == null) {
                state.pending = pending
                return Reply("¿Cuál de estas opciones? ${pending.options.joinToString(" o ") { it.label }}. También puedes cancelar.")
            }
            return select(pending.command, choice, screen, pending.expires)
        }

        if (local?.kind !in listOf(Kind.BACK, Kind.HOME, Kind.READ_SCREEN) &&
            (SafetyManager.forbidden(raw) || Regex("\\d{4,}").containsMatchIn(raw))) {
            return blocked("Por seguridad no puedo hacer eso.")
        }
        val command = local ?: run {
            if (screen.protected || raw.length !in 1..320) return blocked("No puedo interpretar esta solicitud de forma segura.")
            val explain = Regex("\\b(explica\\w*|significa|describe\\w*|resume\\w*)\\b").containsMatchIn(normalize(raw))
            val data = if (explain) screen.summary() else ""
            val result = provider.interpret(raw, data, explain)
            currentCoroutineContext().ensureActive()
            if (result == null) return Reply("No pude interpretar la solicitud. Puedes decir ayuda.")
            if (!ActionValidator.grounded(result, raw) || (explain && result.kind != Kind.CLARIFY))
                return blocked("Dime exactamente qué quieres hacer.")
            if (result.kind == Kind.CLARIFY) return Reply(if (explain) "La explicación es: ${result.message}" else "¿Puedes decirlo con más detalle?")
            result
        }
        state.last = command
        val target = normalize(command.target)
        return when (command.kind) {
            Kind.READ_SCREEN -> Reply(screen.summary())
            Kind.BACK, Kind.HOME -> execute(Action(command), screen)
            Kind.OPEN_APP -> {
                val apps = phone.apps()
                val matches = ActionValidator.apps(target, apps)
                val app = matches.singleOrNull() ?: return Reply(
                    if (matches.isEmpty()) "No encontré esa aplicación. Puedes abrir ${apps.sortedByDescending { normalize(it.label).contains(target) }.take(3).joinToString { it.label }}."
                    else "¿Cuál aplicación? ${matches.take(3).joinToString(" o ") { it.label }}. Di abre y el nombre completo."
                )
                if (app.packageName == screen.app) return blocked("Ya estás en ${app.label}.")
                if (normalize(app.label).replace(" ", "") != target.replace(" ", ""))
                    return Reply("¿Te refieres a ${app.label}? Di abre y el nombre completo.")
                execute(Action(command, app.packageName, app.label), screen)
            }
            Kind.OPEN_CHAT, Kind.CLICK -> {
                if (screen.protected || !screen.complete) return blocked("No puedo verificar esta pantalla.")
                if (command.kind == Kind.CLICK) {
                    val matches = screen.elements.filter { normalize(it.label) == target && it.path != null }.distinctBy { it.path }
                    val item = matches.singleOrNull() ?: return blocked(if (matches.isEmpty()) "No veo ese botón." else "Hay varios botones iguales.")
                    return select(command, item, screen)
                }
                val options = ContactResolver.matches(target, screen.elements).distinctBy { it.path to it.label }
                if (options.isEmpty()) return Reply("No encuentro ese contacto en la pantalla.")
                if (options.any { it.path == null } || options.size > 3 ||
                    options.distinctBy { normalize(it.label) }.size != options.size ||
                    options.distinctBy { it.path }.size != options.size)
                    return blocked("No puedo distinguir esos contactos. Di el nombre completo o cambia de pantalla.")
                if (options.size == 1) return select(command, options.first(), screen)
                state.pending = Pending(screen, now() + 30_000, command, options)
                Reply("Encontré a ${options.joinToString(" y ") { it.label }}. ¿Con cuál quieres hablar?")
            }
            else -> {
                Diagnostics.errors.incrementAndGet()
                Reply("No entendí. Puedes decir ayuda.")
            }
        }
    }

    private suspend fun select(command: Command, item: Element, screen: Screen, deadline: Long = Long.MAX_VALUE) =
        execute(Action(command, requireNotNull(item.path), item.label), screen, deadline)

    private suspend fun execute(
        action: Action, screen: Screen, deadline: Long = Long.MAX_VALUE, confirmed: Boolean = false
    ): Reply {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (now() >= deadline) return blocked("La solicitud venció.")
        if (SafetyManager.forbidden(action.label) || (screen.protected &&
                action.command.kind in listOf(Kind.CLICK, Kind.OPEN_CHAT))) return blocked("Por seguridad no puedo hacer eso.")
        if (state.history.any { (old, time) ->
                old.command.kind == action.command.kind && normalize(old.label) == normalize(action.label) && now() - time < 3000
            }) return blocked("Acabo de hacerlo.")
        if (action.command.kind == Kind.OPEN_CHAT && screen.elements.any {
                it.path == action.id && SafetyManager.sensitiveLabel(it.label)
            }) return blocked("Ese control podría realizar otra acción. Di el nombre exacto del botón.")
        if (!confirmed && SafetyManager.needsConfirmation(action)) {
            state.pending = Pending(screen, now() + 20_000, action.command, action = action)
            return Reply("¿Confirmas que quieres activar ${action.label}? Di sí o cancela.")
        }
        state.phase = Phase.EXECUTING
        if (!phone.execute(action, screen) {
                context.ensureActive()
                now() < deadline
            }) return blocked("La pantalla cambió o no pude realizar la acción.")
        if (state.history.size >= 5) state.history.removeFirst()
        state.history.addLast(action to now())
        return Reply(when (action.command.kind) {
            Kind.BACK -> "Volví atrás."
            Kind.HOME -> "Estás en el inicio."
            Kind.OPEN_APP -> "Abriendo ${action.label}."
            else -> "Pulsé ${action.label}."
        }, true)
    }
}
