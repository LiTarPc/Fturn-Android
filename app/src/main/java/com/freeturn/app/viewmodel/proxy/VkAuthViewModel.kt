package com.freeturn.app.viewmodel.proxy

import android.webkit.CookieManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.freeturn.app.data.AppPreferences
import com.freeturn.app.data.VkSessionStore
import com.freeturn.app.domain.proxy.LocalProxyManager
import com.freeturn.app.domain.proxy.ProxyServiceState
import com.freeturn.app.domain.proxy.VkAccountProfile
import com.freeturn.app.domain.proxy.VkSessionVerifier
import com.freeturn.app.domain.proxy.VkVerifyResult
import com.freeturn.app.domain.proxy.hasAuthorizedVkCookie
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class VkAuthError { NotAuthorized, Network, InvalidFormat }

data class VkAuthUiState(
    val sessionActive: Boolean = false,
    val profile: VkAccountProfile = VkAccountProfile(),
    val sheetOpen: Boolean = false,
    val webViewOpen: Boolean = false,
    val webViewRequestId: Long = 0L,
    val expiredNotice: Boolean = false,
    val startProxyOnSuccess: Boolean = false,
    val manualDialogOpen: Boolean = false,
    val busy: Boolean = false,
    val authError: VkAuthError? = null,
)

/**
 * Вход в учётную запись VK для FTcore (CLI-ядро с -vk-cookies-file).
 *
 * Сессия хранится в файле [VkSessionStore]; ядро читает его при старте и само
 * обновляет ротированные куки. Проактивный вход открывается до запуска ядра
 * (LocalProxyManager/CoreProcessController выставляют vkAuthRequest), реактивный -
 * когда ядро сообщило VK_SESSION_EXPIRED и остановилось.
 */
