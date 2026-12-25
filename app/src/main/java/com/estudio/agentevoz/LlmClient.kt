package com.estudio.agentevoz

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.UUID
import java.util.concurrent.TimeUnit

data class LlmAction(
    val say: String = "",
    val action: String = "none",
    val target: String = "",
    val needsConfirmation: Boolean = false
)

data class ConnectionTestResult(val success: Boolean, val message: String)

class LlmClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val sessionId: String
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val gson = Gson()

    companion object {
        const val DEFAULT_BASE_URL = "https://opencode.ai/inference/go/openai/v1"
        const val DEFAULT_MODEL = "deepseek-v4-pro"
        private const val PREFS_NAME = "agente_voz"
        private const val SESSION_ID_KEY = "llm_session_id"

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

        fun getOrCreateSessionId(context: Context): String {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val existing = prefs.getString(SESSION_ID_KEY, null)
            if (!existing.isNullOrBlank()) return existing

            val generated = "ses_" + UUID.randomUUID().toString().replace("-", "")
            prefs.edit().putString(SESSION_ID_KEY, generated).apply()
            return generated
        }
    }

    fun ask(screenSummary: String, userIntent: String): LlmAction {
        val messages = listOf(
            mapOf("role" to "system", "content" to SYSTEM_PROMPT),
            mapOf(
                "role" to "user",
                "content" to "Pantalla actual:\n$screenSummary\n\nLa persona dice:\n$userIntent"
            )
        )
        val body = mapOf(
            "model" to model,
            "temperature" to 0.0,
            "messages" to messages
        )

        return try {
            val request = buildRequest(body)
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    LlmAction(say = spokenHttpError(response.code), action = "none")
                } else {
                    parse(response.body?.string() ?: "")
                }
            }
        } catch (_: Exception) {
            LlmAction(
                say = "No pude conectar con OpenCode. Revisa la URL y la conexión a internet.",
                action = "none"
            )
        }
    }

    /** Ejecuta una llamada real al modelo para comprobar URL, clave, sesión y modelo. */
    fun testConnection(): ConnectionTestResult {
        if (baseUrl.isBlank()) return ConnectionTestResult(false, "Escribe la URL base de OpenCode Go.")
        if (apiKey.isBlank()) return ConnectionTestResult(false, "Escribe tu API key de OpenCode.")
        if (model.isBlank()) return ConnectionTestResult(false, "Escribe el identificador del modelo.")

        val body = mapOf(
            "model" to model,
            "temperature" to 0.0,
            "messages" to listOf(
                mapOf("role" to "user", "content" to "Responde solamente: CONECTADO")
            )
        )

        return try {
            client.newCall(buildRequest(body)).execute().use { response ->
                val responseText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    ConnectionTestResult(
                        false,
                        "Error HTTP ${response.code}: ${shortDetail(responseText)}"
                    )
                } else {
                    val content = responseContent(responseText)
                    if (content.isNullOrBlank()) {
                        ConnectionTestResult(
                            false,
                            "OpenCode respondió HTTP ${response.code}, pero no devolvió contenido de chat."
                        )
                    } else {
                        ConnectionTestResult(
                            true,
                            "Conectado. OpenCode Go respondió con $model (HTTP ${response.code})."
                        )
                    }
                }
            }
        } catch (e: Exception) {
            ConnectionTestResult(
                false,
                "No se pudo conectar: ${e.message?.take(180) ?: "revisa URL e internet"}"
            )
        }
    }

    private fun buildRequest(body: Map<String, Any>): Request {
        val endpoint = baseUrl.trim().trimEnd('/') + "/chat/completions"
        return Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("x-opencode-session", sessionId)
            .post(gson.toJson(body).toRequestBody("application/json".toMediaType()))
            .build()
    }

    private fun responseContent(raw: String): String? = try {
        val root = JsonParser.parseString(raw).asJsonObject
        root.getAsJsonArray("choices")?.get(0)?.asJsonObject
            ?.get("message")?.asJsonObject?.get("content")?.asString
    } catch (_: Exception) {
        null
    }

    private fun spokenHttpError(code: Int): String = when (code) {
        401, 403 -> "OpenCode rechazó la API key. Revisa que sea tu clave de OpenCode Go."
        404 -> "OpenCode no encontró el modelo o la ruta. Revisa la URL base y el modelo."
        429 -> "OpenCode indicó límite de uso. Revisa tu plan Go e inténtalo más tarde."
        else -> "OpenCode respondió con el error HTTP $code. Revisa la configuración."
    }

    private fun shortDetail(raw: String): String {
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        return if (clean.isBlank()) "sin detalle en la respuesta" else clean.take(280)
    }

    private fun parse(raw: String): LlmAction {
        return try {
            val content = responseContent(raw) ?: raw
            val obj = JsonParser.parseString(content.trim()).asJsonObject
            val requestedAction = obj.get("action")?.asString ?: "none"
            val action = requestedAction.takeIf {
                it in setOf("none", "click", "back", "home", "open_app")
            } ?: "none"
            LlmAction(
                say = (obj.get("say")?.asString ?: "No entendí, por favor repite.").take(500),
                action = action,
                target = (obj.get("target")?.asString ?: "").take(160),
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
