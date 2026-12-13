package net.Mirik9724.MiDSChat

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.Mirik9724.api.copyFileFromJar
import net.Mirik9724.api.isAvailableNewVersion
import net.Mirik9724.api.loadYmlFile
import net.Mirik9724.api.tryCreatePath
import net.Mirik9724.api.updateYmlFromJar
import net.skinsrestorer.api.PropertyUtils
import net.skinsrestorer.api.SkinsRestorerProvider
import de.jeter.chatex.api.events.PlayerUsesGlobalChatEvent
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerAdvancementDoneEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.metadata.MetadataValue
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
import java.time.Instant
import java.util.concurrent.CompletionStage

const val conf = "config.yml"

lateinit var data: Map<String, String>

private val gson = Gson()

class MiDSChat : JavaPlugin(), Listener {

    private var webSocket: WebSocket? = null
    private var heartbeatTask: BukkitTask? = null
    private var roleRefreshTask: BukkitTask? = null
    private var discordSequence: Int? = null
    private val messageBuffer = StringBuilder()

    private val roleCache = mutableMapOf<String, String>()

    private val supervanishAvailable: Boolean
        get() = Bukkit.getPluginManager().isPluginEnabled("SuperVanish")
                || Bukkit.getPluginManager().isPluginEnabled("PremiumVanish")

    private val skinsrestorerAvailable: Boolean
        get() = Bukkit.getPluginManager().isPluginEnabled("SkinsRestorer")

