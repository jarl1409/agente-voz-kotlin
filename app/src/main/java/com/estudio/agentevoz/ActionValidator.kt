package com.estudio.agentevoz

const val INSTAGRAM = "com.instagram.android"
const val WHATSAPP = "com.whatsapp"
data class Element(
    val label: String, val path: String? = null, val position: String = "",
    val profileTab: Boolean = false, val selected: Boolean = false, val rowVersion: Long = 0
)
data class Screen(
    val app: String,
    val window: Int,
    val elements: List<Element>,
    val protected: Boolean = false,
    val complete: Boolean = true,
    val revision: String = ""
) {
    fun summary(short: Boolean = false): String {
        if (protected) return "Pantalla protegida."
        val labels = elements.distinctBy { normalize(it.label) }
        val selected = if (short) {
            listOfNotNull(labels.firstOrNull { it.path == null }) + labels.filter { it.path != null }.take(2)
        } else labels
        return selected.joinToString(". ") { it.label }.take(900).ifEmpty { "No veo texto legible." }
    }
}

data class App(val label: String, val packageName: String)
data class Action(
    val command: Command, val id: String = "", val label: String = command.target,
    val contacts: List<Element> = emptyList()
)

object ContactResolver {
    // Los números completos solo se usan en esta consulta, nunca en estado ni diagnóstico.
    fun dialOptions(records: List<Pair<Element, String>>): List<Element> {
        val unique = records.distinctBy { (item, number) ->
            normalize(item.label) to number.ifBlank { "fila:${item.path}" }
        }
        val repeated = unique.groupingBy { normalize(it.first.label) }.eachCount()
        return unique.map { (item, number) ->
            if (repeated[normalize(item.label)] == 1 || !number.matches(Regex("\\+?[0-9]{5,15}"))) item
            else item.copy(label = "${item.label}, termina en ${number.takeLast(3)}")
        }
    }

    fun validQuery(value: String) = value.length in 1..70 && name.matches(normalize(value)) &&
        !Regex("\\b(no|ni|nunca|luego|despues|tambien|o|y|pero|cancela)\\b").containsMatchIn(normalize(value)) &&
        !SafetyManager.forbidden(value) && !SafetyManager.sensitiveLabel(value)
    private val name = Regex("[\\p{L}]+(?: [\\p{L}]+){0,5}")
    fun matches(query: String, options: List<Element>): List<Element> {
        val words = normalize(query).split(" ")
        return options.filter {
            val label = normalize(it.label)
            name.matches(label) && words.all { word -> word in label.split(" ") }
        }
    }

    fun choose(answer: String, options: List<Element>): Element? = when (normalize(answer)) {
        "la primera", "el primero", "primera", "uno" -> options.getOrNull(0)
        "la segunda", "el segundo", "segunda", "dos" -> options.getOrNull(1)
        "la tercera", "el tercero", "tercera", "tres" -> options.getOrNull(2)
        else -> {
            val suffix = normalize(answer).removePrefix("el que termina en ").removePrefix("termina en ").replace(" ", "")
            if (suffix.matches(Regex("[0-9]{3}"))) options.singleOrNull { it.label.endsWith(", termina en $suffix") }
            else matches(answer, options).singleOrNull()
        }
    }
}

