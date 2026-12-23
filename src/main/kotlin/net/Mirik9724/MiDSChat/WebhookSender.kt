package net.Mirik9724.MiDSChat

import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.bukkit.plugin.Plugin
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WebhookSender(
    private val plugin: Plugin,
    private val config: PluginConfig
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val queue = LinkedBlockingQueue<String>(config.webhookQueueSize)
    private val worker = Thread({ workerLoop() }, "MiDSChat-Webhook").apply { isDaemon = true }

    @Volatile
    private var running = true

    init {
        worker.start()
    }

    fun enqueue(payload: String) {
        if (!running) return
        if (!queue.offer(payload)) {
            queue.poll()
            queue.offer(payload)
            plugin.logger.warning("Очередь вебхуков переполнена — самое старое сообщение отброшено")
        }
    }

    fun enqueueFinal(payload: String) {
        if (!running) return
        queue.clear()
        queue.offer(payload)
    }

    private fun workerLoop() {
        while (running || queue.isNotEmpty()) {
            val payload = try {
                queue.poll(200, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } ?: continue

            deliver(payload)

            if (config.webhookIntervalMs > 0) {
                try {
                    Thread.sleep(config.webhookIntervalMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }

    private fun deliver(payload: String) {
        val url = config.webhookUrl
        if (url.isEmpty()) return

        val mediaType = "application/json; charset=utf-8".toMediaType()
        var attempt = 0

        while (attempt < 4) {
            val body = payload.toRequestBody(mediaType)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "MiDSChat (discord-bridge)")
                .post(body)
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val code = response.code
                    if (code == 200 || code == 204) return

                    if (code == 429) {
                        val retryAfter = response.header("Retry-After")?.toDoubleOrNull()?.times(1000)?.toLong()
                        val wait = (retryAfter ?: parseRetryFromBody(response.body?.string()) ?: 2000L).coerceIn(500L, 30_000L)
                        plugin.logger.warning("Webhook: лимит запросов (429), повтор через ${wait} мс")
                        Thread.sleep(wait)
                        attempt++
                        continue
                    }

                    plugin.logger.warning("Webhook вернул HTTP $code")
                    return
                }
            } catch (e: Exception) {
                plugin.logger.warning("Ошибка отправки вебхука: ${e.message}")
                return
            }
        }
        plugin.logger.warning("Webhook: сообщение не доставлено после нескольких попыток")
    }

    private fun parseRetryFromBody(bodyStr: String?): Long? {
        if (bodyStr.isNullOrEmpty()) return null
        return runCatching {
            JsonParser.parseString(bodyStr).asJsonObject.get("retry_after").asDouble * 1000
        }.getOrNull()?.toLong()
    }

    fun shutdown(flush: Boolean) {
        if (flush) {
            val deadline = System.currentTimeMillis() + 3000L
            while (queue.isNotEmpty() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(50)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            try {
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        running = false
        try {
            worker.join(1000)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
