package de.jeter.chatex.api.events;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Compile-only заглушка API ChatEx.
 *
 * ChatEx — платный плагин, его jar не распространяется и не лежит в этом репозитории.
 * Эта заглушка используется ТОЛЬКО на этапе компиляции (scope = compileOnly) и
 * в итоговый jar не попадает. На сервере настоящий класс предоставляет сам ChatEx.
 *
 * Если рядом появится libs/ChatEx.jar — сборка автоматически переключится на него
 * (см. build.gradle.kts), и заглушка использоваться не будет.
 */
public class PlayerUsesGlobalChatEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final String message;

    public PlayerUsesGlobalChatEvent(Player player, String message) {
        this.player = player;
        this.message = message;
    }

    public Player getPlayer() {
        return player;
    }

    public String getMessage() {
        return message;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
