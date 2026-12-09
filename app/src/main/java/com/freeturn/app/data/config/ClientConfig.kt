package com.freeturn.app.data.config

import java.net.URI

/** Гостевая ссылка звонка VK WorkSpace (VK Teams): вход без аккаунта VK. */
internal fun isWorkspaceCallLink(link: String): Boolean = runCatching {
    val uri = URI(link.trim())
    uri.scheme == "https" && uri.host.equals("calls.myteam.mail.ru", ignoreCase = true)
}.getOrDefault(false)

/** Обычная ссылка звонка VK: нужна, чтобы отличать её от WorkSpace при вставке. */
internal fun isVkCallLink(link: String): Boolean = runCatching {
    val uri = URI(link.trim())
    val host = uri.host ?: return@runCatching false
    uri.scheme == "https" &&
        listOf("vk.com", "vk.ru", "vk.me").any { host.equals(it, true) || host.endsWith(".$it", true) } &&
        uri.path.orEmpty().contains("join")
}.getOrDefault(false)

data class ClientConfig(
    val serverAddress: String = "",
    val vkLink: String = "",
    val provider: String = Provider.VK,
    val threads: Int = DEFAULT_THREADS,
    val streamsPerCred: Int = DEFAULT_STREAMS_PER_CRED,
    val useUdp: Boolean = false,
    /** Legacy: вход в VK заменил ручную капчу FTcore. Поле хранится только для совместимости ссылок/бэкапов. */
    val manualCaptcha: Boolean = false,
    val localPort: String = DEFAULT_LOCAL_PORT,
    val isRawMode: Boolean = false,
    val rawCommand: String = "",
    val tcpForward: Boolean = false,
    val bond: Boolean = false,
    val debugMode: Boolean = false,
    val useCarrierDns: Boolean = true,
    val dnsMode: String = DnsMode.AUTO,
    val customDns: String = "",
    val syncServerSwitches: Boolean = true,
    val magicSwitch: Boolean = false,
    val magicTurn: String = "",
    val tunnelTransport: String = TunnelTransport.NONE,
    val wireGuardConfig: String = "",
    val vlessUri: String = "",
    val rawAddress: String = "10.77.0.2/24",
    val rawMtu: Int = 1280,
    val rawUplink: String = "tcp-flow",
    val bypassRulesEnabled: Boolean = true,
    val bypassRuleSets: List<BypassRuleSet> = BypassRuleSet.defaults(),
    val wireGuardTunnelName: String = TunnelTransport.DEFAULT_TUNNEL_NAME,
    val splitTunnelMode: String = SplitTunnelMode.EXCLUDE,
    /**
     * Package-имена для include/exclude (разделители: запятая/пробел/перенос строки).
     * Пустой в exclude-режиме = дефолтный список рос-сервисов (см. [splitTunnelSelection]).
     */
    val splitTunnelApps: String = "",
    val splitTunnelUseDefaults: Boolean = true,
    val logsEnabled: Boolean = true,
    val clientId: String = "",
    // Пустое в старых профилях: источник определяется по сохранённой ссылке.
    val relaySource: String = "",
    // Вторая ссылка (VK или WorkSpace), чтобы переключение не теряло обе.
    val otherRelayLink: String = ""
) {
    val usesWorkspace: Boolean
        get() = provider == Provider.VK && workspaceSelected

    private val workspaceSelected: Boolean
        get() = relaySource == RelaySource.WORKSPACE ||
            (relaySource.isBlank() && isWorkspaceCallLink(vkLink))

    /** Веб-сессия VK нужна только для обычных звонков VK, не для WorkSpace. */
    val requiresVkAccount: Boolean
        get() = provider == Provider.VK && !usesWorkspace

    fun selectWorkspace(selected: Boolean): ClientConfig {
        val source = if (selected) RelaySource.WORKSPACE else RelaySource.VK
        return if (selected == workspaceSelected) copy(relaySource = source)
        else copy(relaySource = source, vkLink = otherRelayLink, otherRelayLink = vkLink)
    }

    fun withCallLink(link: String): ClientConfig {
        val trimmed = link.trim()
        // Неполный ввод не должен переключать источник и терять вторую ссылку.
        return when {
            trimmed.isBlank() -> copy(vkLink = "")
            isWorkspaceCallLink(trimmed) -> selectWorkspace(true).copy(vkLink = trimmed)
            // Ссылка VK из ключа — не явный выбор пользователя: в легаси-профиле
            // relaySource остаётся пустым, чтобы пул мог переключить на WorkSpace.
            // Уход с уже выбранного WorkSpace — явный возврат к VK (swap сохранит WS).
            isVkCallLink(trimmed) ->
                if (workspaceSelected) selectWorkspace(false).copy(vkLink = trimmed)
                else copy(vkLink = trimmed)
            else -> copy(vkLink = trimmed)
        }
    }

    val coreTcpForward: Boolean
        get() = when (tunnelTransport) {
            TunnelTransport.VLESS -> true
            TunnelTransport.WIREGUARD, TunnelTransport.RAW -> false
            else -> tcpForward
        }

    val vlessActive: Boolean
        get() = tunnelTransport == TunnelTransport.VLESS && vlessUri.isNotBlank()
    val vpnActive: Boolean
        get() = wireGuardActive || vlessActive || rawVpnActive
    val rawVpnActive: Boolean
        get() = tunnelTransport == TunnelTransport.RAW
    val wireGuardActive: Boolean
        get() = tunnelTransport == TunnelTransport.WIREGUARD && wireGuardConfig.isNotBlank()

    companion object {
        const val DEFAULT_LOCAL_PORT = "127.0.0.1:9000"
        const val DEFAULT_THREADS = 12
        const val DEFAULT_STREAMS_PER_CRED = 12
        // Не настройка, а константа транспорта: WG идёт поверх TURN (STUN-обёртка +
        // UDP + IP), дефолтные 1420 фрагментируются. 1280 - минимум IPv6, живёт везде.
        // Серверная сторона держит то же значение (control.sh, WG_MTU).
        const val WG_MTU = 1280
    }
}
