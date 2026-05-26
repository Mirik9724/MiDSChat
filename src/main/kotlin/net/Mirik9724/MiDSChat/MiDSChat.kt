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
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletionStage

lateinit var data: Map<String, String>
private val roleCache = mutableMapOf<String, String>()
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

        Bukkit.getScheduler().runTaskLaterAsynchronously(this, Runnable {
            fetchRoleNames()
        }, 100L)

        sendWebhookPayload("""{"content":"🟢 Сервер запущен"}""")

        logger.info("Plugin ON")
    }

    override fun onDisable() {

        sendWebhookPayload("""{"content":"🔴 Сервер остановлен"}""")

        heartbeatTask?.cancel()

        webSocket?.sendClose(1000, "Plugin disabled")

        logger.info("Plugin OFF")
    }

    private fun fetchRoleNames() {
        val botToken = data["botToken"] ?: return
        val channelId = data["channelId"] ?: return

        try {
            // Сначала узнаем ID сервера по ID канала
            val client = HttpClient.newHttpClient()
            val channelReq = HttpRequest.newBuilder()
                .uri(URI.create("https://discord.com/api/v10/channels/$channelId"))
                .header("Authorization", "Bot $botToken")
                .GET()
                .build()

            val channelResp = client.send(channelReq, HttpResponse.BodyHandlers.ofString())
            val guildId = JsonParser.parseString(channelResp.body()).asJsonObject.get("guild_id").asString

            // Теперь получаем все роли этого сервера
            val rolesReq = HttpRequest.newBuilder()
                .uri(URI.create("https://discord.com/api/v10/guilds/$guildId/roles"))
                .header("Authorization", "Bot $botToken")
                .GET()
                .build()

            val rolesResp = client.send(rolesReq, HttpResponse.BodyHandlers.ofString())
            val rolesArray = JsonParser.parseString(rolesResp.body()).asJsonArray

            roleCache.clear()
            rolesArray.forEach {
                val role = it.asJsonObject
                roleCache[role.get("id").asString] = role.get("name").asString
            }
            logger.info("Кэшировано ролей: ${roleCache.size}")

        } catch (e: Exception) {
            logger.warning("Не удалось загрузить названия ролей: ${e.message}")
        }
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
                        "intents":33281,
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
                        messageBuffer.append(data)

                        if (!last) {
                            webSocket.request(1)
                            return null
                        }

                        val payload = messageBuffer.toString()
                        messageBuffer.setLength(0) // Очищаем для следующего раза

                        try {
                            val json = JsonParser.parseString(payload).asJsonObject

                            // Логируем для отладки (потом можно убрать)
                            // logger.info("Payload: $payload")

                            // Обновляем sequence
                            if (json.has("s") && !json.get("s").isJsonNull) {
                                discordSequence = json.get("s").asInt
                            }

                            val op = json.get("op").asInt

                            if (op == 10) { // HELLO
                                val interval = json.getAsJsonObject("d").get("heartbeat_interval").asLong
                                startHeartbeat(interval)
                            } else if (op == 0) { // Dispatch (Events)
                                val type = json.get("t").asString
                                if (type == "MESSAGE_CREATE") {
                                    parseAndInjectToChat(payload, channelId)
                                }
                            }
                        } catch (e: Exception) {
                            logger.warning("Ошибка обработки JSON: ${e.message}")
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

    private fun parseAndInjectToChat(json: String, targetChannelId: String) {
        try {
            val obj = JsonParser.parseString(json).asJsonObject
            if (!obj.has("t") || obj.get("t").isJsonNull) return
            if (obj.get("t").asString != "MESSAGE_CREATE") return

            val dataObj = obj.getAsJsonObject("d")
            if (dataObj.get("channel_id").asString != targetChannelId) return
            if (dataObj.has("webhook_id")) return

            val author = dataObj.getAsJsonObject("author")
            if (author.has("bot") && author.get("bot").asBoolean) return

            // --- ЛОГИКА ОПРЕДЕЛЕНИЯ ИМЕНИ ---
            val member = if (dataObj.has("member")) dataObj.getAsJsonObject("member") else null

            val displayName = when {
                member != null && member.has("nick") && !member.get("nick").isJsonNull -> member.get("nick").asString
                author.has("global_name") && !author.get("global_name").isJsonNull -> author.get("global_name").asString
                else -> author.get("username").asString
            }

            val content = dataObj.get("content").asString
            if (content.isBlank()) return

            // --- ЛОГИКА ОПРЕДЕЛЕНИЯ РОЛИ ---
            var roleName = ""
            if (data["showDiscordRoles"] == "true" && member != null && member.has("roles")) {
                val roles = member.getAsJsonArray("roles")
                if (roles.size() > 0) {
                    // Берем ID первой роли
                    val firstRoleId = roles.get(0).asString
                    // Ищем название в кэше, если нет - пишем "Участник"
                    val foundRole = roleCache[firstRoleId]
                    if (foundRole != null && foundRole != "@everyone") {
                        roleName = "§d[$foundRole] "
                    }
                }
            }

            val discordPrefix = data["discordPrefix"] ?: "§9[Discord]"
            val finalMessage = "$discordPrefix $roleName§f$displayName§8: §7$content"

            Bukkit.getScheduler().runTask(this, Runnable {
                Bukkit.broadcastMessage(finalMessage)
                Bukkit.getConsoleSender().sendMessage(finalMessage)
            })

        } catch (e: Exception) {
            logger.warning("Ошибка парсинга Discord: ${e.message}")
        }
    }
}
