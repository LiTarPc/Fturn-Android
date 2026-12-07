package com.freeturn.app.data.config

import com.freeturn.app.data.CoreArgs
import com.freeturn.app.data.server.Server
import com.freeturn.app.data.server.ServerJson
import com.freeturn.app.data.server.ServerOpts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** VK WorkSpace guest relay alongside the VK web-session relay. */
class WorkspaceRelayTest {
    private val workspaceLink = "https://calls.myteam.mail.ru/join/42kH37SjGueXxmYideZJoSPGNWfGfcTS83LEB8O1npie_MdPF7SOmOLA"
    private val vkLink = "https://vk.ru/call/join/abcdef123456"

    @Test
    fun detectsWorkspaceHostOnly() {
        assertTrue(isWorkspaceCallLink(workspaceLink))
        assertTrue(isWorkspaceCallLink("https://CALLS.MYTEAM.MAIL.RU/join/code"))
        assertFalse(isWorkspaceCallLink(vkLink))
        assertFalse(isWorkspaceCallLink("https://evil.example/join/code"))
        assertFalse(isWorkspaceCallLink("http://calls.myteam.mail.ru/join/code"))
        assertFalse(isWorkspaceCallLink("not a link"))
    }

    @Test
    fun oldProfilesInferSourceFromLink() {
        val legacyVk = ClientConfig(serverAddress = "1.2.3.4:56000", vkLink = vkLink)
        assertFalse(legacyVk.usesWorkspace)
        assertTrue(legacyVk.requiresVkAccount)

        val legacyWorkspace = ClientConfig(serverAddress = "1.2.3.4:56000", vkLink = workspaceLink)
        assertTrue(legacyWorkspace.usesWorkspace)
        assertFalse(legacyWorkspace.requiresVkAccount)
    }

    @Test
    fun withCallLinkSelectsSourceAndKeepsBothLinks() {
        val start = ClientConfig(vkLink = vkLink)
        val workspace = start.withCallLink(workspaceLink)
        assertTrue(workspace.usesWorkspace)
        assertEquals(workspaceLink, workspace.vkLink)
        assertEquals(vkLink, workspace.otherRelayLink)

        val back = workspace.withCallLink(vkLink)
        assertFalse(back.usesWorkspace)
        assertEquals(vkLink, back.vkLink)
        assertEquals(workspaceLink, back.otherRelayLink)

        val cleared = back.withCallLink("  ")
        assertEquals("", cleared.vkLink)
        assertEquals(workspaceLink, cleared.otherRelayLink)
    }

    @Test
    fun partialInputKeepsSelectedSource() {
        val cfg = ClientConfig(vkLink = workspaceLink, otherRelayLink = vkLink, relaySource = RelaySource.WORKSPACE)
        val partial = cfg.withCallLink("https://calls.myteam.mail")
        assertTrue(partial.usesWorkspace)
        assertEquals("https://calls.myteam.mail", partial.vkLink)
        // Вторая ссылка не должна подменяться при неполном вводе.
        assertEquals(vkLink, partial.otherRelayLink)
        val garbage = cfg.withCallLink("https://example.org/whatever")
        assertTrue(garbage.usesWorkspace)
        assertEquals(vkLink, garbage.otherRelayLink)
    }

    @Test
    fun pastingVkLinkSwitchesSourceBack() {
        val cfg = ClientConfig(vkLink = workspaceLink, otherRelayLink = vkLink, relaySource = RelaySource.WORKSPACE)
        val switched = cfg.withCallLink(vkLink)
        assertFalse(switched.usesWorkspace)
        assertEquals(vkLink, switched.vkLink)
        assertEquals(workspaceLink, switched.otherRelayLink)
    }

    @Test
    fun selectWorkspaceSwapsLinks() {
        val cfg = ClientConfig(vkLink = vkLink, otherRelayLink = workspaceLink, relaySource = RelaySource.VK)
        val switched = cfg.selectWorkspace(true)
        assertTrue(switched.usesWorkspace)
        assertEquals(workspaceLink, switched.vkLink)
        assertEquals(vkLink, switched.otherRelayLink)
        assertEquals(RelaySource.WORKSPACE, switched.relaySource)
    }

    @Test
    fun coreArgsUseWorkspaceProviderWithoutVkSession() {
        val cfg = ClientConfig(serverAddress = "1.2.3.4:56000", vkLink = workspaceLink)
        val args = CoreArgs.client(cfg, ServerOpts(), vkCookiesFile = "/data/vk-session.json")
        assertEquals("workspace", args[args.indexOf("-provider") + 1])
        assertEquals(workspaceLink, args[args.indexOf("-links") + 1])
        assertFalse(args.contains("-link"))
        assertFalse(args.contains("-vk-cookies-file"))
        assertFalse(args.contains("-platform"))
    }

    @Test
    fun coreArgsKeepVkSessionForVkCalls() {
        val cfg = ClientConfig(serverAddress = "1.2.3.4:56000", vkLink = vkLink)
        val args = CoreArgs.client(cfg, ServerOpts(), vkCookiesFile = "/data/vk-session.json")
        assertEquals("vk", args[args.indexOf("-provider") + 1])
        assertEquals(vkLink, args[args.indexOf("-links") + 1])
        assertEquals("/data/vk-session.json", args[args.indexOf("-vk-cookies-file") + 1])
        assertEquals("mobile", args[args.indexOf("-platform") + 1])
        assertFalse(args.contains("-link"))
    }

    @Test
    fun serverJsonRoundTripKeepsRelayFields() {
        val server = Server(
            name = "ws",
            client = ClientConfig(serverAddress = "1.2.3.4:56000", vkLink = workspaceLink)
                .withCallLink(workspaceLink)
        )
        val decoded = ServerJson.decodeList(ServerJson.encodeList(listOf(server))).single()
        assertEquals(server.client, decoded.client)
        assertEquals(RelaySource.WORKSPACE, decoded.client.relaySource)
    }

    @Test
    fun serverJsonReadsLegacyProfilesWithoutRelayFields() {
        val legacy = """[{"id":"p1","name":"old","client":{"serverAddress":"1.2.3.4:56000","vkLink":"$vkLink","provider":"vk"}}]"""
        val decoded = ServerJson.decodeList(legacy).single()
        assertEquals("", decoded.client.relaySource)
        assertEquals("", decoded.client.otherRelayLink)
        assertFalse(decoded.client.usesWorkspace)
        assertTrue(decoded.client.requiresVkAccount)
    }

    @Test
    fun serverJsonRejectsUnknownRelaySource() {
        val raw = """[{"id":"p1","name":"old","client":{"serverAddress":"1.2.3.4:56000","vkLink":"$vkLink","provider":"vk","relaySource":"bogus"}}]"""
        val decoded = ServerJson.decodeList(raw).single()
        assertEquals("", decoded.client.relaySource)
    }
}
