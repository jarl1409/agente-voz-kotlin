package com.estudio.agentevoz

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.text.Normalizer

private val marks = Regex("\\p{Mn}+")
private val spaces = Regex("[^\\p{L}\\p{N}]+")
fun normalize(value: String) = Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD)
    .replace(marks, "").replace(spaces, " ").trim()

enum class Kind {
    OPEN_APP, OPEN_CHAT, CLICK, BACK, HOME, READ_SCREEN, CLARIFY, UNKNOWN,
    HELP, CANCEL, REPEAT, CONFIRM, WHATSAPP_CHAT, INSTAGRAM_PROFILE, PROFILE_TAB,
    DIAL_CONTACT, MAP_SEARCH, DIRECTIONS, YOUTUBE_SEARCH, CALENDAR, ALARMS,
    WIFI, BLUETOOTH, SOUND, DISPLAY
}

data class Command(val kind: Kind, val target: String = "", val message: String = "")

object IntentParser {
    val allowed = Kind.entries.takeWhile { it != Kind.HELP }.map { it.name.lowercase() }

    // Leer campo por campo: un árbol JSON perdería las claves duplicadas.
    fun parse(json: String): Command? = runCatching {
        require(json.length <= 2048)
        val fields = mutableMapOf<String, String>()
        JsonReader(StringReader(json)).use { reader ->
            reader.strictness = Strictness.STRICT
            reader.beginObject()
            while (reader.hasNext()) {
                val key = reader.nextName()
                require(key !in fields && reader.peek() == JsonToken.STRING)
                fields[key] = reader.nextString().trim()
            }
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT)
        }
        val name = fields.getValue("intent")
        require(name in allowed)
        val kind = Kind.valueOf(name.uppercase())
        val target = fields["target"].orEmpty()
        val message = fields["message"].orEmpty()
        require(fields.keys.all { it in setOf("intent", "target", "message") })
        require(target.length <= 100 && message.length <= 600)
        when (kind) {
            Kind.OPEN_CHAT, Kind.OPEN_APP, Kind.CLICK ->
                require(normalize(target).isNotEmpty() && message.isEmpty())
            Kind.CLARIFY -> require(message.isNotEmpty() && target.isEmpty())
            else -> require(target.isEmpty() && message.isEmpty())
        }
        Command(kind, target, message)
    }.getOrNull()
}

