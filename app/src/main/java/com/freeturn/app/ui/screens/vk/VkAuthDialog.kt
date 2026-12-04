@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package com.freeturn.app.ui.screens.vk

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Message
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.freeturn.app.R
import com.freeturn.app.data.vk.VkAuthManager
import com.freeturn.app.domain.proxy.ProxyServiceState
import com.freeturn.app.domain.vk.VkAuthUiState
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

/**
 * Диалог входа в VK (аккаунт-режим): VK закрыл анонимный вход в звонки
 * (02.12.2026, error_code 960/9005), без аккаунта прокси подключить нельзя.
 *
 * Два экрана: подсказка (почему нужен вход + «Войти в VK») и видимый WebView
 * для страницы входа VK. После входа (remixsid появилась в общих cookie, а мы
 * уже не на странице логина) менеджер снимает веб-ессию (cookies + UA) и
 * пишет файл ядра — оно перечитает его при следующем join само, без рестарта.
 */
@Composable
fun VkAuthDialog(
    state: VkAuthUiState,
    onSession: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!state.dialogVisible) return
    var webviewOpen by remember(state.phase) { mutableStateOf(false) }

    if (webviewOpen) {
        VkAuthWebViewDialog(onSession = onSession, onBack = { webviewOpen = false })
        return
    }

    when (state.phase) {
        // Текст как в референсе (SpaceNeuroX proxy-turn-vk-android, a90977c).
        VkAuthUiState.Phase.ANON_DISABLED -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.vk_anon_disabled_title)) },
            text = { Text(stringResource(R.string.vk_anon_disabled_text)) },
            confirmButton = {
                TextButton(onClick = { webviewOpen = true }) {
                    Text(stringResource(R.string.vk_anon_disabled_login))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.vk_anon_disabled_later))
                }
            }
        )
        VkAuthUiState.Phase.REAUTH -> AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(R.string.vk_reauth_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.vk_reauth_text))
                    if (state.reason.isNotBlank()) {
                        Text(
                            text = state.reason.take(240),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { webviewOpen = true }) {
                    Text(stringResource(R.string.vk_reauth_login))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.vk_anon_disabled_later))
                }
            }
        )
        VkAuthUiState.Phase.IDLE -> Unit
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun VkAuthWebViewDialog(onSession: () -> Unit, onBack: () -> Unit) {
    val vkAuth = koinInject<VkAuthManager>()
    val scope = rememberCoroutineScope()
    var progress by remember { mutableFloatStateOf(0f) }

    Dialog(
        onDismissRequest = onBack,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                stringResource(R.string.vk_auth_title),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                stringResource(R.string.vk_auth_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    },
                    actions = {
                        TextButton(onClick = onBack) {
                            Text(stringResource(R.string.captcha_close))
                        }
                    }
                )
            }
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            // Как в референсе: страница рисуется на белом —
                            // сломанная загрузка не выглядит чёрным экраном.
                            setBackgroundColor(Color.WHITE)

                            var loginAttempt = 0
                            var done = false
                            var loginErrorHandled = -1

                            vkAuth.applyAuthWebSettings(this, loginAttempt)
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().flush()

                            fun isOnVkLoginFlow(u: String): Boolean {
                                val l = u.lowercase()
                                return (l.contains("id.vk.com") || l.contains("id.vk.ru")) &&
                                    (l.contains("authorize") || l.contains("login") || l.contains("auth"))
                            }

                            // Вход выполнен (или сессия жива): снимаем cookies + UA
                            // и пишем файл ядра. UA — тот, которым входил WebView
                            // (со 3-го варианта входа — десктопный).
                            fun completeLogin() {
                                if (done) return
                                done = true
                                val ua = settings.userAgentString.orEmpty()
                                if (vkAuth.extractSession(ua)) {
                                    ProxyServiceState.addLog("[VK WebView] Сессия VK получена — ядро перечитает файл")
                                    scope.launch { vkAuth.markLogged() }
                                    onSession()
                                } else {
                                    // Куки те же, что ядро уже отклонило: остаёмся в окне,
                                    // пользователю нужно войти заново (выйти/войти в VK).
                                    ProxyServiceState.addLog("[VK WebView] Куки не изменились (VK отклонил сессию) — войдите заново")
                                }
                            }

                            // "Unknown method passed" на id.vk.com — следующий вариант URL входа.
                            fun maybeRetryLogin(reason: String) {
                                if (done || loginErrorHandled == loginAttempt) return
                                loginErrorHandled = loginAttempt
                                if (loginAttempt >= 2) {
                                    ProxyServiceState.addLog("[VK] Вход не выполнен: исчерпаны варианты URL входа ($reason)")
                                    onBack()
                                    return
                                }
                                loginAttempt++
                                vkAuth.clearVkAuthCookies()
                                // Переприменяем настройки: с 3-го варианта UA становится десктопным.
                                vkAuth.applyAuthWebSettings(this, loginAttempt)
                                // Сбрасываем сторожа "Unknown method" со старой страницы.
                                evaluateJavascript("window.__ft_vk_login_err_watch=false;", null)
                                ProxyServiceState.addLog(
                                    "[VK] Вариант входа ${loginAttempt + 1}/3 ($reason): ${vkAuth.loginStartUrl(loginAttempt)}"
                                )
                                loadUrl(vkAuth.loginStartUrl(loginAttempt), vkAuth.authLoadHeaders)
                            }

                            // JS-колбэк приходит на не-UI потоке: на главный через
                            // WebView.post (runOnUiThread — метод Activity, здесь его нет).
                            val webviewUi = this
                            addJavascriptInterface(object {
                                @JavascriptInterface
                                fun onLoginPageError(message: String) {
                                    webviewUi.post { maybeRetryLogin(message) }
                                }
                            }, "FtVkAuth")

                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                                    super.onPageStarted(view, url, favicon)
                                    ProxyServiceState.addLog("[VK WebView] Загрузка: ${url.orEmpty().take(140)}")
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    val u = url.orEmpty()
                                    // Сессия VK появилась (вход выполнен или remixsid жива),
                                    // а мы уже не на странице логина/авторизации — снимаем
                                    // куки. (Проверка isOnVkLoginFlow обязательна: старый
                                    // remixsid может жить, пока пользователь входит в
                                    // другой аккаунт — завершать по старым кукам нельзя.)
                                    if (!done && vkAuth.hasVkSession() && !isOnVkLoginFlow(u)) {
                                        completeLogin()
                                        return
                                    }
                                    view?.evaluateJavascript(VkAuthManager.LOGIN_ERROR_WATCHER_JS, null)
                                }

                                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                                    if (request?.isForMainFrame != true) return
                                    ProxyServiceState.addLog(
                                        "[VK WebView] Ошибка ${error?.errorCode} ${error?.description?.toString().orEmpty().take(120)} @ ${request.url?.host}"
                                    )
                                }

                                override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, error: WebResourceResponse?) {
                                    if (request?.isForMainFrame != true) return
                                    ProxyServiceState.addLog(
                                        "[VK WebView] HTTP ${error?.statusCode} @ ${request.url?.host}"
                                    )
                                }

                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val url = request?.url?.toString().orEmpty()
                                    if (url.startsWith("intent://") || url.startsWith("vk://")) {
                                        // VK «вход через приложение»/handoff: запускаем приложение,
                                        // если оно есть, и оставляем страницу живой (референс
                                        // глотает переход в чёрный экран).
                                        ProxyServiceState.addLog("[VK WebView] Перехват: ${url.take(100)}")
                                        try {
                                            view?.context?.startActivity(
                                                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                                    .addCategory(Intent.CATEGORY_BROWSABLE)
                                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        } catch (_: Exception) {
                                            // Нет приложения под этой схемой — пользователь
                                            // продолжает вход на странице (SMS-код и т.п.).
                                        }
                                        return true
                                    }
                                    return false
                                }

                                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                                    val host = error?.url?.let { Uri.parse(it).host }.orEmpty()
                                    val trusted = host.endsWith("vk.com") || host.endsWith("vk.ru") || host.endsWith("okcdn.ru")
                                    ProxyServiceState.addLog("[VK WebView] SSL ${if (trusted) "ok" else "CANCEL"}: host=$host")
                                    if (trusted) {
                                        handler?.proceed()
                                    } else {
                                        handler?.cancel()
                                    }
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
                                // VK открывает следующий шаг (ввод кода, handoff) через
                                // window.open. Референс маршрутизирует это в тот же WebView —
                                // без этого переход молча сбрасывается и вход «умирает»
                                // чёрным экраном.
                                override fun onCreateWindow(
                                    view: WebView,
                                    isDialog: Boolean,
                                    isUserGesture: Boolean,
                                    resultMsg: Message,
                                ): Boolean {
                                    val transport = resultMsg.obj as WebView.WebViewTransport
                                    transport.webView = view
                                    resultMsg.sendToTarget()
                                    ProxyServiceState.addLog("[VK WebView] window.open — продолжаю в текущем WebView")
                                    return true
                                }

                                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                                    val msg = message.orEmpty()
                                    if (msg.contains("Unknown method", ignoreCase = true)) {
                                        maybeRetryLogin(msg)
                                        result?.cancel()
                                        return true
                                    }
                                    return false
                                }

                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                    progress = newProgress / 100f
                                }
                            }

                            // Сессия уже жива — прямо на главную (onPageFinished снимет
                            // куки); иначе стартуем со страницы входа.
                            val startUrl = if (vkAuth.hasVkSession()) "https://m.vk.ru/"
                            else vkAuth.loginStartUrl(0)
                            ProxyServiceState.addLog(
                                "[VK WebView] Старт: $startUrl (сессия VK=${vkAuth.hasVkSession()})"
                            )
                            loadUrl(startUrl, vkAuth.authLoadHeaders)
                        }
                    }
                )
                if (progress < 1f) {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter)
                    )
                }
            }
        }
    }
}
