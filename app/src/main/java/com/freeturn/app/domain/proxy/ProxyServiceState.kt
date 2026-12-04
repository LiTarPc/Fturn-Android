package com.freeturn.app.domain.proxy

import com.freeturn.app.domain.CaptchaSession
import com.freeturn.app.domain.ConnectionStats
import com.freeturn.app.domain.StartupResult
import com.freeturn.app.domain.TrafficSnapshot
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong

/**
 * Централизованное состояние прокси-сервиса.
 * Публичный API - только read-only Flow, мутация через явные методы.
 */
object ProxyServiceState {

    private const val MAX_LOG_LINES = 200

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val logSeq = AtomicLong(0)

    private val _logsEnabled = MutableStateFlow(true)

    private val _proxyFailed = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val proxyFailed: SharedFlow<Unit> = _proxyFailed.asSharedFlow()

    private val _startupResult = MutableStateFlow<StartupResult?>(null)
    val startupResult: StateFlow<StartupResult?> = _startupResult.asStateFlow()

    private val _captchaSession = MutableStateFlow<CaptchaSession?>(null)
    val captchaSession: StateFlow<CaptchaSession?> = _captchaSession.asStateFlow()

    private val _captchaUi = MutableStateFlow(com.freeturn.app.domain.captcha.CaptchaUiState())
    val captchaUi: StateFlow<com.freeturn.app.domain.captcha.CaptchaUiState> = _captchaUi.asStateFlow()

    private val _vkAuthUi = MutableStateFlow(com.freeturn.app.domain.vk.VkAuthUiState())
    val vkAuthUi: StateFlow<com.freeturn.app.domain.vk.VkAuthUiState> = _vkAuthUi.asStateFlow()

    private val _connectionStats = MutableStateFlow(ConnectionStats.IDLE)
    val connectionStats: StateFlow<ConnectionStats> = _connectionStats.asStateFlow()

    private val _trafficSnapshot = MutableStateFlow(TrafficSnapshot.ZERO)
    val trafficSnapshot: StateFlow<TrafficSnapshot> = _trafficSnapshot.asStateFlow()

    private val trafficAccumulator = TrafficAccumulator()

    /** WG поднят поверх прокси: UI и нотификация говорят про туннель, а не про прокси. */
    private val _tunnelActive = MutableStateFlow(false)
    val tunnelActive: StateFlow<Boolean> = _tunnelActive.asStateFlow()

    /**
     * Момент первого подключения (SystemClock.elapsedRealtime()).
     * При watchdog-рестарте не сбрасывается.
     */
    private val _connectedSince = MutableStateFlow<Long?>(null)
    val connectedSince: StateFlow<Long?> = _connectedSince.asStateFlow()

    /**
     * Сервис доломан до конца, включая остановку WG в фоновом потоке. `isRunning` гаснет
     * раньше - в начале `onDestroy`, - поэтому ждать надо именно этот флаг: иначе поздние
     * строки WG попадут в уже очищенный лог, а отложенный рестарт поднимет ядро с конфигом,
     * который к тому моменту успели подменить (restore бэкапа).
     */
    private var teardownsInFlight = 0
    private val _teardownComplete = MutableStateFlow(true)
    val teardownComplete: StateFlow<Boolean> = _teardownComplete.asStateFlow()

    fun setRunning(value: Boolean) {
        _isRunning.value = value
    }

    @Synchronized
    fun markTeardownStarted() {
        teardownsInFlight++
        _teardownComplete.value = false
    }

    /** A new session must not race the previous service's asynchronous cleanup. */
    suspend fun awaitTeardown(timeoutMillis: Long = 15_000): Boolean =
        withTimeoutOrNull(timeoutMillis) { teardownComplete.first { it } } != null

    @Synchronized
    fun markTeardownComplete() {
        if (teardownsInFlight > 0) teardownsInFlight--
        _teardownComplete.value = teardownsInFlight == 0
    }

    fun setStartupResult(result: StartupResult?) {
        _startupResult.value = result
    }

    fun emitFailed() {
        _proxyFailed.tryEmit(Unit)
    }

    fun setLogsEnabled(value: Boolean) {
        _logsEnabled.value = value
    }

    fun addLog(msg: String) {
        if (!_logsEnabled.value) return
        val safe = com.freeturn.app.domain.diagnostics.DiagnosticLogs.sanitize(msg)
        com.freeturn.app.domain.diagnostics.DiagnosticLogs.append(safe)
        val entry = LogEntry(logSeq.getAndIncrement(), safe, classifyLogLine(safe))
        _logs.update { current ->
            val next = current + entry
            if (next.size > MAX_LOG_LINES) next.drop(next.size - MAX_LOG_LINES) else next
        }
    }

    fun setCaptchaSession(session: CaptchaSession?) {
        _captchaSession.value = session
    }

    fun setCaptchaUi(value: com.freeturn.app.domain.captcha.CaptchaUiState) { _captchaUi.value = value }

    fun setVkAuthUi(value: com.freeturn.app.domain.vk.VkAuthUiState) { _vkAuthUi.value = value }

    /**
     * Когда пользователь закрыл окно входа в VK («Позже») — по времени
     * SystemClock.elapsedRealtime(). Служба не дёргает его снова сразу:
     * VK_AUTH_REQUIRED ядро шлёт с интервалом >= 60 с.
     */
    @Volatile
    var vkAuthDismissedAtElapsed: Long = 0L
        private set

    fun markVkAuthUiDismissed(nowElapsed: Long) {
        vkAuthDismissedAtElapsed = nowElapsed
    }

    fun setConnectionStats(stats: ConnectionStats) {
        _connectionStats.value = stats
    }

    fun recordTrafficTotals(
        sourceKey: Any?,
        rxTotal: Long,
        txTotal: Long,
        nowElapsedMs: Long,
        reportedDownSpeed: Long? = null,
        reportedUpSpeed: Long? = null,
    ) {
        _trafficSnapshot.value = trafficAccumulator.recordTotals(
            sourceKey = sourceKey,
            rxTotal = rxTotal,
            txTotal = txTotal,
            nowElapsedMs = nowElapsedMs,
            reportedDownSpeed = reportedDownSpeed,
            reportedUpSpeed = reportedUpSpeed,
        )
    }

    fun clearTrafficSpeeds() {
        _trafficSnapshot.value = trafficAccumulator.clearSpeeds()
    }

    fun resetTraffic() {
        _trafficSnapshot.value = trafficAccumulator.reset()
    }

    fun setTunnelActive(value: Boolean) {
        _tunnelActive.value = value
    }

    /** Запомнить момент первого подключения сессии. Повторные вызовы игнорируются. */
    fun markConnectedIfAbsent(nowElapsed: Long) {
        _connectedSince.compareAndSet(null, nowElapsed)
    }

    fun clearConnectedSince() {
        _connectedSince.value = null
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