object LocalCommandProcessor {
    private const val REQUEST = "(?:(?:quiero|quisiera|necesito|me gustaria|puedes|podrias|deseo) )?"
    private const val OPEN = "(?:abre|abreme|abrir|abrirme|muestra|muestrame|mostrar|ver|ve a|ir a|lleva a|llevame a|entra a|entra en|entrar a|entrar en)"
    private const val WA = "(?:whats? ?app?|wasap|guasap|watsap)"
    private const val CHAT = "(?:(?:el|un|la|una) )?(?:chat|conversacion)"
    private val profile = Regex("$REQUEST(?:(?:$OPEN )?mi perfil (?:de|en) insta ?gram|$OPEN insta ?gram (?:y |en )?(?:$OPEN )?mi perfil|en insta ?gram $OPEN mi perfil)")
    private val whatsapp = listOf(
        Regex("$REQUEST$OPEN $CHAT (?:de |en )?$WA (?:de|con) (.+)"),
        Regex("$REQUEST(?:$OPEN $CHAT (?:de|con)|(?:hablar|chatear|conversar) con|busca a|buscar a) (.+) (?:en|por|de) $WA"),
        Regex("$REQUEST(?:hablar|chatear|conversar) (?:en|por) $WA con (.+)"),
        Regex("$REQUEST$OPEN (?:el )?$WA (?:de|con) (.+)"),
        Regex("$REQUEST$OPEN (?:a )?(.+) en $WA"),
        Regex("$REQUEST(?:en )?$WA (?:$OPEN $CHAT (?:de|con)|(?:hablar|chatear|conversar) con) (.+)"),
        Regex("$REQUEST$OPEN $WA (?:y (?:abre|busca) )?(?:$CHAT )?(?:de|con|a) (.+)")
    )
    private val chatOnly = Regex("$REQUEST$OPEN $CHAT (?:de|con) (.+)")
    private val missingName = Regex("$REQUEST(?:$OPEN $CHAT(?: (?:de|en) $WA)?|(?:hablar|chatear|conversar) (?:por|en) $WA)")
    private val dial = Regex("$REQUEST(?:llama|llamar|marca|marcar|telefonea)(?: por telefono)?(?: a)?(?: (.+))?")
    private val directions = Regex("(?:como (?:llego|llegar|voy)|llevame|quiero ir|dame la ruta|indicaciones para llegar) (?:a|al) (.+?)(?: en (?:google )?maps)?")
    private val back = Regex(
        "$REQUEST(?:(?:volver|vuelve|ir|ve|vamos|regresar|regresa|retrocede|retroceder|devuelvete|devolverte|echate|echar|dar|da|llevarme|llevame)" +
            "(?: un paso| una pantalla)? (?:hacia atras|atras|para atras|pa tras|a la pantalla anterior|a la pagina anterior|a donde estaba|a lo anterior)" +
            "|volver|regresar|retroceder|retrocede|regresate|pantalla anterior|pagina anterior|ir para atras)"
    )
    private val search = Regex("$REQUEST(?:busca|buscame|buscar|ver|pon|ponme|reproduce) (.+?) (?:en|por) (you ?tube|(?:google )?maps)")
    private val searchFirst = Regex("$REQUEST(?:busca|buscame|buscar|pon|ponme|reproduce) en (you ?tube|(?:google )?maps)(?: (.+))?")
    private val system = Regex("$REQUEST(?:$OPEN |consultar |consulta |revisar )?(?:(?:los )?ajustes de |la configuracion de )?(?:el |la |mi |mis |las |los )?(.+)")
    private val destinations = mapOf(
        "agenda de hoy" to Kind.CALENDAR, "agenda" to Kind.CALENDAR, "calendario" to Kind.CALENDAR,
        "calendario de hoy" to Kind.CALENDAR, "citas de hoy" to Kind.CALENDAR,
        "alarmas" to Kind.ALARMS, "alarma" to Kind.ALARMS, "despertador" to Kind.ALARMS,
        "wifi" to Kind.WIFI, "wi fi" to Kind.WIFI, "internet" to Kind.WIFI, "bluetooth" to Kind.BLUETOOTH,
        "sonido" to Kind.SOUND, "volumen" to Kind.SOUND, "sonidos" to Kind.SOUND,
        "brillo" to Kind.DISPLAY, "brillo de la pantalla" to Kind.DISPLAY
    )
    private val polite = Regex("^(?:(?:quiero|quisiera|necesito|me gustaria) que (?:me )?|me (?:puedes|podrias) |(?:puedes|podrias) (?:por favor )?(?:me )?|me (?=abres |llevas |muestras )|a ver )")
    private val phrases = mapOf(
        "abras" to "abre", "abres" to "abre", "abrieras" to "abre", "muestres" to "muestrame",
        "muestras" to "muestrame", "lleves a" to "llevame a", "llevas a" to "llevame a",
        "llames" to "llama", "busques" to "busca", "buscarme" to "busca",
        "vuelvas" to "vuelve", "leas" to "lee", "abrirme" to "abre", "mostrarme" to "muestrame",
        "llevarme a" to "llevame a", "quiero abrir" to "abre", "quisiera abrir" to "abre",
        "quiero entrar a" to "entra a", "quiero ir al inicio" to "ve al inicio"
    )
    private val chat = Regex("(?:(?:quiero |quisiera |necesito )?(?:hablar|chatear|conversar) con|abre (?:el )?chat (?:de|con)) (.+)")
    private val app = Regex("(?:abre|abrir|abreme|entra a|entra en) (?:(?:la )?(?:app|aplicacion) (?:de )?|la |el )?(.+)")
    private val click = Regex("(?:pulsa|toca|presiona|haz clic en) (?:el boton )?(.+)")

