package com.estudio.agentevoz

import com.google.gson.Gson
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class LlmAction(
    val say: String = "",
    val action: String = "none",
    val target: String = "",
    val needsConfirmation: Boolean = false
)

class LlmClient(private val baseUrl: String, private val apiKey: String) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    companion object {
        val SYSTEM_PROMPT = """
            Eres un asistente de voz para una persona mayor que no sabe leer.
            Responde SIEMPRE en español y ÚNICAMENTE con JSON válido, sin texto extra,
            sin markdown y sin comentarios. Formato exacto:
            {"say":"frase corta y clara que se leerá en voz alta","action":"none|click|back|home|open_app","target":"texto exacto del elemento si action es click u open_app","needs_confirmation":false}
            Reglas:
            - action "none": solo hablar, no hacer nada en pantalla.
            - action "click": pulsar el elemento cuyo texto es "target".
            - action "back": volver atrás.
            - action "home": ir a la pantalla principal.
            - action "open_app": abrir la aplicación indicada en "target" (nombre visible).
            - needs_confirmation debe ser true si la acción es delicada (pagar, transferir,
              borrar, enviar, comprar, contraseña, banco).
        """.trimIndent()
    }

    fun ask(screenSummary: String, userIntent: String): LlmAction {
        val endpoint = baseUrl.trimEnd('/') + "/chat/completions"
        val messages = listOf(
            mapOf("role" to "system", "content" to SYSTEM_PROMPT),
            mapOf(
                "role" to "user",
                "content" to "Pantalla actual:\n$screenSummary\n\nLa persona dice:\n$userIntent"
            )
        )
        val body = mapOf(
            "model" to "gpt-3.5-turbo",
            "temperature" to 0.0,
            "messages" to messages,
            "response_format" to mapOf("type" to "json_object")
        )
        val request = Request.Builder()
            .url(endpoint)
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
            .post(gson.toJson(body).toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    LlmAction(say = "No pude comunicarme con el asistente.", action = "none")
                } else {
                    parse(response.body?.string() ?: "")
                }
            }
        } catch (e: Exception) {
            LlmAction(say = "Hubo un problema de conexión, por favor repite.", action = "none")
        }
    }

    private fun parse(raw: String): LlmAction {
        return try {
            val root = JsonParser.parseString(raw).asJsonObject
            val content = root.getAsJsonArray("choices")
                ?.get(0)?.asJsonObject
                ?.get("message")?.asJsonObject
                ?.get("content")?.asString
                ?: raw
            val obj = JsonParser.parseString(content.trim()).asJsonObject
            LlmAction(
                say = obj.get("say")?.asString ?: "",
                action = obj.get("action")?.asString ?: "none",
                target = obj.get("target")?.asString ?: "",
                needsConfirmation = obj.get("needs_confirmation")?.asBoolean ?: false
            )
        } catch (e: Exception) {
            // Fallback seguro si el modelo devuelve texto sucio o JSON inválido.
            LlmAction(say = extractSay(raw), action = "none")
        }
    }

    private fun extractSay(raw: String): String {
        val match = Regex("\"say\"\\s*:\\s*\"([^\"]*)\"").find(raw)
        return match?.groupValues?.get(1) ?: "No entendí, por favor repite."
    }
}
