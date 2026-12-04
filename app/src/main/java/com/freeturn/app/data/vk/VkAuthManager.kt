package com.freeturn.app.data.vk

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import com.freeturn.app.data.AppPreferences
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Веб-сессия VK (cookies + UA WebView приложения) и её хранение для ядра.
 *
 * VK 02.12.2026 закрыл анонимный вход в звонки (error_code 960/9005): ядро в
 * account-режиме работает от веб-сессии аккаунта (подход free-turn-proxy 5.0.0) —
 * берёт web-токен с login.vk.ru по кукам, затем call-token через VK API и входит
 * в звонок от имени аккаунта. Файл [SESSION_FILE_NAME] ядро перечитывает при
 * каждом join — обновить сессию = перезаписать файл, без рестарта процесса.
 */
class VkAuthManager(
    private val context: Context,
    private val prefs: AppPreferences,
) {
    companion object {
        private const val TAG = "VkAuth"
        const val AUTH_MODE_ACCOUNT = "account"
        const val AUTH_MODE_ANONYMOUS = "anonymous"
        /** JSON {"cookies": "...", "ua": "..."} в filesDir — читает ядро (-vk-auth-file). */
        const val SESSION_FILE_NAME = "vk-session.json"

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

    // Хеш последней записи файла: «тихий» refresh, снявший те же куки, что VK
    // уже отклонил, не перезаписывает файл (иначе зациклился бы с ядром:
    // ядро отклоняет те же куки -> VK_AUTH_REQUIRED -> сняли те же -> и т.д.).
    @Volatile
    private var lastSessionHash: String = ""

    /** URL входа: сначала мобильный vk.ru, затем десктопный (обход ошибок VK ID в WebView). */
    fun loginStartUrl(attempt: Int): String = when (attempt) {
        0 -> "https://m.vk.ru/login"
        1 -> "https://m.vk.ru/"
        else -> "https://vk.ru/login"
    }

    /**
     * Куки VK для сессии из общего хранилища CookieManager (общий для всех
     * WebView в системе). vk.com-хосты раньше, vk.ru-хосты позже: при
     * дублирующемся имени выигрывает vk.ru — там пользователь входит и
     * login.vk.ru читает именно .vk.ru куки.
     */
    fun allVkCookies(): String {
        val cm = CookieManager.getInstance()
        val hosts = listOf(
            "https://vk.com",
            "https://m.vk.com",
            "https://id.vk.com",
            "https://vk.ru",
            "https://m.vk.ru",
            "https://id.vk.ru",
        )
        val map = LinkedHashMap<String, String>()
        for (host in hosts) {
            val raw = cm.getCookie(host) ?: continue
            for (part in raw.split(";")) {
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val name = trimmed.substring(0, eq).trim()
                val value = trimmed.substring(eq + 1).trim()
                if (name.isEmpty() || value.isEmpty()) continue
                map[name] = value
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** Живая сессия VK в общих cookie WebView (remixsid). */
    fun hasVkSession(): Boolean {
        val cm = CookieManager.getInstance()
        val hosts = listOf(
            "https://vk.ru",
            "https://m.vk.ru",
            "https://id.vk.ru",
            "https://vk.com",
            "https://m.vk.com",
            "https://id.vk.com",
        )
        return hosts.any { host ->
            cm.getCookie(host)?.split(";")?.any { it.trim().startsWith("remixsid=") } == true
        }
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

    // --- файл сессии для ядра ---

    /** Файл сессии ядра (filesDir/vk-session.json). */
    fun sessionFile(): File = File(appContext.filesDir, SESSION_FILE_NAME)

    /**
     * Пишет файл сессии для ядра (режим 0600, атомарно: tmp + rename — ядро
     * может перечитать файл в любой момент при join). Ядро запускается с
     * CWD = filesDir и аргументом -vk-auth-file=<абс путь>; файл может
     * отсутствовать до входа — ядро объявит VK_AUTH_REQUIRED, и приложение
     * покажет окно входа.
     */
    fun writeSessionFile(cookies: String, ua: String): File? = runCatching {
        val f = sessionFile()
        val json = JSONObject().put("cookies", cookies).put("ua", ua).toString()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(json)
        // filesDir так и так приватен для приложения, 0600 — для порядка.
        try {
            @Suppress("DEPRECATION")
            with(tmp) {
                setReadable(false, false)
                setWritable(false, false)
                setReadable(true, false)
                setWritable(true, false)
            }
        } catch (_: Exception) {
        }
        // rename внутри одного каталога — атомарно.
        if (!tmp.renameTo(f)) {
            tmp.copyTo(f, overwrite = true)
            tmp.delete()
        }
        lastSessionHash = sha256Hex(cookies)
        f
    }.onFailure { Log.w(TAG, "write session file: ${it.message}") }.getOrNull()

    fun deleteSessionFile() {
        runCatching { sessionFile().delete() }
    }

    /**
     * Одноразовая миграция с 4.4.3/4.4.4: тогда сессия VK хранилась как
     * OAuth access_token (файл vk-account.json). С 4.5.0 ядро работает от
     * веб-сессии — старый файл не читается, секрет не оставляем на диске.
     */
    fun migrateLegacyTokenFile() {
        runCatching { File(appContext.filesDir, "vk-account.json").delete() }
    }

    /**
     * Снимает веб-ессию VK с CookieManager WebView и пишет файл ядра.
     *
     * @return false, если кук нет либо они совпадают с последней записью
     *          (VK их уже отклонил — не плодим запись/отклонение).
     */
    fun extractSession(ua: String = WebSettings.getDefaultUserAgent(appContext)): Boolean {
        val cookies = allVkCookies()
        if (cookies.isBlank()) return false
        val hash = sha256Hex(cookies)
        if (hash == lastSessionHash) return false
        return writeSessionFile(cookies, ua) != null
    }

    /** Флаг «пользователь входил»: диалог «первый вход» vs «повторный вход». */
    suspend fun markLogged() {
        prefs.setVkAuthModeAccount()
    }

    private fun sha256Hex(s: String): String = runCatching {
        MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault("")
}