    fun parse(raw: String): Command? {
        val request = normalize(raw).removePrefix("por favor ").removeSuffix(" por favor").removeSuffix(" porfa")
            .replaceFirst(polite, "").removePrefix("por favor ")
        val prefix = phrases.keys.firstOrNull { request == it || request.startsWith("$it ") }
        val text = if (prefix == null) request else phrases.getValue(prefix) + request.removePrefix(prefix)
        if (back.matches(text)) return Command(Kind.BACK)
        if (profile.matches(text)) return Command(Kind.INSTAGRAM_PROFILE)
        if (missingName.matches(text)) return Command(Kind.WHATSAPP_CHAT)
        for (pattern in whatsapp) {
            pattern.matchEntire(text)?.let { return Command(Kind.WHATSAPP_CHAT, it.groupValues[1]) }
        }
        chatOnly.matchEntire(text)?.let { return Command(Kind.WHATSAPP_CHAT, it.groupValues[1]) }
        if (text in setOf("que tengo hoy", "que tengo para hoy", "que tengo en mi agenda hoy", "que citas tengo hoy"))
            return Command(Kind.CALENDAR)
        if (text in setOf("que alarmas tengo", "que alarmas tengo activadas")) return Command(Kind.ALARMS)
        destinations[system.matchEntire(text)?.groupValues?.get(1).orEmpty()]?.let { return Command(it) }
        if (text != "llamar" && text != "llama") dial.matchEntire(text)?.let {
            val name = it.groupValues[1]
            if (name.contains("whatsapp") || name.contains("whats app")) return Command(Kind.CLARIFY,
                message = "Puedo abrir el chat de WhatsApp o preparar una llamada de teléfono. ¿Cuál prefieres?")
            return Command(Kind.DIAL_CONTACT, name)
        }
        val last = search.matchEntire(text)
        val first = searchFirst.matchEntire(text)
        if (last != null || first != null) {
            val appName = last?.groupValues?.get(2) ?: first!!.groupValues[1]
            val query = last?.groupValues?.get(1) ?: first!!.groupValues[2]
            return Command(if (appName.startsWith("you")) Kind.YOUTUBE_SEARCH else Kind.MAP_SEARCH, query)
        }
        return when (text) {
            "vuelve atras", "atras", "devuelvete", "regresa", "volver atras", "vuelve", "regresar", "regresa atras" -> Command(Kind.BACK)
            "ve al inicio", "inicio", "sal de aqui", "ir al inicio", "llevame al inicio", "vuelve al inicio", "ve a la pantalla principal" -> Command(Kind.HOME)
            "leeme la pantalla", "lee la pantalla", "que aparece en pantalla",
            "que aparece en la pantalla", "que hay en pantalla", "que hay en la pantalla",
            "que dice la pantalla", "que estoy viendo", "que dice ahi", "leer la pantalla" -> Command(Kind.READ_SCREEN)
            "ayuda", "ayudame", "comandos", "que puedes hacer" -> Command(Kind.HELP)
            "repite", "repite lo que dijiste" -> Command(Kind.REPEAT)
            "no", "cancelar", "cancela", "ninguna", "ninguno", "para", "detente" -> Command(Kind.CANCEL)
            "si", "confirmar", "confirmo", "si confirmo" -> Command(Kind.CONFIRM)
            "abre", "abre la aplicacion", "toca", "pulsa", "quiero hablar con" ->
                Command(Kind.CLARIFY, message = "¿Puedes decirme el nombre completo?")
            "enviar", "envia", "envia el mensaje" -> Command(Kind.CLICK, "enviar")
            "llamar", "comprar", "eliminar", "borrar", "compartir" -> Command(Kind.CLICK, text)
            else -> {
                if (text != "llevame a mi perfil" && text != "quiero ir a mi perfil") {
                    directions.matchEntire(text)?.let { return Command(Kind.DIRECTIONS, it.groupValues[1]) }
                }
                chat.matchEntire(text)?.let { return Command(Kind.OPEN_CHAT, it.groupValues[1]) }
                click.matchEntire(text)?.let { return Command(Kind.CLICK, it.groupValues[1]) }
                app.matchEntire(text)?.let { return Command(Kind.OPEN_APP, it.groupValues[1]) }
                null
            }
        }
    }
}
