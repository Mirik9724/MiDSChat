package net.Mirik9724.MiDSChat

import net.skinsrestorer.api.PropertyUtils
import net.skinsrestorer.api.SkinsRestorerProvider
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class AvatarService(
    private val plugin: Plugin,
    private val config: PluginConfig
) {

    private val cache = ConcurrentHashMap<UUID, CachedAvatar>()
    private val inFlight = ConcurrentHashMap.newKeySet<UUID>()
    private val pending = ConcurrentHashMap<UUID, CompletableFuture<String>>()

    private val resolver = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiDSChat-Avatars").apply { isDaemon = true }
    }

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

    fun avatarUrlAsync(player: Player): CompletableFuture<String> {
        val uuid = player.uniqueId
        val name = player.name
        val now = System.currentTimeMillis()

        val cached = cache[uuid]
        if (cached != null && now - cached.loadedAt < config.avatarTtlMs) {
            return CompletableFuture.completedFuture(cached.url)
        }

        return pending.computeIfAbsent(uuid) { key ->
            val future = CompletableFuture<String>()

            resolver.execute {
                try {
                    val url = resolve(uuid, name)
                    cache[key] = CachedAvatar(url, System.currentTimeMillis())
                    future.complete(url)
                } catch (t: Throwable) {
                    plugin.logger.warning("Не удалось получить аватар $name: ${t.message}")
                    future.complete(buildUrl("MHF_Steve", name, key))
                } finally {
                    pending.remove(key)
                }
            }

            future
        }
    }

    fun invalidate(uuid: UUID) {
        cache.remove(uuid)
    }

    private fun requestResolve(uuid: UUID, name: String) {
        if (!inFlight.add(uuid)) return

        resolver.execute {
            try {
                cache[uuid] = CachedAvatar(resolve(uuid, name), System.currentTimeMillis())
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

data class CachedAvatar(val url: String, val loadedAt: Long)
