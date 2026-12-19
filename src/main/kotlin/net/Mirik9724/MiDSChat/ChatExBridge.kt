package net.Mirik9724.MiDSChat

import de.jeter.chatex.api.events.PlayerUsesGlobalChatEvent
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener

/**
 * Мост глобального чата ChatEx.
 *
 * Вынесен отдельным классом, чтобы основной класс плагина не тянул API ChatEx:
 * при отсутствии ChatEx этот класс просто не загружается, и плагин продолжает работать.
 */
class ChatExBridge(private val plugin: MiDSChat) : Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onGlobalChat(event: PlayerUsesGlobalChatEvent) {
        plugin.handleChat(event.player, event.message)
    }
}
