package net.Mirik9724.MiDSChat

import com.google.gson.JsonParser
import net.Mirik9724.api.copyFileFromJar
import net.Mirik9724.api.isAvailableNewVersion
import net.Mirik9724.api.loadYmlFile
import net.Mirik9724.api.tryCreatePath
import net.Mirik9724.api.updateYmlFromJar
import org.bukkit.Bukkit
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.AsyncPlayerChatEvent
import org.bukkit.event.player.PlayerAdvancementDoneEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.metadata.FixedMetadataValue
import org.bukkit.plugin.java.JavaPlugin
import org.bukkit.scheduler.BukkitTask
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletionStage

lateinit var data: Map<String, String>
private val messageBuffer = StringBuilder()
const val conf = "config.yml"

class MiDSChat : JavaPlugin(), Listener {

    private var webSocket: WebSocket? = null
    private var heartbeatTask: BukkitTask? = null
    private var discordSequence: Int? = null
    private val messageBuffer = StringBuilder()

    override fun onEnable() {

        tryCreatePath(File("plugins/MiDSChat"))

        copyFileFromJar(conf, "plugins/MiDSChat", this.javaClass.classLoader)

        updateYmlFromJar(
            conf,
            "plugins/MiDSChat/$conf",
            this.javaClass.classLoader
        )

        data = loadYmlFile("plugins/MiDSChat/$conf")

        if (data["checkUpdates"] == "true") {
            if (isAvailableNewVersion(
                    "https://githubusercontent.com",
                    this.description.version
                )
            ) {
                logger.info("New version available")
            }
        }

        server.pluginManager.registerEvents(this, this)

        connectToDiscord()

        sendWebhookPayload("""{"content":"🟢 Сервер запущен"}""")

        logger.info("Plugin ON")
    }

    override fun onDisable() {

        sendWebhookPayload("""{"content":"🔴 Сервер остановлен"}""")

        heartbeatTask?.cancel()

        webSocket?.sendClose(1000, "Plugin disabled")

        logger.info("Plugin OFF")
    }

    // ======================================================
    // WEBHOOK
    // ======================================================

    private fun sendWebhookPayload(json: String) {

        val webhookUrl = data["webhookUrl"] ?: return

        if (webhookUrl.isEmpty()) return

        Bukkit.getScheduler().runTaskAsynchronously(this, Runnable {

            try {

                val connection =
                    (URL(webhookUrl).openConnection() as HttpURLConnection).apply {

                        requestMethod = "POST"

                        setRequestProperty(
                            "Content-Type",
                            "application/json"
                        )

                        doOutput = true
                    }

                connection.outputStream.use {
                    it.write(json.toByteArray(StandardCharsets.UTF_8))
                }

                connection.responseCode

                connection.disconnect()

            } catch (e: Exception) {

                logger.warning("Ошибка отправки вебхука: ${e.message}")
            }
        })
    }

    private fun sendEmbedNotification(
        title: String,
        description: String,
        color: Int,
        avatarUrl: String?
    ) {

        val escapedTitle = title.replace("\"", "\\\"")
        val escapedDesc = description.replace("\"", "\\\"")

        val json = buildString {

            append("{\"embeds\":[{")

            append("\"title\":\"$escapedTitle\",")
            append("\"description\":\"$escapedDesc\",")
            append("\"color\":$color")

            if (avatarUrl != null) {
                append(",\"thumbnail\":{\"url\":\"$avatarUrl\"}")
            }

            append("}]}")
        }

        sendWebhookPayload(json)
    }

    private fun sendEmbedNotificationSync(
        title: String,
        description: String,
        color: Int,
        avatarUrl: String?
    ) {

        val webhookUrl = data["webhookUrl"] ?: return

        if (webhookUrl.isEmpty()) return

        try {

            val connection =
                (URL(webhookUrl).openConnection() as HttpURLConnection).apply {

                    requestMethod = "POST"

                    setRequestProperty(
                        "Content-Type",
                        "application/json"
                    )

                    doOutput = true

                    connectTimeout = 2000
                }

            val escapedTitle = title.replace("\"", "\\\"")
            val escapedDesc = description.replace("\"", "\\\"")

            val json = buildString {

                append("{\"embeds\":[{")

                append("\"title\":\"$escapedTitle\",")
                append("\"description\":\"$escapedDesc\",")
                append("\"color\":$color")

                if (avatarUrl != null) {
                    append(",\"thumbnail\":{\"url\":\"$avatarUrl\"}")
                }

                append("}]}")
            }

            connection.outputStream.use {
                it.write(json.toByteArray(StandardCharsets.UTF_8))
            }

            connection.responseCode

            connection.disconnect()

        } catch (_: Exception) {
        }
    }

