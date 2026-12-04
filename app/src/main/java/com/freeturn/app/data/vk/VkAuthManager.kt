package com.freeturn.app.data.vk

import android.content.Context
import android.util.Log
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.freeturn.app.data.AppPreferences
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * OAuth-вход в VK (implicit grant, client_id VK Calls = 6287487, scope=messages)
 * и хранение токена для ядра.
 *
 * VK 02.12.2026 закрыл анонимный вход в звонки (error_code 960/9005): ядро в
 * account-режиме ходит в VK API за call-token по access_token и входит в звонок
 * от имени аккаунта. Файл токена ядро перечитывает при каждом join — обновить
 * токен = перезаписать [TOKEN_FILE_NAME], без рестарта процесса.
 */
class VkAuthManager(
    private val context: Context,
    private val prefs: AppPreferences,
) {
    companion object {
        private const val TAG = "VkAuth"
        const val AUTH_MODE_ACCOUNT = "account"
        const val AUTH_MODE_ANONYMOUS = "anonymous"
        /** JSON {"access_token": "..."} в filesDir — читает ядро (-vk-auth-file). */
        const val TOKEN_FILE_NAME = "vk-account.json"
        /** Тихий refresh: живая сессия VK автоодобряет grant за секунды. */
        private const val SILENT_REFRESH_TIMEOUT_MS = 30_000L

        /**
         * UA с 3-го варианта входа: десктопный Chrome — обход ошибок VK ID
         * в WebView (как в референсе: м-варианты исчерпаны, пробуем desktop).
         */
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        /**
         * Сторож ошибки "Unknown method passed" на страницах входа VK (бывает, что
         * id.vk.com падает в WebView): страница просит JS-интерфейс FtVkAuth, мы
         * повторяем вход со следующим URL-вариантом.
         */
        const val LOGIN_ERROR_WATCHER_JS = """
            (function() {
                if (window.__ft_vk_login_err_watch) return;
                window.__ft_vk_login_err_watch = true;
                function check() {
                    try {
                        var t = (document.body && document.body.innerText) || '';
                        var low = t.toLowerCase();
                        if (low.indexOf('unknown method') !== -1) {
                            window.FtVkAuth.onLoginPageError('Unknown method passed');
                        }
                    } catch(e) {}
                }
                setInterval(check, 900);
                if (document.documentElement) {
                    new MutationObserver(check).observe(document.documentElement,
                        {childList:true, subtree:true, characterData:true});
                }
                check();
            })();
        """
    }

    private val appContext = context.applicationContext

    // --- OAuth: URL и параметры как в референсе (SpaceNeuroX proxy-turn-vk-android) ---

    /** URL входа: сначала мобильный vk.ru, затем десктопный (обход ошибок VK ID в WebView). */
    fun loginStartUrl(attempt: Int): String = when (attempt) {
        0 -> "https://m.vk.ru/login"
        1 -> "https://m.vk.ru/"
        else -> "https://vk.ru/login"
    }

    fun oauthTokenStartUrl(): String {
        val redirect = java.net.URLEncoder.encode("https://oauth.vk.com/blank.html", Charsets.UTF_8.name())
        return "https://oauth.vk.com/authorize" +
            "?client_id=6287487" +
            "&display=mobile" +
            "&redirect_uri=$redirect" +
            "&response_type=token" +
            "&scope=messages" +
            "&state=freeturn" +
            "&v=5.199"
    }

    /** access_token приходит во фрагменте blank.html#access_token=... (фрагмент не уходит на сервер). */
    fun extractAccessToken(url: String): String? {
        if (!url.contains("access_token=")) return null
        val part = when {
            url.contains('#') -> url.substringAfter('#')
            url.contains('?') -> url.substringAfter('?')
            else -> url
        }
        return part.split('&')
            .firstOrNull { it.startsWith("access_token=") }
            ?.substringAfter("access_token=")
            ?.takeIf { it.isNotBlank() }
    }

    /** Живая сессия VK в общих cookie WebView (remixsid) — с ней grant автоодобряется. */
    fun hasVkSession(): Boolean = vkRemixSid().isNotBlank()

    fun vkRemixSid(): String {
        val cm = CookieManager.getInstance()
        val raw = listOf(
            cm.getCookie("https://vk.com"),
            cm.getCookie("https://vk.ru"),
            cm.getCookie("https://m.vk.com"),
            cm.getCookie("https://m.vk.ru"),
            cm.getCookie("https://id.vk.com"),
            cm.getCookie("https://id.vk.ru"),
        ).filterNotNull().joinToString(";")
        return raw.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("remixsid=") }
            ?.removePrefix("remixsid=")
            ?.trim()
            .orEmpty()
    }

    fun clearVkAuthCookies() {
        val cm = CookieManager.getInstance()
        cm.removeAllCookies(null)
        cm.flush()
    }

    val authLoadHeaders: Map<String, String> = mapOf(
        "Accept-Language" to "ru-RU,ru;q=0.9,en-US;q=0.8,en;q=0.7",
    )

    /**
     * Первые два варианта входа — мобильный UA по умолчанию (m.vk.ru), со
     * третьего — десктопный (обход ошибок VK ID в WebView, как в референсе).
     */
    fun authUserAgent(webView: WebView, loginAttempt: Int): String =
        if (loginAttempt >= 2) DESKTOP_USER_AGENT
        else WebSettings.getDefaultUserAgent(webView.context)

    fun applyAuthWebSettings(webView: WebView, loginAttempt: Int = 0) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = WebSettings.LOAD_DEFAULT
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = authUserAgent(webView, loginAttempt)
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
    }

    /**
     * Файл токена для ядра (filesDir/vk-account.json, режим 0600).
     * Ядро запускается с CWD = filesDir и аргументом -vk-auth-file=<абс путь>.
     */
    fun writeTokenFile(token: String): File? = runCatching {
        val f = File(appContext.filesDir, TOKEN_FILE_NAME)
        f.writeText(JSONObject().put("access_token", token).toString())
        // filesDir так и так приватен для приложения, 0600 — для порядка.
        try {
            @Suppress("DEPRECATION")
            with(f) {
                setReadable(false, false)
                setWritable(false, false)
                setReadable(true, false)
                setWritable(true, false)
            }
        } catch (_: Exception) {
        }
        f
    }.onFailure { Log.w(TAG, "write token file: ${it.message}") }.getOrNull()

    fun deleteTokenFile() {
        runCatching { File(appContext.filesDir, TOKEN_FILE_NAME).delete() }
    }

    /** Токен в prefs + включение account-режима + файл для ядра. */
    suspend fun saveToken(token: String) {
        if (token.isBlank()) return
        writeTokenFile(token)
        prefs.setVkAuthModeAccount()
        prefs.setVkAccessToken(token)
    }

    /**
     * Тихое обновление токена без видимого окна: headless-WebView грузит oauth-URL.
     * При живой сессии VK (remixsid) grant автоодобряется и редирект несёт
     * blank.html#access_token. Без сессии или при таймауте — null (нужен видимый вход).
     */
    suspend fun refreshTokenSilently(): String? {
        if (!hasVkSession()) return null
        return withContext(Dispatchers.Main) {
            val deferred = CompletableDeferred<String>()
            var wv: WebView? = null
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().flush()
            try {
                wv = WebView(appContext).apply {
                    applyAuthWebSettings(this)
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            extractAccessToken(url.orEmpty())?.let {
                                if (!deferred.isCompleted) deferred.complete(it)
                            }
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            extractAccessToken(request?.url?.toString().orEmpty())?.let {
                                if (!deferred.isCompleted) deferred.complete(it)
                                return true
                            }
                            return false
                        }
                    }
                    // Без attach к иерархии Chromium догружает редиректы, но
                    // надёжнее дать ему размеры (как в тихом режиме референса).
                    measure(
                        View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(480, View.MeasureSpec.EXACTLY),
                    )
                    layout(0, 0, 360, 480)
                    onResume()
                    loadUrl(oauthTokenStartUrl(), authLoadHeaders)
                }
            } catch (e: Exception) {
                Log.w(TAG, "silent refresh: WebView не создан: ${e.message}")
                return@withContext null
            }
            // Отмена (стоп сервиса) не должна терять WebView: чистим до проброса.
            val result: String? = try {
                withTimeoutOrNull(SILENT_REFRESH_TIMEOUT_MS) { deferred.await() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                runCatching { destroySilentWebView(wv) }
                throw e
            }
            runCatching { destroySilentWebView(wv) }
            if (result != null) Log.d(TAG, "silent refresh: token получен")
            result
        }
    }

    private fun destroySilentWebView(wv: WebView?) {
        if (wv == null) return
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.webViewClient = WebViewClient()
            wv.onPause()
            wv.destroy()
        } catch (_: Exception) {
        }
    }
}
