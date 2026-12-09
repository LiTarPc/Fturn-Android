package com.freeturn.app.data.relay

import com.freeturn.app.data.config.ClientConfig
import com.freeturn.app.data.config.RelaySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayPoolTest {

    private val cid = "11da920d44e7dd0113aaf7b979685d11"
    private val vkLink = "https://vk.ru/call/join/9GLAhfKE5NrO8ISeMCRUXvu4ok5s2XL5L809FnFjDyY"
    private val wsLink = "https://calls.myteam.mail.ru/join/42lvmRH2Fe-VW0z-aMODXfwZNWfGfdi9_M1Z3SJWJcrm0L4HxC_sJSW8"
    private val wsLink2 = "https://calls.myteam.mail.ru/join/anotherLinkValue"

    private val pool = RelayPool(workspace = listOf(wsLink, wsLink2), vk = listOf(vkLink))

    @Test
    fun `parses valid relay pool`() {
        val parsed = RelayPool.parse(
            """{"v":1,"workspace":["$wsLink","$wsLink2"],"vk":["$vkLink"]}"""
        )
        assertEquals(listOf(wsLink, wsLink2), parsed?.workspace)
        assertEquals(listOf(vkLink), parsed?.vk)
    }

    @Test
    fun `rejects malformed or unsupported pool`() {
        assertNull(RelayPool.parse("not json"))
        assertNull(RelayPool.parse("""{"v":2,"workspace":[],"vk":[]}"""))
    }

    @Test
    fun `pick is deterministic and inside the pool`() {
        val first = pool.pickWorkspace(cid)
        assertEquals(first, pool.pickWorkspace(cid))
        assertTrue(first == wsLink || first == wsLink2)
        assertNull(RelayPool(emptyList(), emptyList()).pickWorkspace(cid))
    }

    @Test
    fun `legacy vk profile switches to workspace and keeps vk as backup`() {
        val cfg = ClientConfig(serverAddress = "1.2.3.4:56660", vkLink = vkLink, clientId = cid)
        val updated = cfg.applyRelayPool(pool)

        assertTrue(updated.usesWorkspace)
        assertFalse(updated.requiresVkAccount)
        assertEquals(RelaySource.WORKSPACE, updated.relaySource)
        assertTrue(updated.vkLink.startsWith("https://calls.myteam.mail.ru/"))
        assertEquals(vkLink, updated.otherRelayLink)
    }

    @Test
    fun `explicit vk choice is not overridden`() {
        val cfg = ClientConfig(
            serverAddress = "1.2.3.4:56660",
            vkLink = vkLink,
            clientId = cid,
            relaySource = RelaySource.VK,
            otherRelayLink = wsLink,
        )
        assertEquals(cfg, cfg.applyRelayPool(pool))
    }

    @Test
    fun `legacy vk pin without backup switches to workspace`() {
        // Импорт старого ключа закреплял relaySource=VK без резервной ссылки -
        // это не явный выбор пользователя: пул переключает на WorkSpace.
        val cfg = ClientConfig(
            serverAddress = "1.2.3.4:56660",
            vkLink = vkLink,
            clientId = cid,
            relaySource = RelaySource.VK,
        )
        val updated = cfg.applyRelayPool(pool)

        assertTrue(updated.usesWorkspace)
        assertEquals(RelaySource.WORKSPACE, updated.relaySource)
        assertTrue(updated.vkLink.startsWith("https://calls.myteam.mail.ru/"))
        assertEquals(vkLink, updated.otherRelayLink)
    }

    @Test
    fun `workspace profile gets vk fallback without switching`() {
        val cfg = ClientConfig(
            serverAddress = "1.2.3.4:56660",
            vkLink = wsLink,
            clientId = cid,
            relaySource = RelaySource.WORKSPACE,
        )
        val updated = cfg.applyRelayPool(pool)

        assertTrue(updated.usesWorkspace)
        assertEquals(wsLink, updated.vkLink)
        assertEquals(vkLink, updated.otherRelayLink)
    }

    @Test
    fun `existing backup link is kept`() {
        val cfg = ClientConfig(
            serverAddress = "1.2.3.4:56660",
            vkLink = wsLink,
            clientId = cid,
            relaySource = RelaySource.WORKSPACE,
            otherRelayLink = vkLink,
        )
        assertEquals(cfg, cfg.applyRelayPool(pool))
    }

    @Test
    fun `raw and non vk profiles are untouched`() {
        val raw = ClientConfig(
            serverAddress = "1.2.3.4:56660",
            vkLink = vkLink,
            clientId = cid,
            isRawMode = true,
        )
        assertEquals(raw, raw.applyRelayPool(pool))

        val direct = ClientConfig(
            serverAddress = "1.2.3.4:56660",
            vkLink = vkLink,
            clientId = cid,
            provider = "direct",
        )
        assertEquals(direct, direct.applyRelayPool(pool))
    }
}
