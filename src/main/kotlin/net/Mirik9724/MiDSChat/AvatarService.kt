package net.Mirik9724.MiDSChat

import net.skinsrestorer.api.PropertyUtils
import net.skinsrestorer.api.SkinsRestorerProvider
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Аватарки игроков.
 *
 * SkinsRestorer ходит к Mojang по сети, поэтому раньше каждый вход/выход/смерть/сообщение
 * в чате дёргал сеть НА ОСНОВНОМ ПОТОКЕ. Здесь резолв уходит в отдельный поток,
 * а на основном потоке отдаётся кэш (или дефолтная картинка, если резолв ещё не завершён).
 */
class AvatarService(
    private val plugin: Plugin,
    private val config: PluginConfig
) {

    private data class Entry(val url: String, val loadedAt: Long)

    private val cache = ConcurrentHashMap<UUID, Entry>()
    private val inFlight = ConcurrentHashMap.newKeySet<UUID>()

    private val resolver = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiDSChat-Avatars").apply { isDaemon = true }
    }

    /** Вызывается на основном потоке — только чтение кэша, без сети. */
    fun avatarUrl(player: Player): String {
        val uuid = player.uniqueId
        val now = System.currentTimeMillis()

        val cached = cache[uuid]
        if (cached != null && now - cached.loadedAt < config.avatarTtlMs) {
            return cached.url
        }

        requestResolve(uuid, player.name)
        return cached?.url ?: buildUrl("MHF_Steve", player.name, uuid)
    }

    private fun requestResolve(uuid: UUID, name: String) {
        if (!inFlight.add(uuid)) return

        resolver.execute {
            try {
                cache[uuid] = Entry(resolve(uuid, name), System.currentTimeMillis())
            } catch (t: Throwable) {
                plugin.logger.warning("Не удалось получить аватар $name: ${t.message}")
            } finally {
                inFlight.remove(uuid)
            }
        }
    }

    private fun resolve(uuid: UUID, name: String): String {
        var textureId = "MHF_Steve"

        if (plugin.server.pluginManager.isPluginEnabled("SkinsRestorer")) {
            try {
                val api = SkinsRestorerProvider.get()
                api.playerStorage.getSkinForPlayer(uuid, name).ifPresent { property ->
                    val textureUrl = PropertyUtils.getSkinTextureUrl(property)
                    if (textureUrl.isNotEmpty()) {
                        textureId = textureUrl.substringAfterLast('/')
                    }
                }
            } catch (_: Throwable) {
                // SkinsRestorer не установлен / API изменился — остаётся дефолтная аватарка
            }
        }

        return buildUrl(textureId, name, uuid)
    }

    private fun buildUrl(textureId: String, name: String, uuid: UUID?): String =
        config.skinFormat
            .replace("%texture%", textureId)
            .replace("%texture_id%", textureId)
            .replace("%player%", name)
            .replace("%uuid%", uuid?.toString() ?: "")
}
