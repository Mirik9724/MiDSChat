package net.Mirik9724.MiDSChat

import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import java.lang.reflect.Method
import java.util.UUID
import java.util.logging.Level

/**
 * Полная совместимость с SuperVanish.
 *
 * Почему рефлексия, а не прямой вызов API:
 *  - класс de.myzelyam.api.vanish.VanishAPI лежит внутри jar-а SuperVanish,
 *    и прямая ссылка из нашего кода ломает загрузку MiDSChat,
 *    когда SuperVanish не установлен (NoClassDefFoundError);
 *  - у VanishAPI есть статическое поле PLUGIN, которое выставляет сам SuperVanish,
 *    поэтому вызов API на выключенном плагине даёт NPE.
 *
 * Главная тонкость - идентичность классов. Методы SuperVanish берём не из
 * загруженного отдельно класса, а из runtime-класса реального объекта
 * (состояние скрытости, объект игрока). Иначе вызов падает с
 * "object is not an instance of declaring class": загрузчики классов Bukkit
 * отдают разные копии одного и того же класса.
 *
 * Поддерживаются три источника состояния:
 *  1. SuperVanish.getVanishStateMgr().isVanished(UUID) - основной путь;
 *  2. SuperVanish.getVanishPlayer(Player).isOnlineVanished() - резервный;
 *  3. VanishAPI.isInvisible(Player) - официальный API (если статическое
 *     поле PLUGIN доступно и загружена та же копия класса).
 */
class SuperVanishBridge(private val plugin: Plugin) {

    /** Закешированные методы и плагин, для которого они получены. */
    private class Handlers(
        val owner: Plugin,
        val stateMgr: Method?,
        val getVanishPlayer: Method?,
        val apiIsInvisible: Method?
    )

    @Volatile
    private var handlers: Handlers? = null

    /** Сообщения об ошибках не должны сыпаться на каждый вызов. */
    private val logged = HashSet<String>()

    /** @return true, если игрок скрыт SuperVanish. */
    fun isVanished(player: Player): Boolean {
        val superVanish = findSuperVanish() ?: return false
        if (!superVanish.isEnabled) return false

        val h = handlersFor(superVanish)
        val failures = ArrayList<String>(3)

        // 1. Состояние скрытости SuperVanish.
        if (h.stateMgr != null) {
            try {
                val mgr = h.stateMgr.invoke(superVanish)
                if (mgr != null) {
                    // Метод берём с runtime-класса объекта - идентичность класса гарантирована.
                    val method = mgr.javaClass.getMethod("isVanished", UUID::class.java)
                    return method.invoke(mgr, player.uniqueId) as? Boolean ?: false
                }
                failures.add("VanishStateMgr: состояние недоступно")
            } catch (t: Throwable) {
                failures.add("VanishStateMgr: " + describe(t))
            }
        } else {
            failures.add("VanishStateMgr: метод не найден")
        }

        // 2. Объект игрока SuperVanish.
        if (h.getVanishPlayer != null) {
            try {
                val vanishPlayer = h.getVanishPlayer.invoke(superVanish, player)
                if (vanishPlayer != null) {
                    val method = vanishPlayer.javaClass.getMethod("isOnlineVanished")
                    return method.invoke(vanishPlayer) as? Boolean ?: false
                }
                return false
            } catch (t: Throwable) {
                failures.add("VanishPlayer: " + describe(t))
            }
        } else {
            failures.add("VanishPlayer: метод не найден")
        }

        // 3. Официальный API VanishAPI.isInvisible(Player).
        val api = h.apiIsInvisible
        if (api != null) {
            try {
                return api.invoke(null, player) as? Boolean ?: false
            } catch (t: Throwable) {
                failures.add("API: " + describe(t))
            }
        } else {
            failures.add("API: класс недоступен")
        }

        warnOnce("all", "SuperVanish: не удалось определить скрытость игрока - " + failures.joinToString(" | "))
        return false
    }

    /** SuperVanish установлен и включён? */
    fun isActive(): Boolean = findSuperVanish()?.isEnabled == true

