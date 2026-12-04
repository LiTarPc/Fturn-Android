package com.freeturn.app.data

import android.content.Context
import com.freeturn.app.domain.proxy.hasAuthorizedVkCookie
import java.io.File
import org.json.JSONObject

/**
 * Файл веб-сессии VK для CLI-ядра (флаг -vk-cookies-file).
 *
 * Формат совпадает с vk_session.json ядра: {"cookies": "...", "ua": "..."}.
 * Ядро само ротирует куки (Set-Cookie от VK-хостов) и атомарно перезаписывает
 * этот файл, поэтому после остановки процесса приложение читает его заново.
 */
class VkSessionStore(context: Context) {

    val file: File = File(context.applicationContext.filesDir, SESSION_FILE)

    data class Session(val cookies: String, val userAgent: String)

    fun load(): Session? = runCatching {
        val obj = JSONObject(file.readText())
        val cookies = obj.optString("cookies").trim()
        if (cookies.isEmpty()) null else Session(cookies, obj.optString("ua").trim())
    }.getOrNull()

    /** True, только если в файле есть настоящая авторизованная кука remixsid. */
    fun hasAuthorizedSession(): Boolean = hasAuthorizedVkCookie(load()?.cookies.orEmpty())

    fun save(cookies: String, userAgent: String): Boolean = runCatching {
        val obj = JSONObject().put("cookies", cookies)
        if (userAgent.isNotBlank()) obj.put("ua", userAgent)
        val tmp = File(file.parentFile, "$SESSION_FILE.tmp")
        tmp.writeText(obj.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(obj.toString())
            tmp.delete()
        }
        true
    }.getOrDefault(false)

    fun clear() {
        runCatching { file.delete() }
    }

    companion object {
        const val SESSION_FILE = "vk-session.json"
    }
}
