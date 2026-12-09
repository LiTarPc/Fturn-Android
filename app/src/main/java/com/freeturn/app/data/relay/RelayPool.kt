package com.freeturn.app.data.relay

import com.freeturn.app.data.config.ClientConfig
import com.freeturn.app.data.config.Provider
import com.freeturn.app.data.config.RelaySource
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Пул ссылок VK / VK WorkSpace, который отдаёт сервер по client ID.
 *
 * Нужен, чтобы уже выданные ключи (в которых лежит только VK-ссылка) могли
 * автоматически перейти на WorkSpace, а новые WorkSpace-ключи получали
 * резервную VK-ссылку. Сервер отдаёт пул только для известного cid.
 */
data class RelayPool(
    val workspace: List<String>,
    val vk: List<String>,
) {
    fun pickWorkspace(clientId: String): String? = pick(workspace, clientId)

    fun pickVk(clientId: String): String? = pick(vk, clientId)

    private fun pick(links: List<String>, clientId: String): String? {
        if (links.isEmpty()) return null
        val hash = clientId.hashCode().toLong()
        val index = ((if (hash < 0) -hash else hash) % links.size).toInt()
        return links[index]
    }

    companion object {
        fun parse(json: String): RelayPool? = runCatching {
            val o = JSONObject(json)
            require(o.optInt("v", 0) == 1) { "unsupported relay pool version" }
            RelayPool(
                workspace = readList(o.optJSONArray("workspace")),
                vk = readList(o.optJSONArray("vk")),
            )
        }.getOrNull()

        private fun readList(array: JSONArray?): List<String> {
            if (array == null) return emptyList()
            return (0 until array.length()).mapNotNull { i ->
                array.optString(i).trim().takeIf { it.isNotEmpty() }
            }
        }
    }
}

/**
 * Дополняет профиль ссылками из пула, не перебивая явный выбор пользователя.
 *
 * - старый ключ (только VK, источник не выбран) → переключается на WorkSpace;
 * - новый WorkSpace-ключ без резерва → получает VK-ссылку для переключателя;
 * - если пользователь явно выбрал VK, ничего не меняем.
 */
fun ClientConfig.applyRelayPool(pool: RelayPool): ClientConfig {
    if (isRawMode || vlessActive || provider != Provider.VK) return this
    val cid = clientId.trim()
    if (cid.isEmpty()) return this
    // VK-закрепление без резервной ссылки — артефакт импорта старых ключей,
    // а не явный выбор пользователя: переключаемся на WorkSpace, VK уходит в резерв.
    val vkPinIsLegacy = relaySource == RelaySource.VK && otherRelayLink.isBlank()
    if (!usesWorkspace && (relaySource.isBlank() || vkPinIsLegacy)) {
        pool.pickWorkspace(cid)?.let { return withCallLink(it) }
    }
    if (usesWorkspace && otherRelayLink.isBlank()) {
        pool.pickVk(cid)?.let { return copy(otherRelayLink = it) }
    }
    return this
}

/** Клиент публичного endpoint'а пула ссылок на ft-fins. */
object RelayPoolClient {
    const val DEFAULT_ENDPOINT = "https://fturnconnect.mooo.com/api/relay/pool"

    fun fetch(clientId: String, endpoint: String = DEFAULT_ENDPOINT): RelayPool? {
        val cid = clientId.trim()
        if (cid.isEmpty()) return null
        return runCatching {
            val connection = (URL("$endpoint?cid=$cid").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 3_000
                readTimeout = 3_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return null
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                RelayPool.parse(body)
            } finally {
                connection.disconnect()
            }
        }.getOrNull()
    }
}