    private val chatexAvailable: Boolean
        get() = Bukkit.getPluginManager().isPluginEnabled("ChatEx")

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
                logger.info("Доступна новая версия")
            }
        }

        server.pluginManager.registerEvents(this, this)

        connectToDiscord()

        Bukkit.getScheduler().runTaskLaterAsynchronously(this, Runnable {
            fetchRoleNames()
        }, 100L)

        roleRefreshTask = Bukkit.getScheduler().runTaskTimerAsynchronously(
            this,
            Runnable { fetchRoleNames() },
            20L * 60L * 30L,
            20L * 60L * 30L
        )

        // --- НОВОЕ: Очистка старых сообщений Discord ---
        val purgeHours = data["purge-history-hours"]?.toIntOrNull() ?: 0
        if (purgeHours > 0) {
            Bukkit.getScheduler().runTaskLaterAsynchronously(this, Runnable {
                purgeOldDiscordMessages(purgeHours)
            }, 200L) // 10 секунд задержки, чтобы не нагружать старт
        }
        // -----------------------------------------------

        sendWebhookPayload("""{"content":"🟢 Сервер запущен"}""")

        logger.info("Плагин включён. ChatEx: $chatexAvailable, SuperVanish: $supervanishAvailable, SkinsRestorer: $skinsrestorerAvailable")
    }

    override fun onDisable() {

        sendWebhookPayload("""{"content":"🔴 Сервер остановлен"}""")

        heartbeatTask?.cancel()
        roleRefreshTask?.cancel()

        webSocket?.sendClose(1000, "Plugin disabled")

        logger.info("Плагин выключен")
    }

    // ======================================================
    // ОПРЕДЕЛЕНИЕ VANISH
    // ======================================================

    private fun isVanished(player: Player): Boolean {
        if (supervanishAvailable) {
            try {
                return de.myzelyam.api.vanish.VanishAPI.isInvisible(player)
            } catch (e: Throwable) {
                if (!vanishErrorLogged) {
                    logger.warning("SuperVanish API error: ${e.javaClass.simpleName} - ${e.message}")
                    vanishErrorLogged = true
                }
            }
        }

        for (meta: MetadataValue in player.getMetadata("vanished")) {
            if (meta.asBoolean()) return true
        }

        return false
    }

    private var vanishErrorLogged = false

    // ======================================================
    // ПОЛУЧЕНИЕ АВАТАРКИ ЧЕРЕЗ SKINSRESTORER
    // ======================================================

    private fun getAvatarUrl(player: Player): String {
        val format = data["skinFormat"] ?: "https://mc-heads.net/avatar/%player%/64.png"

        var textureId = "MHF_Steve"

        if (skinsrestorerAvailable) {
            try {
                val api = SkinsRestorerProvider.get()
                val property = api.playerStorage.getSkinForPlayer(player.uniqueId, player.name)

                if (property.isPresent) {
                    val textureUrl = PropertyUtils.getSkinTextureUrl(property.get())
                    if (textureUrl.isNotEmpty()) {
                        textureId = textureUrl.substringAfterLast("/")
                    }
                }
            } catch (_: Throwable) {
            }
        }

        return format
            .replace("%texture%", textureId)
            .replace("%texture_id%", textureId)
            .replace("%player%", player.name)
            .replace("%uuid%", player.uniqueId.toString())
    }

    // ======================================================
    // ЗАГРУЗКА НАЗВАНИЙ РОЛЕЙ
    // ======================================================

    private fun fetchRoleNames() {
        val botToken = data["botToken"] ?: return
        val channelId = data["channelId"] ?: return

        if (botToken.isEmpty() || channelId.isEmpty()) return

        try {
            val client = HttpClient.newHttpClient()

            val channelReq = HttpRequest.newBuilder()
                .uri(URI.create("https://discord.com/api/v10/channels/$channelId"))
                .header("Authorization", "Bot $botToken")
                .GET()
                .build()

            val channelResp = client.send(channelReq, HttpResponse.BodyHandlers.ofString())

            if (channelResp.statusCode() != 200) {
                logger.warning("Не удалось получить канал: HTTP ${channelResp.statusCode()}")
                return
            }

            val channelJson = JsonParser.parseString(channelResp.body()).asJsonObject

            if (!channelJson.has("guild_id") || channelJson.get("guild_id").isJsonNull) {
                logger.warning("Канал не принадлежит серверу (guild_id отсутствует)")
                return
            }

            val guildId = channelJson.get("guild_id").asString

            val rolesReq = HttpRequest.newBuilder()
                .uri(URI.create("https://discord.com/api/v10/guilds/$guildId/roles"))
                .header("Authorization", "Bot $botToken")
                .GET()
                .build()

            val rolesResp = client.send(rolesReq, HttpResponse.BodyHandlers.ofString())

            if (rolesResp.statusCode() != 200) {
                logger.warning("Не удалось получить роли: HTTP ${rolesResp.statusCode()}")
                return
            }

            val rolesArray = JsonParser.parseString(rolesResp.body()).asJsonArray

            roleCache.clear()
            rolesArray.forEach {
                val role = it.asJsonObject
                if (role.has("id") && role.has("name")) {
                    roleCache[role.get("id").asString] = role.get("name").asString
                }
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

                        connectTimeout = 5000
                        readTimeout = 5000
                    }

                connection.outputStream.use {
                    it.write(json.toByteArray(StandardCharsets.UTF_8))
                }

                val responseCode = connection.responseCode

                if (responseCode != 204 && responseCode != 200) {
                    logger.warning("Webhook вернул HTTP $responseCode")
                }

                connection.disconnect()

            } catch (e: Exception) {

                logger.warning("Ошибка отправки вебхука: ${e.message}")
            }
        })
    }

    private fun buildWebhookJson(
        content: String? = null,
        username: String? = null,
        avatarUrl: String? = null,
        embed: JsonObject? = null
    ): String {
        val root = JsonObject()

        if (content != null) {
            root.addProperty("content", content.take(2000))
        }

        if (username != null) {
            root.addProperty("username", username.take(80))
        }

        if (avatarUrl != null) {
            root.addProperty("avatar_url", avatarUrl)
        }

        if (embed != null) {
            val embeds = JsonArray()
            embeds.add(embed)
            root.add("embeds", embeds)
        }

        val allowedMentions = JsonObject()
        val parseArray = JsonArray()
        allowedMentions.add("parse", parseArray)
        root.add("allowed_mentions", allowedMentions)

        return gson.toJson(root)
    }

    private fun sendEmbedNotification(
        title: String,
        description: String,
        color: Int,
        avatarUrl: String?
    ) {
        val embed = JsonObject()

        embed.addProperty("title", title.take(256))
        embed.addProperty("description", description.take(4096))
        embed.addProperty("color", color)

        if (avatarUrl != null) {
            val thumbnail = JsonObject()
            thumbnail.addProperty("url", avatarUrl)
            embed.add("thumbnail", thumbnail)
        }

        sendWebhookPayload(buildWebhookJson(embed = embed))
    }

    // ======================================================
    // MINECRAFT -> DISCORD (ТОЛЬКО ГЛОБАЛЬНЫЙ ЧАТ CHATEX)
    // ======================================================

    @EventHandler(
        priority = EventPriority.MONITOR,
        ignoreCancelled = true
    )
    fun onGlobalChat(event: PlayerUsesGlobalChatEvent) {
        val player = event.player

        if (player.hasMetadata("discord_bot_msg")) return
        if (isVanished(player)) return
        if (data["events.chat"] == "false") return

        val playerName = player.name
        val message = event.message
        val avatarUrl = getAvatarUrl(player)

        val json = buildWebhookJson(
            content = message,
            username = playerName,
            avatarUrl = avatarUrl
        )

        sendWebhookPayload(json)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerJoin(event: PlayerJoinEvent) {

        val player = event.player

        if (isVanished(player)) return
        if (data["events.join"] == "false") return

        val avatar = getAvatarUrl(player)

        if (!player.hasPlayedBefore()) {

            val template = data["messages.first-join"]
                ?: "**%player%** впервые зашел на сервер!"

            val description = template.replace("%player%", player.name)

            sendEmbedNotification(
                "✨ Добро пожаловать!",
                description,
                15844367,
                avatar
            )

        } else {

            val template = data["messages.join"]
                ?: "**%player%** зашел на сервер"

            val description = template.replace("%player%", player.name)

            sendEmbedNotification(
                "Вход на сервер",
                description,
                3066993,
                avatar
            )
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerQuit(event: PlayerQuitEvent) {

        val player = event.player

        if (isVanished(player)) return
        if (data["events.quit"] == "false") return

        val avatar = getAvatarUrl(player)

        val template = data["messages.quit"]
            ?: "**%player%** покинул сервер"

        val description = template.replace("%player%", player.name)

        sendEmbedNotification(
            "Выход с сервера",
            description,
            15158332,
            avatar
        )
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerDeath(event: PlayerDeathEvent) {

        val player = event.entity

        if (isVanished(player)) return
        if (data["events.death"] == "false") return

        val avatar = getAvatarUrl(player)

        val deathMessage = event.deathMessage
            ?: "${player.name} умер"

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

        if (data["events.advancement"] == "false") return

        val advancement = event.advancement
        val key = advancement.key.key

        if (key.startsWith("recipes/")) return

        val advName =
            key.substringAfterLast('/')
                .replace('_', ' ')
                .replaceFirstChar { it.uppercase() }

        val avatar = getAvatarUrl(event.player)

        val template = data["messages.advancement"]
            ?: "**%player%** выполнил: `%advancement%`"

        val description = template
            .replace("%player%", event.player.name)
            .replace("%advancement%", advName)

        sendEmbedNotification(
            "🏆 Достижение получено",
            description,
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

        if (botToken.isEmpty() || channelId.isEmpty()) return

        val client = HttpClient.newHttpClient()

        client.newWebSocketBuilder()
            .buildAsync(
                URI.create(
                    "wss://gateway.discord.gg/?v=10&encoding=json"
                ),

                object : WebSocket.Listener {

                    override fun onOpen(webSocket: WebSocket) {

                        this@MiDSChat.webSocket = webSocket

                        logger.info("Discord Gateway подключён")

                        val identify = JsonObject().apply {
                            addProperty("op", 2)
                            add("d", JsonObject().apply {
                                addProperty("token", botToken)
                                addProperty("intents", 33281)
                                add("properties", JsonObject().apply {
                                    addProperty("\$os", "linux")
                                    addProperty("\$browser", "MiDSChat")
                                    addProperty("\$device", "MiDSChat")
                                })
                            })
                        }

                        webSocket.sendText(
                            gson.toJson(identify),
                            true
                        )

                        logger.info("Discord identify отправлен")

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
                        messageBuffer.setLength(0)

                        try {
                            val json = JsonParser.parseString(payload).asJsonObject

                            if (json.has("s") && !json.get("s").isJsonNull) {
                                discordSequence = json.get("s").asInt
                            }

                            val op = json.get("op").asInt

                            when (op) {
                                10 -> {
                                    val interval = json.getAsJsonObject("d").get("heartbeat_interval").asLong
                                    startHeartbeat(interval)
                                }
                                0 -> {
                                    val type = if (json.has("t") && !json.get("t").isJsonNull) {
                                        json.get("t").asString
                                    } else null

                                    if (type == "MESSAGE_CREATE") {
                                        parseAndInjectToChat(payload, channelId)
                                    }
                                }
                                7 -> {
                                    logger.info("Discord запросил переподключение (op 7)")
                                    heartbeatTask?.cancel()
                                    webSocket.sendClose(1000, "Reconnecting")
                                }
                                9 -> {
                                    logger.warning("Discord: невалидная сессия (op 9)")
                                    heartbeatTask?.cancel()
                                    webSocket.sendClose(1000, "Invalid session")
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
                            "Discord закрыт: $statusCode / $reason"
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
                            "Ошибка Discord WS: ${error.message}"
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

                            val heartbeat = JsonObject().apply {
                                addProperty("op", 1)
                                if (discordSequence != null) {
                                    addProperty("d", discordSequence)
                                } else {
                                    add("d", null)
                                }
                            }

                            webSocket?.sendText(
                                gson.toJson(heartbeat),
                                true
                            )

                        } catch (e: Exception) {

                            logger.warning(
                                "Ошибка heartbeat: ${e.message}"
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

            val member = if (dataObj.has("member") && !dataObj.get("member").isJsonNull) {
                dataObj.getAsJsonObject("member")
            } else null

            val displayName = when {
                member != null && member.has("nick") && !member.get("nick").isJsonNull ->
                    member.get("nick").asString
                author.has("global_name") && !author.get("global_name").isJsonNull ->
                    author.get("global_name").asString
                else ->
                    author.get("username").asString
            }

            val content = if (dataObj.has("content") && !dataObj.get("content").isJsonNull) {
                dataObj.get("content").asString
            } else ""

            if (content.isBlank()) return

            var roleName = ""
            if (data["showDiscordRoles"] == "true" && member != null && member.has("roles")) {
                val roles = member.getAsJsonArray("roles")
                if (roles.size() > 0) {
                    val firstRoleId = roles.get(0).asString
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

    // ======================================================
    // ОЧИСТКА ИСТОРИИ DISCORD
    // ======================================================

    private fun purgeOldDiscordMessages(hours: Int) {
        val botToken = data["botToken"] ?: return
        val channelId = data["channelId"] ?: return
        if (botToken.isEmpty() || channelId.isEmpty()) return

        val cutoffTime = System.currentTimeMillis() - (hours * 60L * 60L * 1000L)
        val client = HttpClient.newHttpClient()

        try {
            val req = HttpRequest.newBuilder()
                .uri(URI.create("https://discord.com/api/v10/channels/$channelId/messages?limit=100"))
                .header("Authorization", "Bot $botToken")
                .GET()
                .build()

            val resp = client.send(req, HttpResponse.BodyHandlers.ofString())
            if (resp.statusCode() != 200) {
                logger.warning("Не удалось получить историю сообщений: HTTP ${resp.statusCode()}")
                return
            }

            val messages = JsonParser.parseString(resp.body()).asJsonArray
            var deletedCount = 0

            for (element in messages) {
                val msg = element.asJsonObject
                if (msg.has("author")) {
                    val author = msg.getAsJsonObject("author")
                    if (author.has("bot") && author.get("bot").asBoolean) continue
                }

                val timestampStr = msg.get("timestamp").asString
                val msgTime = Instant.parse(timestampStr).toEpochMilli()

                if (msgTime < cutoffTime) {
                    val msgId = msg.get("id").asString
                    val delReq = HttpRequest.newBuilder()
                        .uri(URI.create("https://discord.com/api/v10/channels/$channelId/messages/$msgId"))
                        .header("Authorization", "Bot $botToken")
                        .DELETE()
                        .build()

                    val delResp = client.send(delReq, HttpResponse.BodyHandlers.discarding())
                    if (delResp.statusCode() == 204) {
                        deletedCount++
                    } else {
                        logger.warning("Не удалось удалить сообщение $msgId: HTTP ${delResp.statusCode()}")
                    }
                    Thread.sleep(500)
                }
            }
            logger.info("Очистка истории Discord завершена, удалено $deletedCount сообщений старше $hours ч.")
        } catch (e: Exception) {
            logger.warning("Ошибка при очистке истории Discord: ${e.message}")
        }
    }
}