    /**
     * Динамически подписывается на PlayerHideEvent и PlayerShowEvent из SuperVanish,
     * не создавая жёсткой ссылки на его классы в байткоде MiDSChat.
     */
    fun registerVisibilityListeners(onHide: (Player) -> Unit, onShow: (Player) -> Unit) {
        val superVanish = findSuperVanish() ?: return
        if (!superVanish.isEnabled) return

        val loader = superVanish.javaClass.classLoader
        val dummyListener = object : Listener {}

        registerPlayerEvent(
            loader,
            "de.myzelyam.api.vanish.PlayerHideEvent",
            dummyListener,
            onHide
        )
        registerPlayerEvent(
            loader,
            "de.myzelyam.api.vanish.PlayerShowEvent",
            dummyListener,
            onShow
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun registerPlayerEvent(
        loader: ClassLoader,
        className: String,
        listener: Listener,
        handler: (Player) -> Unit
    ) {
        try {
            val rawClass = loader.loadClass(className)
            if (!Event::class.java.isAssignableFrom(rawClass)) {
                warnOnce("event-$className", "Класс $className не является Bukkit Event")
                return
            }
            val eventClass = rawClass as Class<out Event>
            val executor = EventExecutor { _, event ->
                if (!eventClass.isInstance(event)) return@EventExecutor
                val player = event.javaClass.getMethod("getPlayer").invoke(event) as? Player
                    ?: return@EventExecutor
                handler(player)
            }
            server.pluginManager.registerEvent(
                eventClass,
                listener,
                EventPriority.MONITOR,
                executor,
                plugin,
                true
            )
        } catch (t: Throwable) {
            warnOnce("reg-$className", "Не удалось подписаться на $className: " + describe(t))
        }
    }

    /**
     * Диагностика для лога: каким способом определяется скрытость.
     */
    fun describe(): String {
        val superVanish = findSuperVanish() ?: return "SuperVanish: не установлен"
        if (!superVanish.isEnabled) return "SuperVanish: установлен, но выключен"

        val h = handlersFor(superVanish)
        val parts = ArrayList<String>(3)
        parts.add("VanishStateMgr=" + (h.stateMgr != null))
        parts.add("VanishPlayer=" + (h.getVanishPlayer != null))
        parts.add("API=" + (h.apiIsInvisible != null))
        return "SuperVanish ${superVanish.description.version}: " + parts.joinToString(", ")
    }

    /**
     * Ищем плагин по имени и по главному классу:
     * так поддерживаются форки и переименованные сборки SuperVanish.
     */
    private fun findSuperVanish(): Plugin? {
        val plugins = server.pluginManager.plugins

        plugins.firstOrNull { it.name.equals("SuperVanish", ignoreCase = true) }?.let { return it }
        plugins.firstOrNull { it.name.contains("supervanish", ignoreCase = true) }?.let { return it }

        return plugins.firstOrNull {
            it.javaClass.name.startsWith("de.myzelyam.supervanish")
        }
    }

    private val server get() = plugin.server

    private fun handlersFor(superVanish: Plugin): Handlers {
        handlers?.let { if (it.owner === superVanish) return it }

        // Методы экземпляра берём с класса самого плагина - это его собственная копия.
        val stateMgr = try {
            superVanish.javaClass.getMethod("getVanishStateMgr")
        } catch (t: Throwable) {
            null
        }

        val getVanishPlayer = try {
            superVanish.javaClass.getMethod("getVanishPlayer", Player::class.java)
        } catch (t: Throwable) {
            null
        }

        // Статический API берём из classloader-а SuperVanish и проверяем,
        // что статическое поле PLUGIN заполнено - иначе копия класса другая.
        var apiIsInvisible: Method? = null
        try {
            val loader = superVanish.javaClass.classLoader
            val apiClass = loader.loadClass("de.myzelyam.api.vanish.VanishAPI")
            val pluginField = apiClass.getField("PLUGIN")
            if (pluginField.get(null) != null) {
                apiIsInvisible = apiClass.getMethod("isInvisible", Player::class.java)
            }
        } catch (t: Throwable) {
            apiIsInvisible = null
        }

        val resolved = Handlers(
            owner = superVanish,
            stateMgr = stateMgr,
            getVanishPlayer = getVanishPlayer,
            apiIsInvisible = apiIsInvisible
        )

        handlers = resolved
        return resolved
    }

    private fun warnOnce(key: String, message: String) {
        synchronized(logged) {
            if (!logged.add(key)) return
        }
        plugin.logger.log(Level.WARNING, "MiDSChat: " + message)
    }

    private fun describe(t: Throwable): String =
        t.javaClass.simpleName + ": " + (t.cause?.javaClass?.simpleName ?: "-") + " - " + t.message
}