object SafetyManager {
    private val blocked = Regex("""\b(pag(?:a|o|ue)\w*|transfer\w*|banco\w*|banca|dinero|saldo|tarjeta\w*|credito|debito|financ\w*|girar|deposit\w*|retiro|nequi|daviplata|paypal|wallet|contrasena\w*|clave\w*|password|pin|otp|codigo\w*|verificacion|seguridad|permiso\w*|huella\w*|biometr\w*|desbloqu\w*|restablec\w*|administrador|accesibilidad|autentic\w*|payment|pay|security|permissions?)\b""")
    private val sensitive = Regex("""\b(envi\w*|mand\w*|borr\w*|elimin\w*|llam\w*|videollam\w*|marcar|compart\w*|compr\w*|confirm\w*|acept\w*|public\w*|instal\w*|permit\w*|autoriza\w*|suscri\w*|desinstal\w*|send|delete|call|share|buy|allow|ok|si|continuar)\b""")
    private val financial = Regex("""\b(abonar|abono|recarg\w*|enviar dinero|transaccion\w*|consign\w*|factura\w*|bank\w*|bizum|efectivo|inversion\w*|prestamo\w*|retiros|cuenta bancaria|token|patron|doble factor|datos de fabrica|factory reset|clave de acceso)\b""")
    fun forbidden(text: String): Boolean {
        val normalized = normalize(text)
        return blocked.containsMatchIn(normalized) || financial.containsMatchIn(normalized)
    }
    fun sensitiveLabel(label: String) = sensitive.containsMatchIn(normalize(label))
    fun confirmation(action: Action): String? = when (action.command.kind) {
        Kind.DIAL_CONTACT -> "¿Preparo una llamada de teléfono a ${action.label}? Tendrás que pulsar llamar."
        Kind.DIRECTIONS -> "¿Quieres consultar en Google Maps la ruta a ${action.label}?"
        Kind.MAP_SEARCH -> "¿Busco ${action.label} en Google Maps?"
        Kind.YOUTUBE_SEARCH -> "¿Busco ${action.label} en YouTube?"
        Kind.CLICK -> "¿Confirmas que quieres activar ${action.label}?"
        else -> if (sensitiveLabel(action.label)) "¿Confirmas que quieres activar ${action.label}?" else null
    }
}

object ActionValidator {
    private val profileDescription = Regex(
        "(?:perfil|mi perfil|tu perfil|profile|your profile|foto del perfil|foto de perfil)" +
            "(?: (?:pestana|tab))?(?: \\d+ (?:de|of) \\d+)?(?: seleccionado| seleccionada| selected)?"
    )
    private val explicitTab = Regex("(?:perfil|mi perfil|tu perfil|profile|your profile) (?:pestana|tab) [1-6] (?:de|of) [3-6](?: seleccionado| seleccionada| selected)?")
    fun isProfileControl(resource: String, tabs: Boolean, description: String, text: String = ""): Boolean {
        if (resource in setOf("profile_tab", "profile_tab_button", "tab_profile")) return true
        if (explicitTab.matches(normalize(description))) return true
        return tabs && (resource in setOf("tab_avatar", "profile_tab_avatar") ||
            profileDescription.matches(normalize(description.ifBlank { text })))
    }
    fun profileTab(screen: Screen): Element? {
        if (screen.app != INSTAGRAM || screen.protected || !screen.complete) return null
        return screen.elements.filter { it.profileTab && it.path != null }.distinctBy { it.path }.singleOrNull()
    }
    // El modelo puede clasificar una orden indirecta, pero nunca aportar su destino.
    fun grounded(command: Command, raw: String): Boolean {
        val text = normalize(raw)
        val target = normalize(command.target)
        if (Regex("\\b(no|nunca|tampoco|sin|ni)\\b").containsMatchIn(text)) return false
        return when (command.kind) {
            Kind.OPEN_APP -> Regex("(?:(?:puedes|podrias|quiero|quisiera) )?(?:abrir|abrirme|iniciar|mostrarme|entrar a) (?:la )?${Regex.escape(target)}").matches(text)
            Kind.CLICK -> Regex("(?:puedes |podrias |quiero )?(?:pulsar|tocar|seleccionar|presionar) (?:el boton )?${Regex.escape(target)}").matches(text)
            Kind.OPEN_CHAT -> Regex("(?:me gustaria|podria|puedo|deseo) (?:hablar|chatear|conversar) con ${Regex.escape(target)}").matches(text)
            Kind.BACK -> text in setOf("quiero volver atras", "puedes regresar")
            Kind.HOME -> text in setOf("quiero ir al inicio", "llevame al inicio")
            else -> true
        }
    }

    fun apps(query: String, apps: List<App>): List<App> {
        fun key(name: String) = normalize(name).replace(" ", "")
        val exact = apps.filter { key(it.label) == key(query) }
        return exact.ifEmpty { apps.filter { key(it.label).startsWith(key(query)) } }
    }

    fun unchanged(before: Screen, after: Screen?) = before == after
}
