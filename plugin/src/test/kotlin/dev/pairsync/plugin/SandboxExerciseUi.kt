package dev.pairsync.plugin

import com.intellij.ide.ui.LafManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ex.ToolWindowEx
import com.intellij.util.ui.JBUI
import dev.pairsync.plugin.settings.CustomizationJson
import dev.pairsync.plugin.settings.PairSyncSettings
import dev.pairsync.plugin.settings.Preferences
import java.awt.Component
import java.awt.Container
import java.awt.Window
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.*
import javax.swing.text.JTextComponent
import kotlinx.coroutines.*

internal class SandboxExerciseUi(
    private val project: Project, private val service: CollaborationService, private val root: Path, private val role: String,
) {
    private val host = role == "A"

    fun configureTheme() {
        val laf = LafManager.getInstance()
        laf.setCurrentLookAndFeel(checkNotNull(if (host) laf.defaultLightLaf else laf.defaultDarkLaf), true)
        laf.updateUI()
    }

    suspend fun disconnected(window: ToolWindow, form: JComponent) {
        show(window, form)
        component<JLabel>(form) { it.text == "Code together." }
        component<JTextField>(form) { it.name == "PairSync display name" }.text = if (host) "Sam Rivera" else "Alex Kim"
        if (!host && form.width > JBUI.scale(270)) (window as? ToolWindowEx)?.stretchWidth(JBUI.scale(270) - form.width)
        snapshot(window, form, "$role-disconnected.png")
    }

    suspend fun exercise(
        window: ToolWindow, form: JComponent, mark: suspend (String) -> Unit,
        waitFor: suspend (String) -> Unit, stage: (String) -> Unit,
    ) {
        val tabs = component<JTabbedPane>(form) { it.name == "PairSync navigation" }
        val editor = checkNotNull(FileEditorManager.getInstance(project).selectedTextEditor)
        val secondCaret = if (host) 8 else 11
        editor.caretModel.moveToOffset(secondCaret)
        if (!host) editor.selectionModel.setSelection(3, 25)
        mark("ui-ready")
        waitFor("ui-ready")
        tabs.selectedIndex = 0
        stage("rendering connected session")
        until { editor.inlayModel.getInlineElementsInRange(0, editor.document.textLength).any { it.renderer is RemoteCaretRenderer } }
        check(service.state.value.projectName == "rust-project")
        snapshot(window, form, "$role-session.png")
        tabs.selectedIndex = 1
        delay(150)
        snapshot(window, form, "$role-files.png")
        tabs.selectedIndex = 0

        if (host) {
            tabs.selectedIndex = 2
            stage("sending multiline chat")
            send(form, "Pairing update\n<plain text>")
            waitFor("ui-unread")
            until { transcriptText(form).contains("Received in RustRover") }
            snapshot(window, form, "A-chat.png")
            stage("opening settings and applying a customization preset")
            val previousWidth = editor.inlayModel.getInlineElementsInRange(0, editor.document.textLength)
                .first { it.renderer is RemoteCaretRenderer }.widthInPixels
            settings(form)
            stage("checking presence customization in the open editor")
            until {
                val carets = editor.inlayModel.getInlineElementsInRange(0, editor.document.textLength)
                    .filter { it.renderer is RemoteCaretRenderer }
                val selection = editor.markupModel.allHighlighters.firstOrNull { it.layer == HighlighterLayer.SELECTION - 1 }
                carets.any { it.widthInPixels == previousWidth + JBUI.scale(13) - JBUI.scale(10) } &&
                    selection?.getTextAttributes(editor.colorsScheme)?.backgroundColor?.alpha == 140
            }
            ApplicationManager.getApplication().saveSettings()
            val preferences = PairSyncSettings.get().getState()
            val bytes = CustomizationJson.export(preferences)
            check(CustomizationJson.decode(bytes, Preferences()).selectionOpacity == 55)
            withContext(Dispatchers.IO) { Files.write(root.resolve("A-customization.json"), bytes) }
            mark("settings-applied")
            waitFor("ui-chat-verified")
            stage("closing the active host project")
            mark("close-requested")
            ApplicationManager.getApplication().invokeLater {
                val closed = ProjectManager.getInstance().closeAndDispose(project)
                if (closed && project.isDisposed) Files.writeString(root.resolve("A-passed"), "project disposed")
                else Files.writeString(root.resolve("A-failed"), "project did not close")
            }
        } else {
            stage("checking the unread chat tab")
            until { tabs.getTitleAt(2) == "Chat (1)" }
            snapshot(window, form, "B-unread.png")
            mark("ui-unread")
            tabs.selectedIndex = 2
            stage("reading the multiline transcript")
            delay(150)
            snapshot(window, form, "B-chat-open.png")
            until { tabs.getTitleAt(2) == "Chat" && transcriptText(form).contains("Pairing update\n<plain text>") }
            stage("replying to chat")
            send(form, "Received in RustRover")
            snapshot(window, form, "B-chat.png")
            waitFor("settings-applied")
            component<JButton>(form) { it.text == "Clear local history" }.doClick()
            until { transcriptText(form).isEmpty() && service.state.value.chat.entries.isEmpty() }
            mark("ui-chat-verified")
            stage("waiting for host project closure")
            until { !service.state.value.busy && service.state.value.session == null }
            check(service.state.value.connection == "Session ended by host")
            check(service.state.value.presence.isEmpty() && service.state.value.chat.entries.isEmpty())
            for (pane in EditorFactory.getInstance().getEditors(editor.document, project)) {
                check(pane.inlayModel.getInlineElementsInRange(0, editor.document.textLength).none { it.renderer is RemoteCaretRenderer })
            }
        }
    }

    private suspend fun settings(form: JComponent) {
        val before = PairSyncSettings.get().getState()
        var screenshot: BufferedImage? = null
        var failure: Throwable? = null
        val timer = Timer(120, null)
        timer.addActionListener {
            val dialog = Window.getWindows().firstOrNull { window ->
                window.isShowing && descendants(window).any { it.name == "PairSync settings" }
            } ?: return@addActionListener
            timer.stop()
            try {
                val settings = component<JComponent>(dialog) { it.name == "PairSync settings" }
                val tabs = component<JTabbedPane>(settings) { it.indexOfTab("Appearance") >= 0 }
                tabs.selectedIndex = tabs.indexOfTab("Appearance")
                val palette = component<JComboBox<*>>(settings) { combo ->
                    (0 until combo.itemCount).any { combo.getItemAt(it) == "Nord-inspired" }
                }
                palette.selectedItem = "Nord-inspired"
                val accent = component<JTextField>(settings) { it.name == "Accent" }
                check(accent.text == "#88C0D0")
                accent.text = "#6168DB"
                val thickness = component<JFormattedTextField>(settings) {
                    it.accessibleContext.accessibleName == "Cursor thickness (logical px)"
                }
                thickness.text = "5"
                val opacity = component<JFormattedTextField>(settings) {
                    it.accessibleContext.accessibleName == "Selection opacity (%)"
                }
                opacity.text = "55"
                check(PairSyncSettings.get().getState() == before)
                screenshot = draw(dialog)
                component<JButton>(dialog) { it.text == "OK" }.doClick()
            } catch (error: Throwable) {
                failure = error
                dialog.dispose()
            }
        }
        timer.start()
        try {
            component<JButton>(form) { it.accessibleContext.accessibleName == "PairSync settings" }.doClick()
            until { screenshot != null || failure != null }
        } finally {
            timer.stop()
        }
        failure?.let { throw it }
        save("A-settings-preview.png", checkNotNull(screenshot))
        until {
            val saved = PairSyncSettings.get().getState()
            saved.accent == "#6168DB" && saved.second == "#A3BE8C" &&
                saved.cursorThickness == 5 && saved.selectionOpacity == 55
        }
    }

    private suspend fun send(form: JComponent, text: String) {
        val editor = component<JTextComponent>(form) { it.name == "PairSync message" }
        editor.text = text
        val sent = service.state.value.chat.accepted
        component<JButton>(form) { it.text == "Send" }.doClick()
        until { service.state.value.chat.accepted > sent && editor.text.isEmpty() }
    }

    private fun transcriptText(form: JComponent): String {
        val document = component<JTextPane>(form) { it.name == "PairSync transcript" }.document
        return document.getText(0, document.length)
    }

    private fun draw(component: Component): BufferedImage {
        check(component.isShowing && component.width > 0 && component.height > 0)
        val image = BufferedImage(component.width, component.height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try { component.printAll(graphics) } finally { graphics.dispose() }
        return image
    }

    private suspend fun save(name: String, image: BufferedImage) = withContext(Dispatchers.IO) {
        check(ImageIO.write(image, "png", root.resolve(name).toFile()))
    }

    private suspend fun show(window: ToolWindow, form: JComponent) {
        withTimeout(45_000) {
            while (!form.isShowing || form.width <= 170 || form.height <= 100) {
                if (!window.isVisible) window.show()
                delay(100)
            }
        }
    }

    private suspend fun snapshot(window: ToolWindow, form: JComponent, name: String) {
        show(window, form)
        save(name, draw(form))
    }

    private suspend fun until(condition: () -> Boolean) {
        withTimeout(45_000) { while (!condition()) delay(75) }
    }

    private fun descendants(root: Component): Sequence<Component> = sequence {
        yield(root)
        if (root is Container) root.components.forEach { yieldAll(descendants(it)) }
    }

    private inline fun <reified T : Component> component(root: Component, predicate: (T) -> Boolean): T =
        descendants(root).filterIsInstance<T>().first(predicate)
}

