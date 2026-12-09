package com.freeturn.app.viewmodel.share

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeturn.app.data.AppPreferences
import com.freeturn.app.data.config.ClientConfig
import com.freeturn.app.data.config.ObfProfile
import com.freeturn.app.data.server.Server
import com.freeturn.app.data.server.ServerOpts
import com.freeturn.app.data.config.SshConfig
import com.freeturn.app.data.config.TunnelTransport
import com.freeturn.app.data.relay.RelayPoolClient
import com.freeturn.app.data.relay.applyRelayPool
import com.freeturn.app.data.share.FreeturnLink
import com.freeturn.app.domain.share.LinkImportBus
import com.freeturn.app.data.HapticUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ImportUiState(
    val link: FreeturnLink? = null,
    val serverName: String = "",
    val vkLink: String = "",
    val duplicateAddress: Boolean = false,
    val duplicateConf: Boolean = false,
    val parseError: Boolean = false,
    val parseErrorMessage: String = "",
    val saving: Boolean = false,
    val saveError: Boolean = false,
    val saved: Boolean = false
) {
    /** Remains visible while typing when the imported profile did not include a call link. */
    val needsCallLink: Boolean get() = link != null && link.links.isBlank()

    val canConfirm: Boolean
        get() = link != null && !saving && !saved && vkLink.isNotBlank()
}

class ImportViewModel(
    private val prefs: AppPreferences,
    bus: LinkImportBus,
    context: Context
) : ViewModel() {

    private val appContext = context.applicationContext

    private val _uiState = MutableStateFlow(ImportUiState())
    val uiState: StateFlow<ImportUiState> = _uiState.asStateFlow()

    val privacyMode: StateFlow<Boolean> = prefs.privacyModeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    val nerdMode: StateFlow<Boolean> = prefs.nerdModeFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    init {
        viewModelScope.launch {
            bus.links.collect(::offer)
        }
    }

    private suspend fun offer(raw: String) {
        if (_uiState.value.saving) return
        FreeturnLink.parse(raw).fold(
            onSuccess = { link ->
                val servers = prefs.serversSnapshot.first().list
                val normalizedConf = link.wgConf.trim()
                _uiState.value = ImportUiState(
                    link = link,
                    serverName = link.name.ifBlank { link.peer.substringBefore(':') },
                    vkLink = link.links,
                    duplicateAddress = servers.any {
                        it.client.serverAddress.equals(link.peer, ignoreCase = true)
                    },
                    duplicateConf = normalizedConf.isNotEmpty() && servers.any {
                        it.client.wireGuardConfig.trim() == normalizedConf
                    }
                )
            },
            onFailure = {
                HapticUtil.perform(appContext, HapticUtil.Pattern.ERROR)
                _uiState.value = ImportUiState(parseError = true, parseErrorMessage = it.message.orEmpty())
            }
        )
    }

    fun setServerName(name: String) = _uiState.update { it.copy(serverName = name) }

    fun setVkLink(value: String) = _uiState.update { it.copy(vkLink = value) }

    fun confirm(fallbackName: String) {
        val st = _uiState.value
        val link = st.link ?: return
        if (!st.canConfirm) return
        _uiState.update { it.copy(saving = true, saveError = false) }
        viewModelScope.launch {
            try {
                val server = buildServer(link, st, fallbackName)
                prefs.addServer(server, activate = true)
                // WorkSpace по умолчанию: сразу подтягиваем пул по client ID и
                // переключаем профиль, чтобы юзеру не пришлось вставлять ссылки вручную.
                applyRelayPoolToActive(server.client.clientId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                HapticUtil.perform(appContext, HapticUtil.Pattern.ERROR)
                _uiState.update { it.copy(saving = false, saveError = true) }
                return@launch
            }
            HapticUtil.perform(appContext, HapticUtil.Pattern.SUCCESS)
            _uiState.update { it.copy(saving = false, saved = true) }
        }
    }

    /**
     * Подтягивает пул ссылок с ft-fins и дополняет активный профиль резервной
     * ссылкой / переключает старый VK-ключ на WorkSpace. Ошибка сети не фатальна:
     * профиль останется с тем, что записано в ключе.
     */
    private fun applyRelayPoolToActive(clientId: String) {
        val cid = clientId.trim()
        if (cid.isEmpty()) return
        viewModelScope.launch {
            val pool = withContext(Dispatchers.IO) { RelayPoolClient.fetch(cid) } ?: return@launch
            prefs.updateActiveServer { server ->
                val updated = server.client.applyRelayPool(pool)
                if (updated == server.client) server else server.copy(client = updated)
            }
        }
    }

    fun dismiss() {
        if (_uiState.value.saving) return
        _uiState.value = ImportUiState()
    }

    private fun buildServer(link: FreeturnLink, st: ImportUiState, fallbackName: String): Server {
        val wgConf = link.wgConf.trim()
        return Server(
            name = st.serverName.trim().ifBlank { fallbackName },
            ssh = SshConfig(),
            client = ClientConfig(
                serverAddress = link.peer,
                vkLink = st.vkLink.trim(),
                provider = if (link.provider == com.freeturn.app.data.config.Provider.WORKSPACE)
                    com.freeturn.app.data.config.Provider.VK else link.provider,
                tcpForward = link.mode == "tcp" || link.sbUri.isNotBlank(),
                bond = link.bond,
                useUdp = link.transport == "udp",
                threads = link.n.takeIf { it > 0 } ?: ClientConfig.DEFAULT_THREADS,
                streamsPerCred = link.streamsPerCred.takeIf { it > 0 }
                    ?: ClientConfig.DEFAULT_STREAMS_PER_CRED,
                rawMtu = link.rawMtu,
                rawUplink = link.rawUplink,
                bypassRulesEnabled = !link.rawVpn,
                tunnelTransport = if (link.rawVpn) TunnelTransport.RAW else if (link.sbUri.isNotBlank()) TunnelTransport.VLESS
                else if (wgConf.isNotEmpty()) TunnelTransport.WIREGUARD
                else TunnelTransport.NONE,
                vlessUri = link.sbUri,
                localPort = link.listen.ifBlank { ClientConfig.DEFAULT_LOCAL_PORT },
                wireGuardConfig = wgConf,
                clientId = link.clientId.trim()
                // Источник не закрепляем при импорте: withCallLink ниже выведет его
                // по типу ссылки (WorkSpace-ключ → WS; VK-ссылка → пусто, решит пул).
            ).withCallLink(st.vkLink),
            opts = ServerOpts(
                obfProfile = link.obfProfile.ifBlank { ObfProfile.NONE },
                obfKey = link.obfKey
            )
        )
    }
}
