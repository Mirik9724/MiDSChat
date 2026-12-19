package net.Mirik9724.MiDSChat

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * Единый HTTP-клиент на весь плагин: один пул потоков, таймауты connect/request,
 * обязательный User-Agent (Discord требует его для всех запросов).
 */
class DiscordHttp(userAgent: String) {

    private val userAgent: String = userAgent

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    fun get(
        url: String,
        token: String? = null,
        timeout: Duration = REQUEST_TIMEOUT
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("User-Agent", userAgent)
            .GET()
        if (!token.isNullOrEmpty()) {
            builder.header("Authorization", "Bot $token")
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun delete(
        url: String,
        token: String,
        timeout: Duration = REQUEST_TIMEOUT
    ): HttpResponse<Void> {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("User-Agent", userAgent)
            .header("Authorization", "Bot $token")
            .DELETE()
            .build()
        return client.send(request, HttpResponse.BodyHandlers.discarding())
    }

    /** Discord bulk-delete - это DELETE с JSON-телом. */
    fun deleteWithBody(
        url: String,
        body: String,
        token: String,
        timeout: Duration = REQUEST_TIMEOUT
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("User-Agent", userAgent)
            .header("Authorization", "Bot $token")
            .header("Content-Type", "application/json")
            .method("DELETE", HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    fun post(
        url: String,
        body: String,
        timeout: Duration = REQUEST_TIMEOUT
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("User-Agent", userAgent)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    fun openWebSocket(uri: URI, listener: WebSocket.Listener): CompletableFuture<WebSocket> =
        client.newWebSocketBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .buildAsync(uri, listener)

    companion object {
        private val REQUEST_TIMEOUT: Duration = Duration.ofSeconds(20)
    }
}
