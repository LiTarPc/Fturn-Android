package com.freeturn.app.domain

sealed class SshConnectionState {
    object Disconnected : SshConnectionState()
    object Connecting : SshConnectionState()
    data class Connected(val ip: String) : SshConnectionState()
    data class Error(val message: String) : SshConnectionState()
}

sealed class ServerState {
    object Unknown : ServerState()
    object Checking : ServerState()
    data class Known(
        val installed: Boolean,
        val running: Boolean,
        val tcpMode: Boolean? = null,
        val obfProfile: String? = null,
        val version: String? = null
    ) : ServerState()
    data class Working(val action: String) : ServerState()
    data class Error(val message: String) : ServerState()
}

sealed class ProxyState {
    object Idle : ProxyState()
    object Starting : ProxyState()
    data class Connecting(val active: Int, val total: Int) : ProxyState()
    data class Running(val active: Int, val total: Int) : ProxyState()
    data class Error(val message: String) : ProxyState()
    data class CaptchaRequired(val url: String, val sessionId: Long = 0L) : ProxyState()
}

sealed class StartupResult {
    data object Success : StartupResult()
    data class Failed(val message: String) : StartupResult()
}

// sessionId пересоздаёт WebView, когда ядро повторно выдаёт тот же URL.
data class CaptchaSession(val url: String, val sessionId: Long)

/**
 * Запрос входа в учётную запись VK для FTcore.
 * [expired] - сессия истекла во время работы ядра; [resumeProxy] - после
 * успешного входа перезапустить прокси с сохранённым конфигом.
 */
data class VkAuthRequest(val id: Long, val expired: Boolean, val resumeProxy: Boolean)

/**
 * Статистика подключений ядра.
 * [active] - живые каналы.
 * [total] - целевое число каналов (0 = неизвестно).
 */
data class ConnectionStats(val active: Int, val total: Int) {
    companion object {
        val IDLE = ConnectionStats(0, 0)
    }
}

/**
 * Снимок переданного трафика и текущей скорости.
 * Накапливается непрерывно на протяжении всей сессии прокси в фоновом сервисе.
 */
data class TrafficSnapshot(
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val downSpeed: Long = 0L,
    val upSpeed: Long = 0L
) {
    companion object {
        val ZERO = TrafficSnapshot()
    }
}


sealed class UpdateState {
    object Idle : UpdateState()
    object Checking : UpdateState()
    data class Available(val version: String) : UpdateState()
    object NoUpdate : UpdateState()
    data class Downloading(val progress: Int, val viaVpn: Boolean = false) : UpdateState()
    object Verifying : UpdateState()
    object InstallPermissionRequired : UpdateState()
    object ReadyToInstall : UpdateState()
    data class Error(val message: String) : UpdateState()
}
