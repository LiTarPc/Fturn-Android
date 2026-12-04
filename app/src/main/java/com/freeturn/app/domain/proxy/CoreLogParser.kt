package com.freeturn.app.domain.proxy

sealed interface CoreLogEvent {
    data class CaptchaUrl(val url: String) : CoreLogEvent
    data object CaptchaResolved : CoreLogEvent
    data class StreamEstablished(val streamId: Int? = null) : CoreLogEvent
    data class StreamClosed(val streamId: Int? = null) : CoreLogEvent
    data class TcpTotal(val total: Int) : CoreLogEvent
    data class TcpActive(val active: Int) : CoreLogEvent
    data class FatalStartup(val line: String) : CoreLogEvent
    data class TrafficTotals(val txBytes: Long, val rxBytes: Long) : CoreLogEvent
    data object QuotaError : CoreLogEvent
    data object DnsFallbackToDoh : CoreLogEvent
    // VK 02.12.2026 закрыл анонимный вход в звонки: ядро шлёт маркер (sync.Once),
    // без аккаунта подключиться нельзя — терминально.
    data object VkAnonDisabled : CoreLogEvent
    // Аккаунт-режим: токен VK недействителен, нужен повторный вход. Ядро ретраит
    // быстро (auth-ошибка) и перечитает файл токена; reason уже scrubbed на Go.
    data class VkAuthRequired(val reason: String) : CoreLogEvent
}

object CoreLogParser {

    // Жесткая привязка к формату капчи (старое и новое ядро).
    private val CAPTCHA_URL_REGEX =
        Regex("""(?:manually open this URL|Open this URL in your browser):\s*(https?://\S+)""")

    // Поддержка как старого формата/дебага (Established DTLS connection), так и нового формата инфо (TURN allocation up)
    private val STREAM_ESTABLISHED_REGEX =
        Regex("""\[STREAM (\d+)\] (?:Established DTLS connection|TURN allocation up)""")
    private val STREAM_CLOSED_REGEX =
        Regex("""\[STREAM (\d+)\] (?:Closed DTLS connection|TURN allocation released)""")
    private val TCP_ACTIVE_REGEX =
        Regex("""\[session \d+\] (?:connected|disconnected) \(active: (\d+)\)""")
    private val TCP_TOTAL_REGEX =
        Regex("""TCP mode: waiting for sessions to connect \(total: (\d+)\)""")
    private val TRAFFIC_TOTALS_REGEX =
        Regex("""\[TRAFFIC\]\s+tx=(\d+)\s+rx=(\d+)""")

    fun parse(line: String): List<CoreLogEvent> {
        // Маркеры ядра — одна строка, одно событие: не матчим их текстом
        // по прочим правилам (reason мог бы случайно поймать "quota" и т.п.).
        if (line.startsWith("VK_ANON_DISABLED|")) return listOf(CoreLogEvent.VkAnonDisabled)
        if (line.startsWith("VK_AUTH_REQUIRED|")) {
            return listOf(CoreLogEvent.VkAuthRequired(line.substringAfter("VK_AUTH_REQUIRED|").trim()))
        }

        val events = mutableListOf<CoreLogEvent>()

        TRAFFIC_TOTALS_REGEX.find(line)?.let { match ->
            val tx = match.groupValues[1].toLongOrNull()
            val rx = match.groupValues[2].toLongOrNull()
            if (tx != null && rx != null) {
                events += CoreLogEvent.TrafficTotals(txBytes = tx, rxBytes = rx)
            }
        }

        Regex("""RAW stream (\d+) ready:""").find(line)?.let {
            events += CoreLogEvent.StreamEstablished(it.groupValues[1].toInt())
        }
        Regex("""RAW stream (\d+) closed""").find(line)?.let {
            events += CoreLogEvent.StreamClosed(it.groupValues[1].toInt())
        }
        CAPTCHA_URL_REGEX.find(line)?.let {
            events += CoreLogEvent.CaptchaUrl(it.groupValues[1])
        }

        if (line.contains("[VK Auth] Failed") ||
            line.contains("[VK Auth] Success") ||
            line.contains("[Captcha] Got token from browser") ||
            (line.contains("[Captcha]") && line.contains("failed"))
        ) {
            events += CoreLogEvent.CaptchaResolved
        }

        STREAM_ESTABLISHED_REGEX.find(line)?.let {
            events += CoreLogEvent.StreamEstablished(it.groupValues[1].toIntOrNull())
        }
        STREAM_CLOSED_REGEX.find(line)?.let {
            events += CoreLogEvent.StreamClosed(it.groupValues[1].toIntOrNull())
        }
        TCP_TOTAL_REGEX.find(line)?.let {
            events += CoreLogEvent.TcpTotal(it.groupValues[1].toInt())
        }
        TCP_ACTIVE_REGEX.find(line)?.let {
            events += CoreLogEvent.TcpActive(it.groupValues[1].toInt())
        }

        // Фатальный старт: не матчим "rate limit" (часть retry-цикла), ищем финальный отказ.
        val lower = line.lowercase()
        if (lower.startsWith("panic:") ||
            lower.startsWith("fatal error:") ||
            lower.contains("all vk credentials failed") ||
            lower.contains("fatal_captcha")
        ) {
            events += CoreLogEvent.FatalStartup(line)
        }

        if (lower.contains("quota")) events += CoreLogEvent.QuotaError

        if (line.contains("[DNS] UDP/53 unreachable; sticky-switching to DoH")) {
            events += CoreLogEvent.DnsFallbackToDoh
        }
        return events
    }
}

class CoreConnectionTracker(
    private val udpTotal: Int,
    tcpMode: Boolean
) {
    private var isTcp = tcpMode
    // Храним активные stream ID в Set для защиты от задвоения при дебаге (TURN up + DTLS established)
    private val activeStreams = mutableSetOf<Int>()
    private var anonymousUdpActive = 0
    private var tcpActive = 0
    private var tcpTotal = 0

    val active: Int get() = if (isTcp) tcpActive else (activeStreams.size + anonymousUdpActive)
    val total: Int get() = if (isTcp) tcpTotal else udpTotal

    val hasConnection: Boolean get() = active > 0

    fun apply(event: CoreLogEvent): Boolean = when (event) {
        is CoreLogEvent.StreamEstablished -> {
            isTcp = false
            if (event.streamId != null) {
                activeStreams.add(event.streamId)
            } else {
                anonymousUdpActive += 1
            }
            true
        }
        is CoreLogEvent.StreamClosed -> {
            if (event.streamId != null) {
                activeStreams.remove(event.streamId)
            } else {
                if (anonymousUdpActive > 0) anonymousUdpActive -= 1
            }
            true
        }
        is CoreLogEvent.TcpTotal -> {
            tcpTotal = event.total
            isTcp = true
            true
        }
        is CoreLogEvent.TcpActive -> {
            tcpActive = event.active
            isTcp = true
            true
        }
        else -> false
    }
}