    private fun getAvatarUrl(uuid: String): String {

        val skinBase =
            data["skinUrl"]?.ifEmpty {
                "https://crafatar.com"
            } ?: "https://crafatar.com"

        return "$skinBase/avatars/$uuid?overlay"
    }

    // ======================================================
    // MINECRAFT -> DISCORD
    // ======================================================

    @EventHandler(
        priority = EventPriority.MONITOR,
        ignoreCancelled = true
    )
    fun onPlayerChat(event: AsyncPlayerChatEvent) {

        if (event.player.hasMetadata("discord_bot_msg")) return

        val playerName = event.player.name

        val message =
            event.message.replace("\"", "\\\"")

        val avatarUrl =
            getAvatarUrl(event.player.uniqueId.toString())

        val json = """
        {
            "username":"$playerName",
            "avatar_url":"$avatarUrl",
            "content":"$message"
        }
        """.trimIndent()

        sendWebhookPayload(json)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerJoin(event: PlayerJoinEvent) {

        val player = event.player

        val avatar =
            getAvatarUrl(player.uniqueId.toString())

        if (!player.hasPlayedBefore()) {

            sendEmbedNotification(
                "✨ Добро пожаловать!",
                "**${player.name}** впервые зашел на сервер!",
                15844367,
                avatar
            )

        } else {

            sendEmbedNotification(
                "Вход на сервер",
                "**${player.name}** зашел на сервер",
                3066993,
                avatar
            )
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerQuit(event: PlayerQuitEvent) {

        val player = event.player

        val avatar =
            getAvatarUrl(player.uniqueId.toString())

        sendEmbedNotification(
            "Выход с сервера",
            "**${player.name}** покинул сервер",
            15158332,
            avatar
        )
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerDeath(event: PlayerDeathEvent) {

        val player = event.entity

        val avatar =
            getAvatarUrl(player.uniqueId.toString())

        val deathMessage =
            event.deathMessage ?: "${player.name} умер"

        sendEmbedNotification(
            "☠️ Смерть",
            deathMessage,
            10038562,
            avatar
        )
    }

    @EventHandler(
        priority = EventPriority.MONITOR,
        ignoreCancelled = true
    )
    fun onPlayerAdvancement(event: PlayerAdvancementDoneEvent) {

        val advancement = event.advancement

        val key = advancement.key.key

        if (key.startsWith("recipes/")) return

        val advName =
            key.substringAfterLast('/')
                .replace('_', ' ')
                .replaceFirstChar { it.uppercase() }

        val avatar =
            getAvatarUrl(event.player.uniqueId.toString())

        sendEmbedNotification(
            "🏆 Достижение получено",
            "**${event.player.name}** выполнил: `$advName`",
            10181046,
            avatar
        )
    }

    // ======================================================
    // DISCORD -> MINECRAFT
    // ======================================================

    private fun connectToDiscord() {

        val botToken = data["botToken"] ?: return
        val channelId = data["channelId"] ?: return

        if (
            botToken.isEmpty() ||
            channelId.isEmpty()
        ) return

        val client = HttpClient.newHttpClient()

        client.newWebSocketBuilder()
            .buildAsync(
                URI.create(
                    "wss://gateway.discord.gg/?v=10&encoding=json"
                ),

                object : WebSocket.Listener {

                    override fun onOpen(webSocket: WebSocket) {

                        this@MiDSChat.webSocket = webSocket

                        logger.info("Discord Gateway connected")

                        val identify = """
                    {
                      "op":2,
                      "d":{
                        "token":"$botToken",
                        "intents":515,
                        "properties":{
                          "${'$'}os":"linux",
                          "${'$'}browser":"MiDSChat",
                          "${'$'}device":"MiDSChat"
                        }
                      }
                    }
                    """.trimIndent()

                        webSocket.sendText(
                            identify,
                            true
                        )

                        logger.info("Discord identify sent")

                        webSocket.request(1)
                    }

                    override fun onText(
                        webSocket: WebSocket,
                        data: CharSequence,
                        last: Boolean
                    ): CompletionStage<*>? {

                        try {

                            // =========================
                            // PACKET BUFFER
                            // =========================

                            messageBuffer.append(data)

                            if (!last) {
                                webSocket.request(1)
                                return null
                            }

                            val payload =
                                messageBuffer.toString()

                            messageBuffer.setLength(0)

                            logger.info(
                                "DISCORD RAW: $payload"
                            )

                            // =========================
                            // JSON
                            // =========================

                            val json =
                                JsonParser.parseString(payload)
                                    .asJsonObject

                            // =========================
                            // SEQUENCE
                            // =========================

                            if (
                                json.has("s") &&
                                !json.get("s").isJsonNull
                            ) {

                                discordSequence =
                                    json.get("s").asInt
                            }

                            // =========================
                            // OPCODE
                            // =========================

                            if (json.has("op")) {

                                val op =
                                    json.get("op").asInt

                                // HELLO
                                if (op == 10) {

                                    val interval =
                                        json.getAsJsonObject("d")
                                            .get("heartbeat_interval")
                                            .asLong

                                    startHeartbeat(interval)

                                    logger.info(
                                        "Discord heartbeat started ($interval ms)"
                                    )
                                }

                                // HEARTBEAT ACK
                                if (op == 11) {

                                    webSocket.request(1)

                                    return null
                                }
                            }

                            // =========================
                            // EVENT TYPE
                            // =========================

                            if (
                                json.has("t") &&
                                !json.get("t").isJsonNull
                            ) {

                                val type =
                                    json.get("t").asString

                                logger.info(
                                    "DISCORD EVENT: $type"
                                )

                                if (type == "MESSAGE_CREATE") {

                                    parseAndInjectToChat(
                                        payload,
                                        channelId
                                    )
                                }
                            }

                        } catch (e: Exception) {

                            logger.warning(
                                "Discord websocket error: ${e.message}"
                            )
                        }

                        webSocket.request(1)

                        return null
                    }

                    override fun onClose(
                        webSocket: WebSocket,
                        statusCode: Int,
                        reason: String
                    ): CompletionStage<*>? {

                        logger.warning(
                            "Discord closed: $statusCode / $reason"
                        )

                        heartbeatTask?.cancel()

                        Bukkit.getScheduler().runTaskLater(
                            this@MiDSChat,

                            Runnable {
                                connectToDiscord()
                            },

                            100L
                        )

                        return null
                    }

                    override fun onError(
                        webSocket: WebSocket,
                        error: Throwable
                    ) {

                        logger.warning(
                            "Discord WS Error: ${error.message}"
                        )
                    }
                }
            )
    }

    private fun startHeartbeat(interval: Long) {

        heartbeatTask?.cancel()

        heartbeatTask =
            Bukkit.getScheduler()
                .runTaskTimerAsynchronously(
                    this,

                    Runnable {

                        try {

                            val heartbeat =
                                """{"op":1,"d":$discordSequence}"""

                            webSocket?.sendText(
                                heartbeat,
                                true
                            )

                        } catch (e: Exception) {

                            logger.warning(
                                "Heartbeat error: ${e.message}"
                            )
                        }
                    },

                    interval / 50,
                    interval / 50
                )
    }

    private fun parseAndInjectToChat(
        json: String,
        targetChannelId: String
    ) {

        try {

            val obj =
                JsonParser.parseString(json)
                    .asJsonObject

            if (
                !obj.has("t") ||
                obj.get("t").isJsonNull
            ) return

            val eventType =
                obj.get("t").asString

            if (eventType != "MESSAGE_CREATE") return

            val dataObj =
                obj.getAsJsonObject("d")

            if (
                !dataObj.has("channel_id")
            ) return

            val channelId =
                dataObj.get("channel_id").asString

            logger.info(
                "DISCORD MESSAGE CHANNEL: $channelId"
            )

            if (channelId != targetChannelId) {
                return
            }

            if (dataObj.has("webhook_id")) {
                return
            }

            val author =
                dataObj.getAsJsonObject("author")

            if (
                author.has("bot") &&
                author.get("bot").asBoolean
            ) {
                return
            }

            val username =
                author.get("username").asString

            if (
                !dataObj.has("content") ||
                dataObj.get("content").isJsonNull
            ) return

            val content =
                dataObj.get("content").asString

            if (content.isBlank()) {
                return
            }

            // =========================
            // PREFIX
            // =========================

            val discordPrefix =
                data["discordPrefix"]
                    ?: "§9[Discord]"

            // =========================
            // ROLE PREFIX
            // =========================

            var rolePrefix = ""

            if (
                data["showDiscordRoles"] == "true"
            ) {

                if (dataObj.has("member")) {

                    val member =
                        dataObj.getAsJsonObject("member")

                    if (member.has("roles")) {

                        val roles =
                            member.getAsJsonArray("roles")

                        if (roles.size() > 0) {

                            rolePrefix =
                                "§d[DISCORD] "
                        }
                    }
                }
            }

            val finalMessage =
                "$discordPrefix " +
                        rolePrefix +
                        "§f$username§8: §7$content"

            logger.info(
                "DISCORD -> MC: $finalMessage"
            )

            Bukkit.getScheduler().runTask(
                this,
                Runnable {

                    Bukkit.broadcastMessage(
                        finalMessage
                    )

                    Bukkit.getConsoleSender()
                        .sendMessage(finalMessage)
                }
            )

        } catch (e: Exception) {

            logger.warning(
                "Discord parse error: ${e.message}"
            )
        }
    }
}
