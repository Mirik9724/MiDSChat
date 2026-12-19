package net.Mirik9724.MiDSChat

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bukkit.plugin.Plugin
import org.bukkit.scheduler.BukkitTask
import java.net.URI
import java.net.http.WebSocket
import java.util.concurrent.CompletionStage

/** Получатель сообщений из Discord (вызывается из потока шлюза). */
interface DiscordMessageListener {
    fun onDiscordMessage(displayName: String, content: String, roleName: String)
}

/**
 * Discord Gateway (WebSocket).
 *
 * Что исправлено:
 *  - переподключение после выключения плагина (был zombie-reconnect и исключение в планировщике);
 *  - бесконечный цикл переподключений при невалидном токене (теперь backoff и лимит попыток);
 *  - stale `s` после reconnect — Discord закрывал соединение с 4007 (теперь сброс при новом IDENTIFY);
 *  - `s` хранился в Int — переполнение на долгих сессиях (теперь Long);
 *  - op 7 (Reconnect) обрабатывался как обычное закрытие — теперь корректный RESUME;
 *  - нет контроля heartbeat ACK — зависшее соединение могло висеть молча (теперь переподключение);
 *  - `s` из диспатча теперь обновляется из любого payload, а не только из MESSAGE_CREATE.
 */
class DiscordGateway(
    private val plugin: Plugin,
    private val config: PluginConfig,
    private val http: DiscordHttp,
    private val rest: DiscordRest,
    private val listener: DiscordMessageListener
) {

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var sessionId: String? = null

    @Volatile
    private var sequence: Long? = null

    @Volatile
    private var lastHeartbeatAck = 0L

    @Volatile
    private var closing = false

    @Volatile
    private var resumeRequested = false

    private var attempts = 0
    private var heartbeatTask: BukkitTask? = null
    private val buffer = StringBuilder()

    fun start() {
        closing = false
        connect()
    }

    fun stop() {
        closing = true
        heartbeatTask?.cancel()
        heartbeatTask = null
        try {
            webSocket?.sendClose(1000, "Plugin disabled")
        } catch (_: Exception) {
        }
        webSocket = null
    }

    private fun connect() {
        if (closing || !plugin.isEnabled) return
        if (config.botToken.isEmpty() || config.channelId.isEmpty()) return

        try {
            http.openWebSocket(
                URI.create("wss://gateway.discord.gg/?v=10&encoding=json"),
                socketListener
            ).whenComplete { _, error ->
                if (error != null) {
                    plugin.logger.warning("Не удалось подключиться к Discord: ${error.message}")
                }
            }
        } catch (e: Exception) {
            plugin.logger.warning("Не удалось подключиться к Discord: ${e.message}")
            scheduleReconnect()
        }
    }

    private val socketListener = object : WebSocket.Listener {

        override fun onOpen(socket: WebSocket) {
            webSocket = socket
            attempts = 0
            buffer.setLength(0)
            plugin.logger.info("Discord Gateway подключён")

            val currentSession = sessionId
            if (resumeRequested && currentSession != null) {
                resumeRequested = false
                socket.sendText(gson.toJson(buildResume(currentSession)), true)
                plugin.logger.info("Отправлен RESUME (session ${currentSession.take(6)}…)")
            } else {
                sessionId = null
                sequence = null
                socket.sendText(gson.toJson(buildIdentify()), true)
                plugin.logger.info("Discord identify отправлен")
            }

            socket.request(1)
        }

        override fun onText(
            socket: WebSocket,
            data: CharSequence,
            last: Boolean
        ): CompletionStage<*>? {
            synchronized(buffer) { buffer.append(data) }

            if (!last) {
                socket.request(1)
                return null
            }

            val payload = synchronized(buffer) {
                val text = buffer.toString()
                buffer.setLength(0)
                text
            }

            try {
                handlePayload(payload)
            } catch (e: Exception) {
                plugin.logger.warning("Ошибка обработки Gateway: ${e.message}")
            }

            socket.request(1)
            return null
        }

        override fun onClose(
            socket: WebSocket,
            statusCode: Int,
            reason: String
        ): CompletionStage<*>? {
            plugin.logger.warning("Discord закрыт: $statusCode / $reason")
            heartbeatTask?.cancel()
            heartbeatTask = null
            scheduleReconnect()
            return null
        }

        override fun onError(
            socket: WebSocket,
            error: Throwable
        ) {
            plugin.logger.warning("Ошибка Discord WS: ${error.message}")
        }
    }

    private fun handlePayload(payload: String) {
        val json = JsonParser.parseString(payload).asJsonObject

        json.get("s")?.takeIf { !it.isJsonNull }?.let { sequence = it.asLong }

        val op = json.get("op")?.takeIf { !it.isJsonNull }?.asInt ?: return

        when (op) {
            0 -> handleDispatch(json)
            1 -> sendHeartbeat()
            10 -> {
                val interval = json.getAsJsonObject("d").get("heartbeat_interval").asLong
                startHeartbeat(interval)
            }
            11 -> lastHeartbeatAck = System.currentTimeMillis()
            7 -> {
                plugin.logger.info("Discord запросил переподключение (op 7) — будет RESUME")
                resumeRequested = true
                closeSocket("Reconnect")
            }
            9 -> {
                plugin.logger.warning("Discord: невалидная сессия (op 9) — новое подключение")
                sessionId = null
                sequence = null
                resumeRequested = false
                closeSocket("Invalid session")
            }
        }
    }

    private fun handleDispatch(json: JsonObject) {
        val type = json.get("t")?.takeIf { !it.isJsonNull }?.asString ?: return
        val data = json.getAsJsonObject("d") ?: return

        when (type) {
            "READY" -> sessionId = data.get("session_id")?.takeIf { !it.isJsonNull }?.asString
            "MESSAGE_CREATE" -> handleMessageCreate(data)
        }
    }

    private fun handleMessageCreate(data: JsonObject) {
        val channelId = data.get("channel_id")?.takeIf { !it.isJsonNull }?.asString ?: return
        if (channelId != config.channelId) return
        if (data.has("webhook_id")) return

        data.get("guild_id")?.takeIf { !it.isJsonNull }?.asString?.let { rest.setGuildId(it) }

        val author = data.getAsJsonObject("author") ?: return
        if (author.get("bot")?.takeIf { !it.isJsonNull }?.asBoolean == true) return

        val member = data.get("member")?.takeIf { !it.isJsonNull }?.asJsonObject

        val nick = member?.get("nick")?.takeIf { !it.isJsonNull }?.asString
        val globalName = author.get("global_name")?.takeIf { !it.isJsonNull }?.asString
        val displayName = when {
            !nick.isNullOrEmpty() -> nick
            !globalName.isNullOrEmpty() -> globalName
            else -> author.get("username")?.asString ?: return
        }

        val content = data.get("content")?.takeIf { !it.isJsonNull }?.asString.orEmpty()
        if (content.isBlank()) return

        var roleName = ""
        if (config.showDiscordRoles && member != null) {
            val roles = member.getAsJsonArray("roles")
            if (roles != null && roles.size() > 0) {
                val firstRoleId = roles.get(0).asString
                val found = rest.roleName(firstRoleId)
                if (!found.isNullOrBlank() && found != "@everyone") {
                    roleName = "§d[${sanitize(found)}] "
                }
            }
        }

        listener.onDiscordMessage(displayName, content, roleName)
    }

    private fun buildIdentify(): JsonObject = JsonObject().apply {
        addProperty("op", 2)
        add("d", JsonObject().apply {
            addProperty("token", config.botToken)
            addProperty("intents", INTENTS)
            add("properties", JsonObject().apply {
                addProperty("\$os", "linux")
                addProperty("\$browser", "MiDSChat")
                addProperty("\$device", "MiDSChat")
            })
        })
    }

    private fun buildResume(currentSession: String): JsonObject = JsonObject().apply {
        addProperty("op", 6)
        add("d", JsonObject().apply {
            addProperty("token", config.botToken)
            addProperty("session_id", currentSession)
            sequence?.let { addProperty("seq", it) }
        })
    }

    private fun startHeartbeat(intervalMs: Long) {
        heartbeatTask?.cancel()

        val ticks = (intervalMs / 50L).coerceAtLeast(1L)
        lastHeartbeatAck = System.currentTimeMillis()

        heartbeatTask = plugin.server.scheduler.runTaskTimerAsynchronously(
            plugin,
            Runnable {
                try {
                    if (System.currentTimeMillis() - lastHeartbeatAck > intervalMs * 3L) {
                        plugin.logger.warning("Discord: нет ответа на heartbeat — переподключаюсь")
                        closeSocket("Heartbeat timeout")
                        return@Runnable
                    }
                    sendHeartbeat()
                } catch (e: Exception) {
                    plugin.logger.warning("Ошибка heartbeat: ${e.message}")
                }
            },
            ticks,
            ticks
        )
    }

    private fun sendHeartbeat() {
        val socket = webSocket ?: return
        val heartbeat = JsonObject().apply {
            addProperty("op", 1)
            val current = sequence
            if (current != null) {
                addProperty("d", current)
            } else {
                add("d", JsonNull.INSTANCE)
            }
        }
        socket.sendText(gson.toJson(heartbeat), true)
    }

    private fun closeSocket(reason: String) {
        try {
            webSocket?.sendClose(1000, reason)
        } catch (_: Exception) {
        }
    }

    private fun scheduleReconnect() {
        if (closing || !plugin.isEnabled) return

        attempts++
        if (attempts > config.reconnectMaxAttempts) {
            plugin.logger.severe(
                "Discord Gateway: исчерпаны попытки подключения ($attempts). " +
                    "Проверьте botToken, channelId и права бота."
            )
            return
        }

        val delay = minOf(MAX_BACKOFF_MS, BASE_BACKOFF_MS shl minOf(attempts - 1, 5))
        plugin.logger.info(
            "Переподключение к Discord через ${delay / 1000} с (попытка $attempts)"
        )

        plugin.server.scheduler.runTaskLater(
            plugin,
            Runnable { connect() },
            delay / 50L
        )
    }

    /** Убирает legacy-коды Minecraft, чтобы текст из Discord не ломал форматирование. */
    private fun sanitize(text: String): String = text.replace("§", "")

    companion object {
        private val gson = com.google.gson.Gson()

        /** GUILDS + GUILD_MESSAGES + MESSAGE_CONTENT. */
        private const val INTENTS = 33281

        private const val BASE_BACKOFF_MS = 5_000L
        private const val MAX_BACKOFF_MS = 60_000L
    }
}
