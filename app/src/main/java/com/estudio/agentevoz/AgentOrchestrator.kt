package com.estudio.agentevoz

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay

interface Phone {
    fun screen(): Screen?
    fun apps(): List<App>
    fun whatsappContacts(name: String): List<Element>? = null
    fun phoneContacts(name: String): List<Element>? = null
    fun execute(action: Action, expected: Screen, stillValid: () -> Boolean): Boolean
}

interface LlmProvider {
    suspend fun interpret(text: String, screen: String, explain: Boolean): Command?
}

enum class Phase { IDLE, LISTENING, PROCESSING, WAITING_CLARIFICATION, WAITING_CONFIRMATION, EXECUTING, SPEAKING, ERROR }
data class Pending(
    val screen: Screen, val expires: Long, val command: Command,
    val options: List<Element> = emptyList(), val action: Action? = null, val refineName: Boolean = false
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
    private var currentKind: Kind? = null
    private fun incident(issue: Issue, reason: String): Reply {
        Diagnostics.incidents.record(issue, currentKind)
        return Reply(reason)
    }

    suspend fun respond(raw: String): Reply {
        state.phase = Phase.PROCESSING
        val local = LocalCommandProcessor.parse(raw)
        val pending = state.pending
        currentKind = pending?.command?.kind ?: local?.kind
        state.pending = null
        if (local != null || pending != null) Diagnostics.local.incrementAndGet()
        when (local?.kind) {
            Kind.CANCEL -> return Reply("De acuerdo, cancelado.")
            Kind.HELP -> return Reply("Prueba con abre el chat de María en WhatsApp, llama a Ana, ve a mi perfil de Instagram, qué tengo hoy, cómo llego al hospital o busca recetas en YouTube. Para parar di cancela.")
            Kind.REPEAT -> {
                state.pending = pending?.takeIf { now() < it.expires }
                return Reply(if (pending != state.pending) "La solicitud venció." else state.spoken.ifBlank { "Aún no he dicho nada." })
            }
            Kind.CLARIFY -> return Reply(local.message)
            else -> Unit
        }
        if (pending != null && now() >= pending.expires) return incident(Issue.EXPIRADA, "Se acabó el tiempo. Pídemelo de nuevo.")
        if (pending == null && local?.kind == Kind.CONFIRM) return incident(Issue.SIN_CONFIRMACION_PENDIENTE, "No hay nada que confirmar.")
        val screen = phone.screen() ?: return incident(Issue.SIN_PANTALLA, "No tengo acceso a la pantalla.")
        state.activeApp = screen.app
        if (pending != null) {
            if (!ActionValidator.unchanged(pending.screen, screen)) return incident(Issue.PANTALLA_CAMBIO, "La pantalla cambió. Pídemelo de nuevo.")
            pending.action?.let {
                if (local?.kind != Kind.CONFIRM) return incident(Issue.CONFIRMACION_RECHAZADA, "No confirmé la acción. Queda cancelada.")
                return execute(it, screen, pending.expires, confirmed = true)
            }
            if (pending.refineName) {
                val extra = normalize(raw).removePrefix("con ")
                if (local != null || !ContactResolver.validQuery(extra))
                    return incident(Issue.CONTACTO_INVALIDO, "Cancelé la búsqueda. Di el nombre completo.")
                val original = normalize(pending.command.target).split(" ")
                val refined = (original + extra.split(" ")).distinct().joinToString(" ")
                if (refined == original.joinToString(" ") || !ContactResolver.validQuery(refined))
                    return incident(Issue.CONTACTOS_AMBIGUOS, "Necesito otro apellido para distinguirlos.")
                return contact(pending.command.copy(target = refined), screen, pending.expires)
            }
            if (pending.command.target.isEmpty() && pending.options.isEmpty()) {
                val answer = normalize(raw).removePrefix("con ").removePrefix("a ")
                if (local != null || answer.isBlank() || SafetyManager.forbidden(answer))
                    return incident(Issue.RESPUESTA_INVALIDA, "No entendí. Cancelé la búsqueda.")
                val filled = pending.command.copy(target = answer)
                return if (filled.kind in listOf(Kind.WHATSAPP_CHAT, Kind.DIAL_CONTACT))
                    contact(filled, screen, pending.expires) else search(filled, screen, pending.expires)
            }
            val choice = ContactResolver.choose(raw, pending.options)
            if (choice == null) {
                state.pending = pending
                return Reply("¿Cuál de estas opciones? ${pending.options.joinToString(" o ") { it.label }}. También puedes cancelar.")
            }
            return select(pending.command, choice, screen, pending.expires, pending.options)
        }

        if (local?.kind !in listOf(Kind.BACK, Kind.HOME, Kind.READ_SCREEN) &&
            (SafetyManager.forbidden(raw) || Regex("\\d{4,}").containsMatchIn(raw))) {
            return incident(Issue.SEGURIDAD, "Por seguridad no puedo hacer eso.")
        }
        val request = normalize(raw).removeSuffix(" por favor")
        val contextual = when {
            screen.app == INSTAGRAM && request in setOf("mi perfil", "ve a mi perfil", "llevame a mi perfil",
                "quiero ir a mi perfil", "quiero ver mi perfil", "abre mi perfil") -> Command(Kind.INSTAGRAM_PROFILE)
            screen.app == WHATSAPP && local?.kind == Kind.OPEN_CHAT -> local.copy(kind = Kind.WHATSAPP_CHAT)
            else -> null
        }
        if (contextual != null && local == null) Diagnostics.local.incrementAndGet()
        val command = contextual ?: local ?: run {
            if (screen.protected || raw.length !in 1..320)
                return incident(if (screen.protected) Issue.PANTALLA_PROTEGIDA else Issue.ORDEN_INVALIDA,
                    "No puedo interpretar esta solicitud de forma segura.")
            val explain = Regex("\\b(explica\\w*|significa|describe\\w*|resume\\w*)\\b").containsMatchIn(normalize(raw))
            val data = if (explain) screen.summary() else ""
            val result = provider.interpret(raw, data, explain)
            currentCoroutineContext().ensureActive()
            if (result == null) return Reply("No pude interpretar la solicitud. Prueba con abre WhatsApp, ve a mi perfil de Instagram o ayuda.")
            currentKind = result.kind
            if (!ActionValidator.grounded(result, raw) || (explain && result.kind != Kind.CLARIFY))
                return incident(Issue.MODELO_NO_COINCIDE, if (result.kind == Kind.BACK && !explain)
                    "Si quieres regresar, di vuelve atrás. Si no, repite tu petición." else "Dime exactamente qué quieres hacer.")
            if (result.kind == Kind.CLARIFY) return Reply(if (explain) "La explicación es: ${result.message}" else "Dime qué aplicación y qué quieres hacer. Por ejemplo, abre el chat de Ana en WhatsApp.")
            result
        }
        state.last = command
        currentKind = command.kind
        val target = normalize(command.target)
        return when (command.kind) {
            Kind.READ_SCREEN -> Reply(screen.summary())
            Kind.WHATSAPP_CHAT, Kind.DIAL_CONTACT -> contact(command, screen)
            Kind.INSTAGRAM_PROFILE -> instagram(screen)
            Kind.DIRECTIONS, Kind.YOUTUBE_SEARCH, Kind.MAP_SEARCH -> search(command, screen)
            Kind.CALENDAR, Kind.ALARMS, Kind.WIFI, Kind.BLUETOOTH, Kind.SOUND, Kind.DISPLAY ->
                execute(Action(command), screen)
            Kind.BACK, Kind.HOME -> execute(Action(command), screen)
            Kind.OPEN_APP -> {
                val apps = phone.apps()
                val matches = ActionValidator.apps(target, apps)
                val app = matches.singleOrNull() ?: return Reply(
                    if (matches.isEmpty()) "No encontré esa aplicación. Puedes abrir ${apps.sortedByDescending { normalize(it.label).contains(target) }.take(3).joinToString { it.label }}."
                    else "¿Cuál aplicación? ${matches.take(3).joinToString(" o ") { it.label }}. Di abre y el nombre completo."
                )
                if (app.packageName == screen.app) return incident(Issue.APP_YA_ABIERTA, "Ya estás en ${app.label}.")
                if (normalize(app.label).replace(" ", "") != target.replace(" ", ""))
                    return Reply("¿Te refieres a ${app.label}? Di abre y el nombre completo.")
                execute(Action(command, app.packageName, app.label), screen)
            }
            Kind.OPEN_CHAT, Kind.CLICK -> {
                if (screen.protected || !screen.complete)
                    return incident(if (screen.protected) Issue.PANTALLA_PROTEGIDA else Issue.PANTALLA_INCOMPLETA,
                        "No puedo verificar esta pantalla.")
                if (command.kind == Kind.CLICK) {
                    val matches = screen.elements.filter { normalize(it.label) == target && it.path != null }.distinctBy { it.path }
                    if (matches.isEmpty()) return incident(Issue.BOTON_AUSENTE, "No veo ese botón.")
                    val item = matches.singleOrNull() ?: return incident(Issue.BOTON_AMBIGUO, "Hay varios botones iguales.")
                    return select(command, item, screen)
                }
                val options = ContactResolver.matches(target, screen.elements).distinctBy { it.path to it.label }
                if (options.isEmpty()) return Reply("No encuentro ese contacto en la pantalla. Puedes decir abre el chat de esa persona en WhatsApp.")
                resolve(command, options, screen)
            }
            else -> {
                Diagnostics.incidents.record(Issue.INTENCION_DESCONOCIDA, command.kind)
                Reply("No entendí. Prueba con abre el chat de María en WhatsApp o llévame a mi perfil de Instagram.")
            }
        }
    }

    private suspend fun search(command: Command, screen: Screen, deadline: Long = Long.MAX_VALUE): Reply {
        if (command.target.isEmpty()) {
            state.pending = Pending(screen, now() + 30_000, command)
            return Reply(if (command.kind == Kind.YOUTUBE_SEARCH) "¿Qué busco en YouTube?" else "¿Qué lugar buscas?")
        }
        if (command.target.length > 100 || Regex("\\d{4,}").containsMatchIn(command.target))
            return incident(Issue.ORDEN_INVALIDA, "Dime un nombre breve, sin datos privados.")
        return execute(Action(command), screen, deadline)
    }

    private suspend fun contact(command: Command, screen: Screen, deadline: Long = Long.MAX_VALUE): Reply {
        val whatsapp = command.kind == Kind.WHATSAPP_CHAT
        if (whatsapp && phone.apps().none { it.packageName == WHATSAPP }) return Reply("No encontré WhatsApp instalado.")
        if (command.target.isEmpty()) {
            state.pending = Pending(screen, now() + 30_000, command)
            return Reply(if (whatsapp) "¿Con quién quieres hablar por WhatsApp?" else "¿A quién quieres llamar?")
        }
        if (!ContactResolver.validQuery(command.target)) return incident(Issue.CONTACTO_INVALIDO, "Dime solo el nombre del contacto.")
        val contacts = (if (whatsapp) phone.whatsappContacts(command.target) else phone.phoneContacts(command.target))
            ?: return incident(Issue.SIN_CONTACTOS, "Para buscar por nombre, activa Permitir contactos en el asistente.")
        if (contacts.isEmpty()) return incident(Issue.CONTACTO_AUSENTE, "No encontré a ${command.target} en ${if (whatsapp) "WhatsApp" else "tus contactos"}. Prueba con el nombre guardado.")
        return resolve(command, contacts, screen, deadline)
    }

    private suspend fun resolve(command: Command, options: List<Element>, screen: Screen, deadline: Long = Long.MAX_VALUE): Reply {
        if (options.size > 3 && command.kind in listOf(Kind.DIAL_CONTACT, Kind.WHATSAPP_CHAT)) {
            state.pending = Pending(screen, minOf(deadline, now() + 30_000), command, refineName = true)
            return Reply("Encontré varios contactos. ¿Me dices el apellido o el nombre completo?")
        }
        if (options.any { it.path == null } || options.size > 3 ||
            options.distinctBy { normalize(it.label) }.size != options.size ||
            options.distinctBy { it.path }.size != options.size)
            return incident(Issue.CONTACTOS_AMBIGUOS, "No puedo distinguir esos contactos. Di el nombre completo o cambia de pantalla.")
        if (options.size == 1) return select(command, options.first(), screen, deadline)
        state.pending = Pending(screen, now() + 30_000, command, options)
        return Reply("Encontré a ${options.joinToString(" y ") { it.label }}. ¿Con cuál quieres hablar?")
    }

    private suspend fun instagram(start: Screen): Reply {
        var entered = start.app == INSTAGRAM
        if (!entered) {
            if (phone.apps().none { it.packageName == INSTAGRAM }) return Reply("No encontré Instagram instalado.")
            val launch = execute(Action(Command(Kind.OPEN_APP, "Instagram"), INSTAGRAM), start)
            if (!launch.readAfter) return launch
        }
        val deadline = now() + 5000
        var failure = Issue.PERFIL_AUSENTE
        repeat(16) { index ->
            if (index > 0 || !entered) delay(300)
            if (now() >= deadline) return@repeat
            val screen = if (index == 0 && entered) start else phone.screen() ?: return@repeat
            if (screen.app != INSTAGRAM) {
                if (entered || screen.app != start.app) return incident(Issue.APP_CAMBIO, "Cambió la aplicación. Detuve la búsqueda.")
                return@repeat
            }
            entered = true
            state.activeApp = INSTAGRAM
            if (screen.protected) return incident(Issue.PANTALLA_PROTEGIDA, "Instagram muestra una pantalla protegida.")
            val tab = ActionValidator.profileTab(screen)
            if (tab == null) {
                failure = when {
                    !screen.complete -> Issue.PANTALLA_INCOMPLETA
                    screen.elements.any { it.profileTab && it.path != null } -> Issue.PERFIL_AMBIGUO
                    else -> Issue.PERFIL_AUSENTE
                }
                return@repeat
            }
            if (tab.selected) return Reply("Ya estás en tu perfil de Instagram.")
            return select(Command(Kind.PROFILE_TAB), tab, screen, deadline)
        }
        return incident(failure, "No pude identificar la pestaña de perfil. Ve al inicio de Instagram y vuelve a pedírmelo.")
    }

    private suspend fun select(
        command: Command, item: Element, screen: Screen, deadline: Long = Long.MAX_VALUE,
        options: List<Element> = listOf(item)
    ): Reply {
        val contacts = if (command.kind in listOf(Kind.WHATSAPP_CHAT, Kind.DIAL_CONTACT)) options else emptyList()
        return execute(Action(command, requireNotNull(item.path), item.label, contacts), screen, deadline)
    }

    private suspend fun execute(
        action: Action, screen: Screen, deadline: Long = Long.MAX_VALUE, confirmed: Boolean = false
    ): Reply {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (now() >= deadline) return incident(Issue.EXPIRADA, "La solicitud venció.")
        if (SafetyManager.forbidden(action.label) || (screen.protected &&
                action.command.kind in listOf(Kind.CLICK, Kind.OPEN_CHAT))) return incident(Issue.SEGURIDAD, "Por seguridad no puedo hacer eso.")
        val historyLabel = if (action.command.kind == Kind.DIAL_CONTACT)
            action.label.substringBefore(", termina en ") else action.label
        if (state.history.any { (old, time) ->
                old.command.kind == action.command.kind && normalize(old.label) == normalize(historyLabel) && now() - time < 3000
            }) return incident(Issue.REPETICION, "Acabo de hacerlo.")
        if (action.command.kind == Kind.OPEN_CHAT && screen.elements.any {
                it.path == action.id && SafetyManager.sensitiveLabel(it.label)
            }) return incident(Issue.CONTROL_SENSIBLE, "Ese control podría realizar otra acción. Di el nombre exacto del botón.")
        val question = SafetyManager.confirmation(action)
        if (!confirmed && question != null) {
            state.pending = Pending(screen, now() + 20_000, action.command, action = action)
            return Reply("$question Di sí o cancela.")
        }
        state.phase = Phase.EXECUTING
        if (!phone.execute(action, screen) {
                context.ensureActive()
                now() < deadline
            }) return incident(Issue.EJECUCION_RECHAZADA, "La pantalla cambió o no pude realizar la acción.")
        if (state.history.size >= 5) state.history.removeFirst()
        state.history.addLast(action.copy(contacts = emptyList(), label = historyLabel) to now())
        return Reply(when (action.command.kind) {
            Kind.WHATSAPP_CHAT -> "Abriendo el chat de ${action.label} en WhatsApp."
            Kind.PROFILE_TAB -> "Abriendo tu perfil de Instagram."
            Kind.DIAL_CONTACT -> "Preparé el número de ${action.label}. Pulsa llamar para continuar."
            Kind.DIRECTIONS, Kind.MAP_SEARCH -> "Abriendo Google Maps."
            Kind.YOUTUBE_SEARCH -> "Buscando en YouTube."
            Kind.CALENDAR -> "Abriendo tu calendario de hoy."
            Kind.ALARMS -> "Abriendo tus alarmas."
            Kind.WIFI -> "Abriendo los ajustes de wifi."
            Kind.BLUETOOTH -> "Abriendo los ajustes de Bluetooth."
            Kind.SOUND -> "Abriendo los ajustes de sonido."
            Kind.DISPLAY -> "Abriendo los ajustes de pantalla."
            Kind.BACK -> "Volví atrás."
            Kind.HOME -> "Estás en el inicio."
            Kind.OPEN_APP -> "Abriendo ${action.label}."
            else -> "Pulsé ${action.label}."
        }, action.command.kind in listOf(Kind.OPEN_APP, Kind.BACK, Kind.HOME, Kind.OPEN_CHAT, Kind.CLICK))
    }
}
