package net.Mirik9724.MiDSChat

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bukkit.plugin.Plugin
import java.io.IOException
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.time.Instant

/**
 * Discord REST API: названия ролей и очистка старой истории.
 * Всё выполняется в async-потоке (вызовы идут из планировщика Bukkit).
 */
class DiscordRest(
    private val plugin: Plugin,
    private val config: PluginConfig,
    private val http: DiscordHttp
) {

    /** Ссылка на кэш ролей меняется целиком — гонок с читателями нет. */
    @Volatile
    private var roleNames: Map<String, String> = emptyMap()

    @Volatile
    var guildId: String? = null
        private set

    private val channelApi: String
        get() = "https://discord.com/api/v10/channels/${config.channelId}"

    fun setGuildId(id: String) {
        if (id.isNotEmpty()) guildId = id
    }

    fun roleName(roleId: String?): String? {
        if (roleId.isNullOrEmpty()) return null
        return roleNames[roleId]
    }

    fun fetchRoleNames() {
        val token = config.botToken
        if (token.isEmpty() || config.channelId.isEmpty()) return

        try {
            val guild = guildId ?: resolveGuildId(token) ?: return

            val response = http.get("https://discord.com/api/v10/guilds/$guild/roles", token)
            if (response.statusCode() != 200) {
                plugin.logger.warning("Не удалось получить роли: HTTP ${response.statusCode()}")
                return
            }

            val array = JsonParser.parseString(response.body()).asJsonArray
            val fresh = HashMap<String, String>(array.size())
            array.forEach { element ->
                val role = element.asJsonObject
                if (role.has("id") && role.has("name")) {
                    fresh[role.get("id").asString] = role.get("name").asString
                }
            }

            roleNames = fresh
            plugin.logger.info("Кэшировано ролей: ${fresh.size}")
        } catch (e: Exception) {
            plugin.logger.warning("Не удалось загрузить названия ролей: ${e.message}")
        }
    }

    /** guild_id берём из кэша шлюза, иначе — из канала. */
    private fun resolveGuildId(token: String): String? {
        val response = http.get("$channelApi", token)
        if (response.statusCode() != 200) {
            plugin.logger.warning("Не удалось получить канал: HTTP ${response.statusCode()}")
            return null
        }

        val channel = JsonParser.parseString(response.body()).asJsonObject
        val guild = channel.get("guild_id")?.takeIf { !it.isJsonNull }?.asString
        if (guild.isNullOrEmpty()) {
            plugin.logger.warning("Канал не принадлежит серверу (guild_id отсутствует)")
            return null
        }

        guildId = guild
        return guild
    }

    /**
     * Удаляет сообщения старше указанного количества часов.
     *
     * Защита от зависания:
     *  - у каждого запроса свой короткий таймаут (purge-timeout-seconds);
     *  - вся операция ограничена по времени (purge-max-seconds);
     *  - таймаут или ошибка одного запроса не обрушивают очистку целиком;
     *  - удаление пачками по 100 сообщений вместо сотни отдельных запросов.
     */
    fun purgeOldMessages(hours: Int) {
        val token = config.botToken
        if (token.isEmpty() || config.channelId.isEmpty()) return

        val timeout = Duration.ofSeconds(config.purgeTimeoutSeconds.toLong())
        val cutoff = System.currentTimeMillis() - hours * 60L * 60L * 1000L
        val deadline = System.currentTimeMillis() + config.purgeMaxSeconds * 1000L

        var before: String? = null
        var deleted = 0
        var pages = 0
        var failures = 0
        var reason = "история обработана"

        try {
            while (pages < MAX_PAGES && deleted < MAX_DELETES) {
                if (!plugin.isEnabled) {
                    reason = "плагин выключен"
                    break
                }

                if (System.currentTimeMillis() >= deadline) {
                    reason = "вышел лимит времени"
                    break
                }

                val url = buildString {
                    append(channelApi)
                    append("/messages?limit=100")
                    if (before != null) {
                        append("&before=")
                        append(before)
                    }
                }

                val response = try {
                    http.get(url, token, timeout)
                } catch (e: HttpTimeoutException) {
                    plugin.logger.warning(
                        "Очистка истории: Discord API не ответил за ${config.purgeTimeoutSeconds} с — очистка остановлена"
                    )
                    reason = "таймаут Discord API"
                    break
                } catch (e: IOException) {
                    plugin.logger.warning(
                        "Очистка истории: нет связи с Discord (${e.message}) — очистка остановлена"
                    )
                    reason = "сетевая ошибка"
                    break
                }

                if (response.statusCode() == 429) {
                    val wait = retryAfterMs(response)
                    plugin.logger.warning("Очистка истории: Discord дал лимит запросов, ждём $wait мс")
                    failures++
                    if (failures >= MAX_FAILURES) {
                        reason = "лимит запросов Discord"
                        break
                    }
                    Thread.sleep(wait)
                    continue
                }

                if (response.statusCode() != 200) {
                    plugin.logger.warning(
                        "Очистка истории: не удалось получить историю, HTTP ${response.statusCode()} — остановлено"
                    )
                    reason = "HTTP ${response.statusCode()}"
                    break
                }

                failures = 0

                val array = JsonParser.parseString(response.body()).asJsonArray
                if (array.isEmpty()) {
                    reason = "история кончилась"
                    break
                }
                pages++

                val oldIds = ArrayList<String>()
                for (element in array) {
                    val message = element.asJsonObject
                    val id = message.get("id")?.asString ?: continue
                    val timestamp = message.get("timestamp")?.takeIf { !it.isJsonNull }?.asString ?: continue
                    val millis = runCatching { Instant.parse(timestamp).toEpochMilli() }.getOrNull() ?: continue

                    if (millis >= cutoff) continue
                    if (isOwnOrBotMessage(message)) continue

                    oldIds.add(id)
                }

                if (oldIds.isNotEmpty()) {
                    val removed = deleteMessages(oldIds, token, timeout, deadline)
                    deleted += removed
                    if (removed < oldIds.size) {
                        reason = "часть сообщений удалить не удалось"
                        break
                    }
                }

                if (array.size() < 100) {
                    reason = "история кончилась"
                    break
                }

                before = array[array.size() - 1].asJsonObject.get("id")?.asString ?: break
                Thread.sleep(PAGE_DELAY_MS)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            reason = "прервано"
        } catch (e: Exception) {
            plugin.logger.warning("Ошибка при очистке истории Discord: ${e.message}")
            reason = "ошибка ${e.message}"
        }

        plugin.logger.info(
            "Очистка истории Discord завершена: удалено $deleted сообщений старше $hours ч. ($reason)"
        )
    }

    /**
     * Удаляет пачку сообщений.
     * Сначала массовый запрос (1 вместо N), при отказе — удаление по одному.
     */
    private fun deleteMessages(
        ids: List<String>,
        token: String,
        timeout: Duration,
        deadline: Long
    ): Int {
        if (ids.isEmpty()) return 0

        if (ids.size >= 2) {
            val bulk = try {
                bulkDelete(ids, token, timeout)
            } catch (e: HttpTimeoutException) {
                plugin.logger.warning(
                    "Очистка истории: массовое удаление не ответило вовремя — удаляю по одному"
                )
                null
            } catch (e: Exception) {
                plugin.logger.warning(
                    "Очистка истории: массовое удаление не удалось (${e.message}) — удаляю по одному"
                )
                null
            }

            if (bulk != null) return bulk
        }

        var deleted = 0

        for (id in ids) {
            if (System.currentTimeMillis() >= deadline) {
                plugin.logger.warning(
                    "Очистка истории: вышли из-под лимита времени — часть сообщений оставлена"
                )
                break
            }

            try {
                val response = http.delete("$channelApi/messages/$id", token, timeout)

                when (response.statusCode()) {
                    204 -> deleted++
                    429 -> {
                        val wait = retryAfterMs(response)
                        plugin.logger.warning("Очистка истории: лимит Discord, ждём $wait мс")
                        Thread.sleep(wait)
                        val retry = http.delete("$channelApi/messages/$id", token, timeout)
                        if (retry.statusCode() == 204) deleted++
                    }
                    403 -> {
                        plugin.logger.warning(
                            "Очистка истории: у бота нет прав MANAGE_MESSAGES в канале ${config.channelId}"
                        )
                        return deleted
                    }
                    else -> plugin.logger.warning(
                        "Не удалось удалить сообщение $id: HTTP ${response.statusCode()}"
                    )
                }
            } catch (e: HttpTimeoutException) {
                plugin.logger.warning("Очистка истории: таймаут при удалении $id — прекращаю")
                return deleted
            } catch (e: Exception) {
                plugin.logger.warning("Ошибка удаления $id: ${e.message}")
            }

            Thread.sleep(DELETE_DELAY_MS)
        }

        return deleted
    }

    /** Массовое удаление Discord. null — запрос не прошёл, нужен запасной путь. */
    private fun bulkDelete(ids: List<String>, token: String, timeout: Duration): Int? {
        val body = JsonObject().apply {
            add("messages", JsonArray().apply { ids.forEach { add(it) } })
        }.toString()

        var response = http.deleteWithBody("$channelApi/messages/bulk-delete", body, token, timeout)

        if (response.statusCode() == 429) {
            Thread.sleep(retryAfterMs(response))
            response = http.deleteWithBody("$channelApi/messages/bulk-delete", body, token, timeout)
        }

        if (response.statusCode() == 204) return ids.size

        plugin.logger.warning(
            "Массовое удаление вернуло HTTP ${response.statusCode()} — удаляю по одному"
        )
        return null
    }

    /** Свои webhook-сообщения и сообщения любых ботов не трогаем. */
    private fun isOwnOrBotMessage(message: JsonObject): Boolean {
        message.get("webhook_id")?.takeIf { !it.isJsonNull }?.asString?.let { webhookId ->
            if (webhookId == config.webhookId) return true
        }

        val author = message.getAsJsonObject("author") ?: return false
        val isBot = author.get("bot")?.takeIf { !it.isJsonNull }?.asBoolean ?: false
        return isBot
    }

    private fun retryAfterMs(response: HttpResponse<*>): Long {
        val header = response.headers().firstValue("Retry-After").orElse(null)
        val fromHeader = header?.toDoubleOrNull()?.times(1000)?.toLong()
        if (fromHeader != null) return fromHeader.coerceIn(500L, 30_000L)

        val body = response.body() as? String
        val fromBody = body?.let {
            runCatching {
                JsonParser.parseString(it).asJsonObject.get("retry_after").asDouble * 1000
            }.getOrNull()?.toLong()
        }

        return (fromBody ?: 2000L).coerceIn(500L, 30_000L)
    }

    companion object {
        private const val MAX_PAGES = 50
        private const val MAX_DELETES = 500
        private const val MAX_FAILURES = 3
        private const val PAGE_DELAY_MS = 500L
        private const val DELETE_DELAY_MS = 350L
    }
}
