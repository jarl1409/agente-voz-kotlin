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
    HELP, CANCEL, REPEAT, CONFIRM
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
    private val chat = Regex("(?:(?:quiero |quisiera |necesito )?(?:hablar|chatear|conversar) con|abre (?:el )?chat (?:de|con)) (.+)")
    private val app = Regex("(?:abre|abrir|abreme|entra a|entra en) (?:(?:la )?(?:app|aplicacion) (?:de )?|la |el )?(.+)")
    private val click = Regex("(?:pulsa|toca|presiona|haz clic en) (?:el boton )?(.+)")

    fun parse(raw: String): Command? {
        val text = normalize(raw).removePrefix("por favor ").removeSuffix(" por favor")
        return when (text) {
            "vuelve atras", "atras", "devuelvete", "regresa", "volver atras" -> Command(Kind.BACK)
            "ve al inicio", "inicio", "sal de aqui", "ir al inicio" -> Command(Kind.HOME)
            "leeme la pantalla", "lee la pantalla", "que aparece en pantalla",
            "que aparece en la pantalla", "que hay en pantalla" -> Command(Kind.READ_SCREEN)
            "ayuda", "ayudame", "comandos", "que puedes hacer" -> Command(Kind.HELP)
            "repite", "repite lo que dijiste" -> Command(Kind.REPEAT)
            "no", "cancelar", "cancela", "ninguna", "ninguno", "para", "detente" -> Command(Kind.CANCEL)
            "si", "confirmar", "confirmo", "si confirmo" -> Command(Kind.CONFIRM)
            "abre", "abre la aplicacion", "toca", "pulsa", "quiero hablar con" ->
                Command(Kind.CLARIFY, message = "¿Puedes decirme el nombre completo?")
            "enviar", "envia", "envia el mensaje" -> Command(Kind.CLICK, "enviar")
            "llamar", "comprar", "eliminar", "borrar", "compartir" -> Command(Kind.CLICK, text)
            else -> {
                chat.matchEntire(text)?.let { return Command(Kind.OPEN_CHAT, it.groupValues[1]) }
                click.matchEntire(text)?.let { return Command(Kind.CLICK, it.groupValues[1]) }
                app.matchEntire(text)?.let { return Command(Kind.OPEN_APP, it.groupValues[1]) }
                null
            }
        }
    }
}
