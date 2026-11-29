package dev.pairsync.plugin

import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import dev.pairsync.plugin.settings.*
import java.awt.Component
import java.awt.Container
import javax.swing.JButton
import javax.swing.JTextField

class Phase8SettingsTest : BasePlatformTestCase() {
    fun testSettingsDefaultsPaletteAndXmlRestoration() {
        val defaults = Preferences()
        assertEquals("#9275ED", defaults.accent)
        assertEquals(2, defaults.cursorThickness)
        assertEquals(25, defaults.selectionOpacity)
        assertTrue(defaults.enterSends)
        assertTrue(defaults.chatTimestamps)
        assertFalse(defaults.chatNotify)
        assertFalse(defaults.chatSound)
        assertEquals(200, defaults.chatHistory)
        val altered = defaults.withPalette(Palette.NORD).copy(second = "#102030", displayName = "Pairing",
            cursorThickness = 5, selectionOpacity = 58, relayUrl = "wss://test.example/ws", chatNotify = true)
        val element = XmlSerializer.serialize(altered)
        val service = PairSyncSettings()
        service.loadState(XmlSerializer.deserialize(element, Preferences::class.java))
        assertEquals(altered, service.getState())
        assertEquals("#88C0D0", altered.accent)
        assertEquals("#102030", altered.second)
        assertEquals("#B48EAD", altered.third)
        assertEquals(setOf("src/generated", "notes.md"), exclusions("src/generated;notes.md"))
        assertTrue(isSharingExcluded("src/generated/file.rs", exclusions("src/generated")))
        assertFalse(isSharingExcluded("src/generated-other/file.rs", exclusions("src/generated")))
    }

    fun testCustomizationExportAllowlistAndMalformedValues() {
        val settings = Preferences(displayName = "private identity", relayUrl = "wss://private.example/ws",
            chatHistory = 25, publishPresence = false, personalColor = "#AABBCC",
            cursorThickness = 5, selectionOpacity = 65).withPalette(Palette.DRACULA)
        val exported = CustomizationJson.export(settings)
        assertFalse(exported.decodeToString().contains("private"))
        assertFalse(exported.decodeToString().contains("chat"))
        assertFalse(exported.decodeToString().contains("relay"))
        assertFalse(exported.decodeToString().contains("publishPresence"))
        val restored = CustomizationJson.decode(exported, Preferences())
        assertEquals(Preferences().withPalette(Palette.DRACULA).copy(cursorThickness = 5, selectionOpacity = 65), restored)
        for (bad in listOf(
            "{", "[]", "{}", "{\"version\":2}", "{\"version\":1,\"version\":1}",
            "{\"version\":1,\"accent\":\"#12XY23\"}", "{\"version\":1,\"cursorThickness\":6}",
            "{\"version\":1,\"selectionOpacity\":4}", "{\"version\":1,\"showLabels\":\"true\"}",
            "{\"version\":1,\"relayUrl\":\"ws://private.example\"}",
        )) assertTrue("Accepted $bad", runCatching { CustomizationJson.decode(bad.toByteArray(), Preferences()) }.isFailure)
        assertTrue(runCatching { CustomizationJson.decode(ByteArray(CustomizationJson.MAX_BYTES + 1), Preferences()) }.isFailure)
        assertTrue(runCatching { validateRelayUrl("wss://name:password@example.test/ws") }.isFailure)
        assertTrue(runCatching { validateRelayUrl("wss://example.test/ws?secret") }.isFailure)
        assertTrue(runCatching { colorFromHex("#12") }.isFailure)
    }

    fun testSettingsDraftApplyCancelAndRestoreCategory() {
        val global = PairSyncSettings.get()
        val local = project.service<PairSyncProjectSettings>()
        val previous = global.getState()
        val previousProject = local.getState()
        val settings = PairSyncConfigurable(project)
        fun descendants(component: Component): Sequence<Component> = sequence {
            yield(component)
            if (component is Container) component.components.forEach { yieldAll(descendants(it)) }
        }
        try {
            global.apply(Preferences())
            val screen = settings.createComponent()
            val accent = descendants(screen).filterIsInstance<JTextField>().first { it.name == "Accent" }
            accent.text = "#117733"
            assertTrue(settings.isModified)
            assertEquals("#9275ED", global.getState().accent)
            settings.reset()
            assertEquals("#9275ED", accent.text)
            accent.text = "#117733"
            settings.apply()
            assertEquals("#117733", global.getState().accent)
            assertFalse(settings.isModified)
            val restore = descendants(screen).filterIsInstance<JButton>().first { it.text == "Restore Appearance defaults" }
            restore.doClick()
            assertEquals("#9275ED", accent.text)
            assertEquals("#117733", global.getState().accent)
            settings.disposeUIResources()
            assertEquals("#117733", global.getState().accent)
        } finally {
            settings.disposeUIResources()
            global.apply(previous)
            local.loadState(previousProject)
        }
    }
}