class VkAuthViewModel(
    private val prefs: AppPreferences,
    private val store: VkSessionStore,
    private val verifier: VkSessionVerifier,
    private val proxyManager: LocalProxyManager,
) : ViewModel() {

    private val _state = MutableStateFlow(VkAuthUiState())
    val state: StateFlow<VkAuthUiState> = _state.asStateFlow()

    private var verifyJob: Job? = null
    private var handledRequestId = 0L

    init {
        viewModelScope.launch {
            prefs.vkAccountProfileFlow.collect { profile ->
                _state.update { it.copy(profile = profile) }
            }
        }
        viewModelScope.launch {
            val active = withContext(Dispatchers.IO) { store.hasAuthorizedSession() }
            _state.update { it.copy(sessionActive = active) }
        }
        viewModelScope.launch {
            ProxyServiceState.vkAuthRequest.collect { request ->
                if (request == null || request.id == handledRequestId) return@collect
                handledRequestId = request.id
                verifyJob?.cancel()
                verifyJob = null
                _state.update {
                    it.copy(
                        sheetOpen = false,
                        manualDialogOpen = false,
                        webViewOpen = true,
                        webViewRequestId = request.id,
                        expiredNotice = request.expired,
                        startProxyOnSuccess = request.resumeProxy,
                        busy = false,
                        authError = null,
                    )
                }
            }
        }
    }

    fun openAccountSheet() {
        _state.update { it.copy(sheetOpen = true, authError = null) }
        viewModelScope.launch { syncSessionAndProfile() }
    }

    fun dismissAccountSheet() {
        _state.update { it.copy(sheetOpen = false) }
    }

    /**
     * Проверяет сохранённую сессию при открытии шита: гостевые куки без remixsid
     * отбрасываются; если имя профиля ещё не загружено - валидирует куки через
     * web_token и подгружает имя.
     */
    private suspend fun syncSessionAndProfile() {
        val session = withContext(Dispatchers.IO) { store.load() }
        if (session == null || !hasAuthorizedVkCookie(session.cookies)) {
            if (session != null) withContext(Dispatchers.IO) { store.clear() }
            if (_state.value.profile.hasProfile) {
                verifier.clearCachedAvatar()
                prefs.clearVkAccountProfile()
            }
            _state.update { it.copy(sessionActive = false) }
            return
        }
        _state.update { it.copy(sessionActive = true) }
        if (_state.value.profile.hasProfile) return
        when (val res = verifier.verify(session.cookies, session.userAgent)) {
            is VkVerifyResult.Verified -> {
                if (res.cookies != session.cookies) {
                    withContext(Dispatchers.IO) { store.save(res.cookies, res.userAgent) }
                }
                prefs.setVkAccountProfile(res.profile)
            }
            VkVerifyResult.Rejected -> {
                withContext(Dispatchers.IO) { store.clear() }
                verifier.clearCachedAvatar()
                prefs.clearVkAccountProfile()
                _state.update { it.copy(sessionActive = false) }
            }
            is VkVerifyResult.NetworkError -> Unit
        }
    }

    fun openWebLogin(startProxyOnSuccess: Boolean = false) {
        verifyJob?.cancel()
        verifyJob = null
        _state.update {
            it.copy(
                sheetOpen = false,
                manualDialogOpen = false,
                webViewOpen = true,
                webViewRequestId = System.currentTimeMillis(),
                expiredNotice = false,
                startProxyOnSuccess = startProxyOnSuccess,
                busy = false,
                authError = null,
            )
        }
    }

    fun dismissWebLogin() {
        verifyJob?.cancel()
        verifyJob = null
        ProxyServiceState.setVkAuthRequest(null)
        _state.update {
            it.copy(webViewOpen = false, expiredNotice = false, startProxyOnSuccess = false, busy = false, authError = null)
        }
    }

    fun openManualCookies() {
        verifyJob?.cancel()
        verifyJob = null
        _state.update {
            it.copy(sheetOpen = false, webViewOpen = false, manualDialogOpen = true, busy = false, authError = null)
        }
    }

    fun dismissManualCookies() {
        verifyJob?.cancel()
        verifyJob = null
        ProxyServiceState.setVkAuthRequest(null)
        _state.update {
            it.copy(manualDialogOpen = false, expiredNotice = false, startProxyOnSuccess = false, busy = false, authError = null)
        }
    }

    fun clearInputError() {
        _state.update { it.copy(authError = null) }
    }

    /**
     * Верифицирует куки через login.vk.ru/?act=web_token, получает имя профиля и
     * только после подтверждения сохраняет сессию для ядра.
     *
     * [manual] == false - фоновая автопроверка из WebView: при отказе не показываем
     * ошибку, давая пользователю спокойно завершить вход.
     */
    fun submitSession(cookies: String, userAgent: String = "", manual: Boolean = true) {
        if (_state.value.busy) return
        val parsed = VkSessionVerifier.parseSessionInput(cookies, userAgent)
        if (parsed == null) {
            if (manual) _state.update { it.copy(authError = VkAuthError.InvalidFormat) }
            return
        }
        _state.update { it.copy(busy = true, authError = null) }
        verifyJob?.cancel()
        verifyJob = viewModelScope.launch {
            val preferPhysical = ProxyServiceState.tunnelActive.value
            when (val res = verifier.verify(cookies, userAgent, preferPhysicalNetwork = preferPhysical)) {
                is VkVerifyResult.Verified -> {
                    val saved = withContext(Dispatchers.IO) { store.save(res.cookies, res.userAgent) }
                    if (saved) {
                        prefs.setVkAccountProfile(res.profile)
                        val shouldStart = _state.value.startProxyOnSuccess
                        ProxyServiceState.setVkAuthRequest(null)
                        _state.update {
                            it.copy(
                                sessionActive = true,
                                profile = res.profile,
                                sheetOpen = false,
                                webViewOpen = false,
                                manualDialogOpen = false,
                                expiredNotice = false,
                                startProxyOnSuccess = false,
                                busy = false,
                                authError = null,
                            )
                        }
                        if (shouldStart) {
                            val cfg = prefs.clientConfigFlow.first()
                            proxyManager.startProxy(cfg)
                        }
                    } else {
                        _state.update {
                            it.copy(busy = false, authError = if (manual) VkAuthError.InvalidFormat else null)
                        }
                    }
                }
                VkVerifyResult.Rejected -> {
                    _state.update {
                        it.copy(busy = false, authError = if (manual) VkAuthError.NotAuthorized else null)
                    }
                }
                is VkVerifyResult.NetworkError -> {
                    _state.update {
                        it.copy(busy = false, authError = if (manual) VkAuthError.Network else null)
                    }
                }
            }
        }
    }

    fun clearSession() {
        if (_state.value.busy) return
        verifyJob?.cancel()
        verifyJob = null
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                store.clear()
                runCatching {
                    CookieManager.getInstance().removeAllCookies(null)
                    CookieManager.getInstance().flush()
                }
            }
            verifier.clearCachedAvatar()
            prefs.clearVkAccountProfile()
            ProxyServiceState.setVkAuthRequest(null)
            _state.update {
                it.copy(busy = false, sessionActive = false, profile = VkAccountProfile(), expiredNotice = false)
            }
        }
    }
}
