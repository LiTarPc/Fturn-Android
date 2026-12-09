package com.freeturn.app.domain.proxy

import com.freeturn.app.data.AppPreferences
import com.freeturn.app.data.config.ClientConfig
import com.freeturn.app.data.config.Provider
import com.freeturn.app.data.config.RelaySource
import com.freeturn.app.data.relay.RelayPoolClient
import com.freeturn.app.data.relay.applyRelayPool
import com.freeturn.app.domain.ConnectionStats
import com.freeturn.app.domain.ProxyState
import com.freeturn.app.domain.StartupResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Управляет жизненным циклом прокси-сервиса (Koin `single`, Application scope).
 */
class LocalProxyManager(
    private val launcher: ProxyServiceLauncher,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Main + SupervisorJob()),
    private val vkSessions: com.freeturn.app.data.VkSessionStore? = null,
    private val prefs: AppPreferences? = null,
) {

    private val _proxyState = MutableStateFlow<ProxyState>(ProxyState.Idle)
    val proxyState: StateFlow<ProxyState> = _proxyState.asStateFlow()

    private var resetJob: kotlinx.coroutines.Job? = null
    // Invalidates startup waiters when the user stops or begins another attempt.
    private val commandVersion = MutableStateFlow(0L)

    init {
        scope.launch { observeProxyLifecycle() }
        scope.launch { observeProxyServiceStatus() }
        scope.launch { observeConnectionStats() }
        scope.launch { observeCaptchaEvents() }
        syncInitialState()
    }

    private suspend fun observeProxyLifecycle() {
        ProxyServiceState.proxyFailed.collect {
            setErrorWithAutoReset("Прокси упал $MAX_PROXY_RESTARTS раз - проверьте настройки")
        }
    }

    private suspend fun observeCaptchaEvents() {
        ProxyServiceState.captchaSession.collect { session ->
            if (session != null) {
                _proxyState.value = ProxyState.CaptchaRequired(session.url, session.sessionId)
            } else if (_proxyState.value is ProxyState.CaptchaRequired) {
                val s = ProxyServiceState.connectionStats.value
                _proxyState.value = if (s.active > 0 && ProxyServiceState.startupResult.value is StartupResult.Success) {
                    ProxyState.Running(s.active, s.total)
                } else {
                    ProxyState.Connecting(s.active, s.total)
                }
            }
        }
    }

    private suspend fun observeProxyServiceStatus() {
        ProxyServiceState.isRunning.collect { running ->
            val current = _proxyState.value
            if (running) {
                if (current !is ProxyState.Running &&
                    current !is ProxyState.Connecting &&
                    current !is ProxyState.Starting) {
                    _proxyState.value = ProxyState.Starting
                }
            } else {
                if (current is ProxyState.Running ||
                    current is ProxyState.Connecting ||
                    current is ProxyState.Starting ||
                    current is ProxyState.CaptchaRequired) {
                    _proxyState.value = ProxyState.Idle
                }
            }
        }
    }

    /**
     * Переводит UI в Connecting/Running по числу активных каналов.
     * Приоритет у Captcha и Error.
     */
    private suspend fun observeConnectionStats() {
        combine(ProxyServiceState.connectionStats, ProxyServiceState.startupResult) { stats, startup ->
            stats to startup
        }.collect { (stats, startup) ->
            val current = _proxyState.value
            if (current is ProxyState.Error || current is ProxyState.CaptchaRequired) return@collect
            if (!ProxyServiceState.isRunning.value) return@collect

            val next: ProxyState = if (stats.active > 0 && startup is StartupResult.Success) {
                ProxyState.Running(stats.active, stats.total)
            } else {
                ProxyState.Connecting(stats.active, stats.total)
            }

            if (current is ProxyState.Starting && stats.active == 0) return@collect
            _proxyState.value = next
        }
    }

    private fun syncInitialState() {
        if (ProxyServiceState.isRunning.value) {
            val s = ProxyServiceState.connectionStats.value
            _proxyState.value = if (s.active > 0 && ProxyServiceState.startupResult.value is StartupResult.Success) {
                ProxyState.Running(s.active, s.total)
            } else {
                ProxyState.Connecting(s.active, s.total)
            }
        }
    }

    /**
     * Подтягивает пул ссылок с ft-fins и дополняет профиль.
     * Сеть недоступна / сервер молчит — работаем с тем, что есть в ключе.
     */
    private suspend fun refreshRelayLinks(cfg: ClientConfig): ClientConfig {
        val prefs = this.prefs ?: return cfg
        if (cfg.isRawMode || cfg.vlessActive || cfg.provider != Provider.VK) return cfg
        if (cfg.clientId.isBlank()) return cfg
        // Явный выбор VK защищаем только если рядом лежит резервная ссылка
        // (настоящее переключение всегда её оставляет). VK-закрепление без
        // резерва — артефакт импорта старого ключа, его можно переключить.
        if (cfg.relaySource == RelaySource.VK && cfg.otherRelayLink.isNotBlank()) return cfg
        if (cfg.usesWorkspace && cfg.otherRelayLink.isNotBlank()) return cfg
        val pool = withContext(Dispatchers.IO) { RelayPoolClient.fetch(cfg.clientId) } ?: return cfg
        val updated = cfg.applyRelayPool(pool)
        if (updated == cfg) return cfg
        prefs.updateActiveServer { it.copy(client = updated) }
        return updated
    }

    suspend fun startProxy(initialCfg: ClientConfig) {
        var cfg = initialCfg
        if (cfg.tunnelTransport != com.freeturn.app.data.config.TunnelTransport.NONE) {
            val validation = runCatching {
                if (cfg.rawVpnActive) com.freeturn.app.data.config.RawVpnConfig.validate(cfg)
                else com.freeturn.app.data.config.SingBoxConfig.fromClient(cfg)
            }
            if (validation.isFailure) {
                setErrorWithAutoReset(validation.exceptionOrNull()?.message ?: "Некорректный VPN")
                return
            }
        }
        if (ProxyServiceState.isRunning.value) return
        if (_proxyState.value is ProxyState.Error) _proxyState.value = ProxyState.Idle

        if (!cfg.isRawMode && (cfg.serverAddress.isBlank() || cfg.vkLink.isBlank())) {
            setErrorWithAutoReset("Не заполнены настройки клиента")
            return
        }
        if (cfg.isRawMode && cfg.rawCommand.isBlank()) {
            setErrorWithAutoReset("Не задана raw-команда")
            return
        }

        // Старый ключ с VK-ссылкой может получить WorkSpace-ссылку из пула ft-fins
        // по client ID; новый WorkSpace-ключ — резервную VK-ссылку. Ошибки сети не фатальны.
        cfg = refreshRelayLinks(cfg)

        // FTcore требует веб-сессию VK до старта: без кук ядро сразу завершится.
        // Показываем вход, после успешной авторизации VkAuthViewModel повторит startProxy.
        // WorkSpace использует гостевой вход и сессии VK не требует.
        if (vkSessions != null && !cfg.isRawMode && !cfg.rawVpnActive && cfg.requiresVkAccount) {
            val hasSession = kotlinx.coroutines.withContext(Dispatchers.IO) { vkSessions.hasAuthorizedSession() }
            if (!hasSession) {
                ProxyServiceState.setVkAuthRequest(
                    com.freeturn.app.domain.VkAuthRequest(System.currentTimeMillis(), expired = false, resumeProxy = true)
                )
                _proxyState.value = ProxyState.Idle
                return
            }
        }

        val startVersion = commandVersion.value + 1
        commandVersion.value = startVersion
        _proxyState.value = ProxyState.Starting
        val previousStopped = ProxyServiceState.awaitTeardown()
        if (commandVersion.value != startVersion) return
        if (!previousStopped) {
            setErrorWithAutoReset("Предыдущее VPN-подключение ещё останавливается. Повторите подключение позже")
            return
        }
        if (ProxyServiceState.isRunning.value) return

        ProxyServiceState.clearLogs()
        // A fresh explicit attempt also clears a previous integration failure in custom/non-VK modes.
        ProxyServiceState.setCaptchaUi(com.freeturn.app.domain.captcha.CaptchaUiState())
        ProxyServiceState.setStartupResult(null)
        ProxyServiceState.setConnectionStats(ConnectionStats.IDLE)
        ProxyServiceState.clearConnectedSince()
        ProxyServiceState.resetTraffic()

        try {
            launcher.start()
        } catch (e: Exception) {
            setErrorWithAutoReset(e.message ?: "Не удалось запустить сервис")
            return
        }

        val result = withTimeoutOrNull(5 * 60_000L) {
            var everRunning = false
            combine(
                ProxyServiceState.startupResult,
                ProxyServiceState.isRunning,
                commandVersion
            ) { sr, running, version -> Triple(sr, running, version) }
                .first { (sr, running, version) ->
                    if (running) everRunning = true
                    version != startVersion || sr != null || (everRunning && !running)
                }
                .first
        }

        if (commandVersion.value != startVersion || _proxyState.value is ProxyState.Error) return

        when (result) {
            null -> {
                // The service owns an explicit manual challenge/user wait; a startup timeout must
                // not discard its state or recreate authorization every five minutes.
                if (ProxyServiceState.isRunning.value && ProxyServiceState.captchaUi.value.awaitsUser) return
                stopProxy()
                setErrorWithAutoReset("Прокси не запустился")
            }
            is StartupResult.Failed -> {
                stopProxy()
                setErrorWithAutoReset(result.message)
            }
            is StartupResult.Success -> {
                val s = ProxyServiceState.connectionStats.value
                _proxyState.value = if (s.active > 0 && ProxyServiceState.startupResult.value is StartupResult.Success) {
                    ProxyState.Running(s.active, s.total)
                } else {
                    ProxyState.Connecting(s.active, s.total)
                }
            }
        }
    }

    /** Ждёт фактического доламывания сервиса: `stopService` асинхронен, см. `teardownComplete`. */
    suspend fun stopProxy() {
        commandVersion.value += 1
        launcher.stop()
        _proxyState.value = ProxyState.Idle
        withTimeoutOrNull(10_000) {
            ProxyServiceState.isRunning.first { !it }
            ProxyServiceState.teardownComplete.first { it }
        }
    }

    fun dismissCaptcha() {
        ProxyServiceState.setCaptchaSession(null)
        if (_proxyState.value is ProxyState.CaptchaRequired) {
            val s = ProxyServiceState.connectionStats.value
            _proxyState.value = if (s.active > 0 && ProxyServiceState.startupResult.value is StartupResult.Success) {
                ProxyState.Running(s.active, s.total)
            } else {
                ProxyState.Connecting(s.active, s.total)
            }
        }
    }

    fun setErrorWithAutoReset(message: String) {
        resetJob?.cancel()
        _proxyState.value = ProxyState.Error(message)
        resetJob = scope.launch {
            delay(4_000)
            if (_proxyState.value is ProxyState.Error) _proxyState.value = ProxyState.Idle
        }
    }

    fun clearState() {
        _proxyState.value = ProxyState.Idle
    }
}
