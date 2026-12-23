package net.Mirik9724.MiDSChat

import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.JDABuilder
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.events.message.MessageReceivedEvent
import net.dv8tion.jda.api.hooks.ListenerAdapter
import net.dv8tion.jda.api.requests.GatewayIntent
import net.dv8tion.jda.api.utils.cache.CacheFlag
import okhttp3.OkHttpClient
import org.bukkit.plugin.Plugin
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.logging.Level

interface DiscordMessageListener {
    fun onDiscordMessage(displayName: String, content: String, roleName: String)
}

class DiscordService(
    private val plugin: Plugin,
    private val config: PluginConfig,
    private val listener: DiscordMessageListener
) {
    private var jda: JDA? = null

    fun start() {
        if (config.botToken.isEmpty() || config.channelId.isEmpty()) {
            plugin.logger.warning("botToken/channelId не заданы — Discord Gateway отключён")
            return
        }
        if (config.looksLikePlaceholder(config.botToken) || config.looksLikePlaceholder(config.channelId)) {
            plugin.logger.warning("botToken/channelId похожи на шаблон — Discord Gateway отключён")
            return
        }

        try {
            val httpClient = OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()

            jda = JDABuilder.createDefault(config.botToken)
                .setHttpClient(httpClient)
                .enableIntents(
                    GatewayIntent.GUILD_MESSAGES,
                    GatewayIntent.MESSAGE_CONTENT,
                    GatewayIntent.GUILD_MEMBERS
                )
                .disableCache(CacheFlag.ACTIVITY, CacheFlag.VOICE_STATE, CacheFlag.EMOJI, CacheFlag.STICKER, CacheFlag.CLIENT_STATUS)
                .addEventListeners(BotListener())
                .build()

            plugin.logger.info("Discord JDA клиент инициализируется...")
        } catch (e: Exception) {
            plugin.logger.log(Level.SEVERE, "Не удалось запустить Discord JDA: ${e.message}", e)
        }
    }

    fun stop() {
        try {
            jda?.shutdown()
            jda?.awaitShutdown(Duration.ofSeconds(3))
        } catch (_: Exception) {
        }
        jda = null
        plugin.logger.info("Discord JDA клиент остановлен")
    }

    fun purgeOldMessages(hours: Int) {
        val client = jda ?: return
        val channelId = config.channelId
        if (channelId.isEmpty()) return

        CompletableFuture.runAsync {
            try {
                val channel = client.getTextChannelById(channelId) ?: run {
                    plugin.logger.warning("Очистка истории: текстовый канал $channelId не найден через JDA")
                    return@runAsync
                }

                val cutoff = System.currentTimeMillis() - hours * 60L * 60L * 1000L
                val twoWeeksAgoThreshold = OffsetDateTime.now().minusDays(14).plusMinutes(5)
                
                var deletedCount = 0
                val history = channel.iterableHistory
                val bulkQueue = ArrayList<Message>()
                val singleQueue = ArrayList<Message>()

                for (message in history) {
                    if (!plugin.isEnabled) break
                    val time = message.timeCreated.toInstant().toEpochMilli()
                    if (time >= cutoff) continue

                    if (!config.purgeIncludeBotMessages && (message.isWebhookMessage || message.author.isBot)) {
                        continue
                    }

                    val timeCreated = message.timeCreated
                    if (timeCreated.isAfter(twoWeeksAgoThreshold)) {
                        // Новее 14 дней -> bulk delete
                        bulkQueue.add(message)
                        if (bulkQueue.size >= 100) {
                            try {
                                channel.purgeMessages(bulkQueue)
                                deletedCount += bulkQueue.size
                                bulkQueue.clear()
                                Thread.sleep(1000)
                            } catch (e: Exception) {
                                plugin.logger.warning("Ошибка bulk-delete при очистке истории: ${e.message}")
                                for (msg in bulkQueue) {
                                    runCatching {
                                        msg.delete().complete()
                                        deletedCount++
                                        Thread.sleep(250)
                                    }
                                }
                                bulkQueue.clear()
                            }
                        }
                    } else {
                        // Старше 14 дней -> поштучно
                        singleQueue.add(message)
                        if (singleQueue.size >= 10) {
                            for (msg in singleQueue) {
                                runCatching {
                                    msg.delete().complete()
                                    deletedCount++
                                    Thread.sleep(300)
                                }
                            }
                            singleQueue.clear()
                        }
                    }

                    if (deletedCount >= 2000) break
                }

                // Сброс остатков bulk-очереди
                if (bulkQueue.isNotEmpty()) {
                    try {
                        if (bulkQueue.size == 1) {
                            bulkQueue[0].delete().complete()
                            deletedCount++
                        } else {
                            channel.purgeMessages(bulkQueue)
                            deletedCount += bulkQueue.size
                        }
                    } catch (e: Exception) {
                        for (msg in bulkQueue) {
                            runCatching {
                                msg.delete().complete()
                                deletedCount++
                                Thread.sleep(250)
                            }
                        }
                    }
                    bulkQueue.clear()
                }

                // Сброс остатков single-очереди
                if (singleQueue.isNotEmpty()) {
                    for (msg in singleQueue) {
                        runCatching {
                            msg.delete().complete()
                            deletedCount++
                            Thread.sleep(300)
                        }
                    }
                    singleQueue.clear()
                }

                plugin.logger.info("Очистка истории Discord завершена: удалено сообщений: $deletedCount старше $hours ч.")
            } catch (e: Exception) {
                plugin.logger.warning("Ошибка при очистке истории Discord через JDA: ${e.message}")
            }
        }
    }

    private inner class BotListener : ListenerAdapter() {
        override fun onMessageReceived(event: MessageReceivedEvent) {
            if (event.channel.id != config.channelId) return
            if (event.isWebhookMessage) return
            if (event.author.isBot) return

            val member = event.member
            val displayName = member?.effectiveName ?: event.author.effectiveName
            val content = event.message.contentDisplay
            if (content.isBlank()) return

            var roleName = ""
            if (config.showDiscordRoles && member != null) {
                val role = member.roles.firstOrNull { it.name != "@everyone" }
                if (role != null) {
                    roleName = "§d[${sanitize(role.name)}] "
                }
            }

            listener.onDiscordMessage(displayName, content, roleName)
        }
    }

    private fun sanitize(text: String): String = text.replace("§", "")
}
