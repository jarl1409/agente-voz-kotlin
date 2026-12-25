package com.estudio.agentevoz

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

class ProviderTest {
    private fun server(responses: List<Pair<Int, String>>, run: suspend (LlmClient) -> Unit): List<String> {
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { socket ->
            socket.soTimeout = 5000
            val task = FutureTask {
                responses.map { (status, body) ->
                    socket.accept().use { client ->
                        client.soTimeout = 5000
                        val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                        val length = headers.find { it.startsWith("Content-Length:", true) }
                            ?.substringAfter(':')?.trim()?.toInt() ?: 0
                        val data = ByteArray(length) { input.read().toByte() }
                        val output = client.getOutputStream()
                        output.write("HTTP/1.1 $status Test\r\nConnection: close\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                        headers.joinToString("\n") + "\n\n" + data.decodeToString()
                    }
                }
            }
            Thread(task).start()
            val config = Config(Profile.LOCAL, "http://127.0.0.1:${socket.localPort}/v1", "qwen", "", true, timeout = 4)
            runBlocking { run(LlmClient(config)) }
            return task.get(6, TimeUnit.SECONDS)
        }
    }

    @Test fun schemaFallbackAndNoKey() {
        val response = """{"choices":[{"message":{"content":"{\"intent\":\"back\"}"}}]}"""
        val requests = server(listOf(400 to "{}", 200 to response, 200 to response)) {
            repeat(2) { _ -> assertEquals(Command(Kind.BACK), it.interpret("Vuelve atrás", "privado", false)) }
        }
        requests.forEachIndexed { index, request ->
            assertTrue(request.startsWith("POST /v1/chat/completions "))
            assertFalse(request.contains("Authorization:"))
            assertFalse(request.contains("privado"))
            val body = JsonParser.parseString(request.substringAfter("\n\n")).asJsonObject
            assertEquals(index == 0, body.has("response_format"))
            assertEquals(64, body["max_tokens"].asInt)
            assertFalse(body["stream"].asBoolean)
        }
    }

    @Test fun listModels() {
        val requests = server(listOf(200 to """{"data":[{"id":"qwen"}]}""")) {
            assertEquals(listOf("qwen"), it.models())
        }
        assertTrue(requests.single().startsWith("GET /v1/models "))
    }

    @Test fun invalidContractAndModelUnavailable() {
        server(listOf(200 to """{"choices":[{"message":{"content":"ok"}}]}""", 503 to "{}")) {
            assertNull(it.interpret("orden", "", false))
            assertNull(it.interpret("orden", "", false))
        }
    }
}
