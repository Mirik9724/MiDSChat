package net.Mirik9724.MiDSChat

/**
 * Типизированная обёртка над плоским Map<String, String>, который отдаёт MiRSAPI.
 * Все флаги читаются толерантно (true/false/yes/on/1), чтобы не падать из-за формата YAML.
 */
class PluginConfig(raw: Map<String, String>) {

    private val raw: Map<String, String> = raw

    val checkUpdates: Boolean = bool("checkUpdates", true)
    val botToken: String = raw["botToken"]?.trim().orEmpty()
    val webhookUrl: String = raw["webhookUrl"]?.trim().orEmpty()
    val channelId: String = raw["channelId"]?.trim().orEmpty()

    val skinFormat: String = raw["skinFormat"]?.trim().orEmpty()
        .ifEmpty { "https://mc-heads.net/avatar/%texture%/64.png" }

    val showDiscordRoles: Boolean = bool("showDiscordRoles", true)
    val discordPrefix: String = raw["discordPrefix"]?.takeIf { it.isNotEmpty() } ?: "§9[Discord]"
    val purgeHistoryHours: Int = int("purge-history-hours", 0)

    /** Таймаут одного запроса к Discord API при очистке истории (секунды). */
    val purgeTimeoutSeconds: Int = int("purge-timeout-seconds", 10).coerceIn(5, 30)

    /** Максимальная длительность одной очистки истории (секунды). */
    val purgeMaxSeconds: Int = int("purge-max-seconds", 60).coerceIn(10, 600)

    /** Минимальный интервал между отправками в webhook (Discord: ~5 запросов / 5 секунд). */
    val webhookIntervalMs: Long = long("webhook-interval-ms", 1000L).coerceIn(200L, 10_000L)

    /** Максимальный размер очереди исходящих webhook-сообщений. */
    val webhookQueueSize: Int = int("webhook-queue-size", 1000).coerceAtLeast(16)

    /** Как долго кэшировать аватар игрока. */
    val avatarTtlMs: Long = long("avatar-ttl-ms", 600_000L).coerceAtLeast(60_000L)

    /** Сколько раз пробовать переподключиться к Discord Gateway. */
    val reconnectMaxAttempts: Int = int("reconnect-max-attempts", 10).coerceAtLeast(1)

    /**
     * Удалять ли при очистке сообщения ботов и вебхуков.
     *
     * Discord не даёт массово удалить сообщения старше двух недель - такие идут по одному.
     */
    val purgeIncludeBotMessages: Boolean = bool("purge-include-bot-messages", true)

    /** Сколько ID отправлять одним запросом bulk-delete (Discord: от 2 до 100). */
    val purgeBatchSize: Int = int("purge-batch-size", 100).coerceIn(2, 100)

    /** Как часто повторять очистку в минутах (0 - только при старте сервера). */
    val purgeIntervalMinutes: Int = int("purge-interval-minutes", 0).coerceIn(0, 1440)

    val events = Events(
        chat = bool("events.chat", true),
        join = bool("events.join", true),
        quit = bool("events.quit", true),
        death = bool("events.death", true),
        advancement = bool("events.advancement", true)
    )

    val messages = Messages(
        join = raw["messages.join"]?.takeIf { it.isNotEmpty() } ?: "**%player%** зашел на сервер",
        firstJoin = raw["messages.first-join"]?.takeIf { it.isNotEmpty() } ?: "**%player%** впервые зашел на сервер!",
        quit = raw["messages.quit"]?.takeIf { it.isNotEmpty() } ?: "**%player%** покинул сервер",
        advancement = raw["messages.advancement"]?.takeIf { it.isNotEmpty() } ?: "**%player%** выполнил: `%advancement%`"
    )

    /** ID собственного webhook-а (берётся из URL), чтобы не удалять собственные сообщения. */
    val webhookId: String? = run {
        val marker = "/api/webhooks/"
        val index = webhookUrl.indexOf(marker)
        if (index < 0) {
            null
        } else {
            webhookUrl.substring(index + marker.length).substringBefore('/').takeIf { it.isNotEmpty() }
        }
    }

    /**
     * Токен собственного webhook-а.
     *
     * Нужен, чтобы удалять сообщения, отправленные нашим же вебхуком -
     * такие сообщения Discord не отдаёт на массовое удаление по ID канала.
     */
    val webhookToken: String? = run {
        val marker = "/api/webhooks/"
        val index = webhookUrl.indexOf(marker)
        if (index < 0) {
            null
        } else {
            val rest = webhookUrl.substring(index + marker.length)
            val idPart = rest.substringBefore('/')
            val tokenPart = rest.substringAfter('/', "")
            if (idPart.isEmpty() || tokenPart.isEmpty()) null else tokenPart
        }
    }

    fun bool(key: String, default: Boolean): Boolean = when (raw[key]?.trim()?.lowercase()) {
        null, "" -> default
        "true", "yes", "on", "1" -> true
        "false", "no", "off", "0" -> false
        else -> default
    }

    fun int(key: String, default: Int): Int = raw[key]?.trim()?.toIntOrNull() ?: default

    fun long(key: String, default: Long): Long = raw[key]?.trim()?.toLongOrNull() ?: default

    /** Значение из стандартного config.yml-заглушки — с такими данными подключаться бессмысленно. */
    fun looksLikePlaceholder(value: String): Boolean =
        value.isEmpty() || value.contains("...") || value.contains("xxx") || value.contains("CHANGE_ME")

    data class Events(
        val chat: Boolean,
        val join: Boolean,
        val quit: Boolean,
        val death: Boolean,
        val advancement: Boolean
    )

    data class Messages(
        val join: String,
        val firstJoin: String,
        val quit: String,
        val advancement: String
    )
}
