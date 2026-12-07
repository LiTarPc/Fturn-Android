package com.freeturn.app.data

import com.freeturn.app.data.config.ClientConfig
import com.freeturn.app.data.config.DnsMode
import com.freeturn.app.data.config.ObfProfile
import com.freeturn.app.data.config.Provider
import com.freeturn.app.data.server.ServerOpts

object
CoreArgs {

    fun client(
        cfg: ClientConfig,
        srv: ServerOpts,
        carrierDns: String? = null,
        ownClientId: String? = null,
        vkCookiesFile: String? = null,
    ): List<String> = buildList {
        val effectiveProvider = if (cfg.usesWorkspace) Provider.WORKSPACE else cfg.provider
        add("-peer"); add(cfg.serverAddress)
        add("-provider"); add(effectiveProvider)
        if (effectiveProvider == Provider.VK || effectiveProvider == Provider.WORKSPACE) {
            add("-links"); add(cfg.vkLink)
        }
        add("-listen"); add(cfg.localPort)
        if (cfg.threads > 0) { add("-n"); add(cfg.threads.toString()) }
        if (cfg.streamsPerCred > 0 && cfg.streamsPerCred != ClientConfig.DEFAULT_STREAMS_PER_CRED) {
            add("-streams-per-cred"); add(cfg.streamsPerCred.toString())
        }
        if (cfg.coreTcpForward) { add("-mode"); add("tcp") }
        add("-transport"); add(if (cfg.useUdp) "udp" else "tcp")
        if (srv.obfEnabled && ObfProfile.isValidKey(srv.obfKey)) {
            add("-obf-profile"); add(srv.obfProfile)
            add("-obf-key"); add(srv.obfKey)
        }
        // Вход в учётную запись VK заменил captcha: ядро получает веб-сессию файлом.
        // WorkSpace использует гостевой вход, сессия VK ему не нужна.
        if (effectiveProvider == Provider.VK && vkCookiesFile != null) {
            add("-vk-cookies-file"); add(vkCookiesFile)
        }
        if (effectiveProvider == Provider.VK) { add("-platform"); add("mobile") }
        if (cfg.debugMode) add("-debug")
        val manualDns = DnsList.normalize(cfg.customDns)
        when {
            manualDns.isNotBlank() -> { add("-dns-servers"); add(manualDns) }
            cfg.useCarrierDns -> {
                carrierDns?.takeIf { it.isNotBlank() }?.let { add("-dns-servers"); add(it) }
            }
        }
        if (cfg.dnsMode == DnsMode.PLAIN || cfg.dnsMode == DnsMode.DOH) {
            add("-dns-mode"); add(cfg.dnsMode)
        }
        if (cfg.magicSwitch) {
            cfg.magicTurn.trim().takeIf { it.isNotEmpty() }?.let { add("-turn"); add(it) }
        }
        val clientId = cfg.clientId.ifBlank { ownClientId.orEmpty() }
        if (clientId.isNotBlank()) { add("-client-id"); add(clientId) }
    }

    // Секреты: лог виден на экране и шарится пользователем.
    private val SENSITIVE_FLAGS = setOf("-obf-key", "-link", "-links", "-client-id")

    fun redactForLog(args: List<String>, privacy: Boolean): String = buildString {
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            if (isNotEmpty()) append(' ')
            append(arg)
            if (privacy && arg in SENSITIVE_FLAGS && i + 1 < args.size) {
                append(' ').append("••••••")
                i += 2
            } else {
                i++
            }
        }
    }
}
