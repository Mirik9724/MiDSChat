package net.Mirik9724.MiDSChat

import com.google.gson.JsonParser
import org.bukkit.plugin.Plugin
import java.net.http.HttpResponse
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Исходящие webhook-сообщения.
 *
 * Раньше на каждое сообщение создавалась отдельная async-задача Bukkit-пула:
 * при активном чате пул забивался, а Discord отвечал 429 и сообщения терялись.
 *
 * Теперь: один поток-воркер + очередь + интервал между отправками + повтор по retry_after.
 */
class WebhookSender(
    private val plugin: Plugin,
    private val config: PluginConfig,
    private val http: DiscordHttp
) {

    private val queue = LinkedBlockingQueue<String>(config.webhookQueueSize)
    private val worker = Thread({ workerLoop() }, "MiDSChat-Webhook").apply { isDaemon = true }

    @Volatile
    private var running = true

    init {
        worker.start()
    }

    /** Кладёт сообщение в очередь. Основной поток при этом ничего не ждёт. */
    fun enqueue(payload: String) {
        if (!running) return
        if (!queue.offer(payload)) {
            queue.poll()
            queue.offer(payload)
            plugin.logger.warning("Очередь вебхуков переполнена — самое старое сообщение отброшено")
        }
    }

    /** Финальное сообщение: очередь очищается, чтобы «сервер остановлен» ушло сразу. */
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
        var attempt = 0
        while (attempt < 4) {
            try {
                val response = http.post(config.webhookUrl, payload)
                val code = response.statusCode()
                if (code == 200 || code == 204) return

                if (code == 429) {
                    val wait = retryAfterMs(response)
                    plugin.logger.warning("Webhook: лимит запросов, повтор через ${wait} мс")
                    Thread.sleep(wait)
                    attempt++
                    continue
                }

                plugin.logger.warning("Webhook вернул HTTP $code")
                return
            } catch (e: Exception) {
                plugin.logger.warning("Ошибка отправки вебхука: ${e.message}")
                return
            }
        }
        plugin.logger.warning("Webhook: сообщение не доставлено после нескольких попыток")
    }

    private fun retryAfterMs(response: HttpResponse<String>): Long {
        val header = response.headers().firstValue("Retry-After").orElse(null)
        val fromHeader = header?.toDoubleOrNull()?.times(1000)?.toLong()
        if (fromHeader != null) return fromHeader.coerceIn(500L, 30_000L)

        val fromBody = runCatching {
            JsonParser.parseString(response.body()).asJsonObject.get("retry_after").asDouble * 1000
        }.getOrNull()?.toLong()

        return (fromBody ?: 2000L).coerceIn(500L, 30_000L)
    }

    /** ${flush=true} — дождаться отправки накопленного (в т.ч. финального сообщения). */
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
