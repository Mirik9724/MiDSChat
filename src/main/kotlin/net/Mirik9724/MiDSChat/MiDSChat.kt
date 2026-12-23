package net.Mirik9724.MiDSChat

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import net.Mirik9724.api.copyFileFromJar
import net.Mirik9724.api.isAvailableNewVersion
import net.Mirik9724.api.loadYmlFile
import net.Mirik9724.api.tryCreatePath
import net.Mirik9724.api.updateYmlFromJar
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerAdvancementDoneEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.java.JavaPlugin
import java.io.File

const val conf = "config.yml"

/**
 * MiDSChat — мост Minecraft <-> Discord на базе JDA и OkHttp.
 */
class MiDSChat : JavaPlugin(), Listener, DiscordMessageListener {

    private val gson = Gson()

    private lateinit var config: PluginConfig
    private lateinit var webhooks: WebhookSender
    private lateinit var avatars: AvatarService
    private lateinit var discord: DiscordService

    private lateinit var superVanish: SuperVanishBridge

    override fun onEnable() {
        tryCreatePath(File("plugins/MiDSChat"))

        copyFileFromJar(conf, "plugins/MiDSChat", this.javaClass.classLoader)

        stripBom(File("plugins/MiDSChat/$conf"))

        runCatching {
            updateYmlFromJar(
                conf,
                "plugins/MiDSChat/$conf",
                this.javaClass.classLoader
            )
        }.onFailure {
            logger.warning("Не удалось обновить config.yml из jar: ${it.message}")
        }

        val raw = runCatching { loadYmlFile("plugins/MiDSChat/$conf") }
            .getOrElse { emptyMap() }
        config = PluginConfig(raw)

        webhooks = WebhookSender(this, config)
        avatars = AvatarService(this, config)
        discord = DiscordService(this, config, this)
        superVanish = SuperVanishBridge(this)

        server.pluginManager.registerEvents(this, this)
        registerChatExBridge()
        superVanish.registerVisibilityListeners(
            onHide = { player -> if (config.events.quit) sendQuitNotification(player) },
            onShow = { player -> if (config.events.join) sendJoinNotification(player, checkVanishAfterResolve = false) }
        )

        discord.start()
        startBackgroundServices()

        webhooks.enqueue(buildWebhookJson(content = "🟢 Сервер запущен"))

        logger.info(
            "Плагин включён. ChatEx: ${isPluginEnabled("ChatEx")}, " +
                "SuperVanish: ${superVanish.isActive()}, " +
                "SkinsRestorer: ${isPluginEnabled("SkinsRestorer")}"
        )
        logger.info(superVanish.describe())
    }

    override fun onDisable() {
        if (::discord.isInitialized) {
            discord.stop()
        }

        if (::webhooks.isInitialized) {
            webhooks.enqueueFinal(buildWebhookJson(content = "🔴 Сервер остановлен"))
            webhooks.shutdown(flush = true)
        }

        logger.info("Плагин выключен")
    }

    private fun stripBom(file: File) {
        if (!file.exists()) return
        try {
            val bytes = file.readBytes()
            if (bytes.size >= 3 &&
                bytes[0] == 0xEF.toByte() &&
                bytes[1] == 0xBB.toByte() &&
                bytes[2] == 0xBF.toByte()
            ) {
                file.writeBytes(bytes.copyOfRange(3, bytes.size))
                logger.info("Убран BOM из config.yml")
            }
        } catch (e: Exception) {
            logger.warning("Не удалось проверить BOM в config.yml: ${e.message}")
        }
    }

    private fun startBackgroundServices() {
        if (config.checkUpdates) {
            server.scheduler.runTaskAsynchronously(this, Runnable {
                runCatching { isAvailableNewVersion("https://raw.githubusercontent.com", description.version) }
                    .onSuccess { available -> if (available) logger.info("Доступна новая версия") }
                    .onFailure { error ->
                        if (error is java.net.UnknownHostException || error.message?.contains("UnknownHostException") == true) {
                            logger.info("Проверка обновлений пропущена (нет подключения к интернету)")
                        } else {
                            logger.warning("Проверка обновлений не удалась: ${error.message}")
                        }
                    }
            })
        }

        if (config.purgeHistoryHours > 0) {
            server.scheduler.runTaskLaterAsynchronously(this, Runnable {
                discord.purgeOldMessages(config.purgeHistoryHours)
            }, 200L)
        }
    }

