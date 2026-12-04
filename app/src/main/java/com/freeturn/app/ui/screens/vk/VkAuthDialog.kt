@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package com.freeturn.app.ui.screens.vk

import android.annotation.SuppressLint
import android.net.Uri
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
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
import org.koin.compose.koinInject

/**
 * Диалог входа в VK (аккаунт-режим): VK закрыл анонимный вход в звонки
 * (02.12.2026, error_code 960/9005), без аккаунта прокси подключить нельзя.
 *
 * Два экрана: подсказка (почему нужен вход + «Войти в VK») и видимый WebView
 * для OAuth (страница входа VK -> grant -> blank.html#access_token). Токен
 * получает родитель (AppNavigation) — сохраняет и перезапускает ядро.
 */
@Composable
fun VkAuthDialog(
    state: VkAuthUiState,
    onToken: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!state.dialogVisible) return
    var webviewOpen by remember(state.phase) { mutableStateOf(false) }

    if (webviewOpen) {
        VkAuthWebViewDialog(onToken = onToken, onBack = { webviewOpen = false })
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
private fun VkAuthWebViewDialog(onToken: (String) -> Unit, onBack: () -> Unit) {
    val vkAuth = koinInject<VkAuthManager>()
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
                            vkAuth.applyAuthWebSettings(this)
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().flush()

                            var loginAttempt = 0
                            var oauthStarted = false
                            var tokenDone = false
                            var loginErrorHandled = -1

                            fun isOnVkLoginFlow(u: String): Boolean {
                                val l = u.lowercase()
                                return (l.contains("id.vk.com") || l.contains("id.vk.ru")) &&
                                    (l.contains("authorize") || l.contains("login") || l.contains("auth"))
                            }

                            // "Unknown method passed" на id.vk.com — следующий вариант URL входа.
                            fun maybeRetryLogin(reason: String) {
                                if (tokenDone || oauthStarted || loginErrorHandled == loginAttempt) return
                                loginErrorHandled = loginAttempt
                                if (loginAttempt >= 2) {
                                    ProxyServiceState.addLog("[VK] Вход не выполнен: исчерпаны варианты URL входа")
                                    onBack()
                                    return
                                }
                                loginAttempt++
                                vkAuth.clearVkAuthCookies()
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
                                override fun onPageFinished(view: WebView?, url: String?) {
                                    super.onPageFinished(view, url)
                                    val u = url.orEmpty()
                                    vkAuth.extractAccessToken(u)?.let {
                                        if (!tokenDone) {
                                            tokenDone = true
                                            onToken(it)
                                        }
                                        return
                                    }
                                    // Сессия VK появилась (вход выполнен или remixsid жива),
                                    // а мы уже не на странице логина/авторизации — идём на grant.
                                    if (!oauthStarted && vkAuth.hasVkSession() && !isOnVkLoginFlow(u)) {
                                        oauthStarted = true
                                        loadUrl(vkAuth.oauthTokenStartUrl(), vkAuth.authLoadHeaders)
                                        return
                                    }
                                    view?.evaluateJavascript(VkAuthManager.LOGIN_ERROR_WATCHER_JS, null)
                                }

                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                    val url = request?.url?.toString().orEmpty()
                                    if (url.startsWith("intent://") || url.startsWith("vk://")) return true
                                    vkAuth.extractAccessToken(url)?.let {
                                        if (!tokenDone) {
                                            tokenDone = true
                                            onToken(it)
                                        }
                                        return true
                                    }
                                    return false
                                }

                                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                                    val host = error?.url?.let { Uri.parse(it).host }.orEmpty()
                                    if (host.endsWith("vk.com") || host.endsWith("vk.ru") || host.endsWith("okcdn.ru")) {
                                        handler?.proceed()
                                    } else {
                                        handler?.cancel()
                                    }
                                }
                            }

                            webChromeClient = object : WebChromeClient() {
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

                            // Сессия уже есть — сразу на OAuth (тихий refresh: grant
                            // автоодобряется); иначе стартуем со страницы входа.
                            val startUrl = if (vkAuth.hasVkSession()) vkAuth.oauthTokenStartUrl()
                            else vkAuth.loginStartUrl(0)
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