    private fun registerChatExBridge() {
        if (!isPluginEnabled("ChatEx")) {
            logger.info("ChatEx не найден — трансляция глобального чата отключена")
            return
        }

        try {
            Class.forName("de.jeter.chatex.api.events.PlayerUsesGlobalChatEvent")
            server.pluginManager.registerEvents(ChatExBridge(this), this)
            logger.info("ChatEx подключён — трансляция глобального чата включена")
        } catch (t: Throwable) {
            logger.warning("ChatEx установлен, но его API недоступен: ${t.message}")
        }
    }

    private fun isPluginEnabled(name: String): Boolean =
        server.pluginManager.isPluginEnabled(name)

    internal fun isVanished(player: Player): Boolean = superVanish.isVanished(player)

    internal fun handleChat(player: Player, message: String) {
        if (!config.events.chat) return
        if (player.hasMetadata("discord_bot_msg")) return
        if (isVanished(player)) return

        webhooks.enqueue(
            buildWebhookJson(
                content = message,
                username = player.name,
                avatarUrl = avatars.avatarUrl(player)
            )
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerJoin(event: PlayerJoinEvent) {
        if (!config.events.join) return

        val player = event.player
        if (isVanished(player)) return

        sendJoinNotification(player, checkVanishAfterResolve = true)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerQuit(event: PlayerQuitEvent) {
        if (!config.events.quit) return

        val player = event.player
        if (isVanished(player)) return

        sendQuitNotification(player)
    }

    private fun sendJoinNotification(player: Player, checkVanishAfterResolve: Boolean) {
        val firstJoin = !player.hasPlayedBefore()
        val template = if (firstJoin) config.messages.firstJoin else config.messages.join
        val description = template.replace("%player%", player.name)
        val title = if (firstJoin) "✨ Добро пожаловать!" else "Вход на сервер"
        val color = if (firstJoin) 15844367 else 3066993

        avatars.invalidate(player.uniqueId)

        avatars.avatarUrlAsync(player).thenAccept { avatarUrl ->
            if (!isEnabled) return@thenAccept
            server.scheduler.runTask(this, Runnable {
                if (!player.isOnline) return@Runnable
                if (checkVanishAfterResolve && isVanished(player)) return@Runnable
                sendEmbedNotification(title, description, color, avatarUrl)
            })
        }
    }

    private fun sendQuitNotification(player: Player) {
        val description = config.messages.quit.replace("%player%", player.name)

        sendEmbedNotification(
            "Выход с сервера",
            description,
            15158332,
            avatars.avatarUrl(player)
        )
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerDeath(event: PlayerDeathEvent) {
        if (!config.events.death) return

        val player = event.entity
        if (isVanished(player)) return

        sendEmbedNotification(
            "☠️ Смерть",
            event.deathMessage ?: "${player.name} умер",
            10038562,
            avatars.avatarUrl(player)
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerAdvancement(event: PlayerAdvancementDoneEvent) {
        if (!config.events.advancement) return

        val key = event.advancement.key.key
        if (key.startsWith("recipes/")) return

        val advancementName = key.substringAfterLast('/')
            .replace('_', ' ')
            .replaceFirstChar { it.uppercase() }

        val description = config.messages.advancement
            .replace("%player%", event.player.name)
            .replace("%advancement%", advancementName)

        sendEmbedNotification(
            "🏆 Достижение получено",
            description,
            10181046,
            avatars.avatarUrl(event.player)
        )
    }

    override fun onDiscordMessage(displayName: String, content: String, roleName: String) {
        val prefix = config.discordPrefix
        val message = "$prefix $roleName§f${sanitize(displayName)}§8: §7${sanitize(content)}"

        server.scheduler.runTask(this, Runnable {
            for (player in server.onlinePlayers) {
                if (!isVanished(player)) {
                    player.sendMessage(message)
                }
            }
            server.consoleSender.sendMessage(message)
        })
    }

    private fun sanitize(text: String): String = text.replace("§", "")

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
        allowedMentions.add("parse", JsonArray())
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

        webhooks.enqueue(buildWebhookJson(embed = embed))
    }
}
