package dev.pairsync.plugin

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.ColorUtil
import java.awt.Color
import java.awt.Component
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal class SandboxExercisePresence(
    private val project: Project,
    private val editors: FileEditorManager,
    private val service: CollaborationService,
    private val exchange: Path,
    private val role: String,
    private val host: Boolean,
) {
    suspend fun run(
        main: VirtualFile,
        second: VirtualFile,
        click: suspend (String) -> Unit,
        controls: () -> Sequence<Component>,
        mark: suspend (String) -> Unit,
        waitFor: suspend (String) -> Unit,
        stage: (String) -> Unit,
    ) {
        val editor = checkNotNull(editors.selectedTextEditor)
        val colors = EditorColorsManager.getInstance()
        val useDarkScheme = !host
        if (ColorUtil.isDark(editor.colorsScheme.defaultBackground) != useDarkScheme) {
            colors.setGlobalScheme(colors.allSchemes.first { ColorUtil.isDark(it.defaultBackground) == useDarkScheme })
            until { ColorUtil.isDark(editor.colorsScheme.defaultBackground) == useDarkScheme }
        }
        val remote = checkNotNull(service.state.value.session).participants.values.single { it.id != service.state.value.selfId }
        val color = participantColor(remote, editor.colorsScheme.defaultBackground)
        val start = 2
        val end = editor.document.getLineEndOffset(2)
        val cursor = 8
        val prefix = "// prefix\n"
        mark("presence-main-open")
        waitFor("presence-main-open")

        if (host) {
            editor.caretModel.moveToOffset(cursor)
            waitFor("cursor-painted")
            stage("rendering the multiline selection")
            until { selections(editor).any { it.startOffset == start && it.endOffset == end } }
            val tint = Color(color.red, color.green, color.blue, 62)
            val background = editor.colorsScheme.defaultBackground
            val blended = Color(
                (tint.red * tint.alpha + background.red * (255 - tint.alpha)) / 255,
                (tint.green * tint.alpha + background.green * (255 - tint.alpha)) / 255,
                (tint.blue * tint.alpha + background.blue * (255 - tint.alpha)) / 255,
            )
            assertPainted(editor, blended, "selection", 24)
            WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(0, prefix) }
            until { selections(editor).any { it.startOffset == start + prefix.length && it.endOffset == end + prefix.length } }
            waitFor("cursor-shifted")
            val target = select(second)
            target.caretModel.moveToOffset(target.document.getLineStartOffset(130))
            waitFor("follow-opened")
            target.caretModel.moveToOffset(target.document.getLineStartOffset(65))
            waitFor("follow-scrolled")
            select(main)
            mark("switched-while-following")
            waitFor("follow-switched")
            waitFor("follow-stopped")
            select(second)
            mark("switched-back")
            waitFor("stop-confirmed")
            click("Leave session")
        } else {
            stage("rendering the remote caret")
            until { carets(editor).any { it.offset == cursor } }
            assertPainted(editor, color, "caret", 8)
            mark("cursor-painted")
            editor.caretModel.moveToOffset(end)
            editor.selectionModel.setSelection(start, end)
            stage("tracking the caret through an insertion")
            until { editor.document.text.startsWith(prefix) && carets(editor).any { it.offset == cursor + prefix.length } }
            mark("cursor-shifted")
            editors.closeFile(second)
            stage("observing the remote file switch")
            until {
                val view = service.state.value
                view.presence[remote.id]?.let { view.presencePaths[it.documentId] == "src/second.rs" } == true &&
                    carets(editor).isEmpty()
            }
            val list = controls().filterIsInstance<JList<*>>().single { it.name == "PairSync participants" }
            list.selectedIndex = 0
            click("Follow participant")
            stage("following the remote file and viewport")
            until { editors.selectedFiles.firstOrNull() == second && visibleLine(130) }
            val followed = checkNotNull(editors.selectedTextEditor)
            val localCaret = followed.caretModel.offset
            val localSelection = followed.selectionModel.selectionStart to followed.selectionModel.selectionEnd
            mark("follow-opened")
            until { visibleLine(65) && !visibleLine(130) }
            check(followed.caretModel.offset == localCaret)
            check(localSelection == (followed.selectionModel.selectionStart to followed.selectionModel.selectionEnd))
            mark("follow-scrolled")
            stage("following a subsequent file switch")
            waitFor("switched-while-following")
            until { editors.selectedFiles.firstOrNull() == main }
            check(service.state.value.following == remote.id)
            mark("follow-switched")
            click("Stop following")
            check(service.state.value.following == null)
            mark("follow-stopped")
            waitFor("switched-back")
            until {
                val view = service.state.value
                view.presence[remote.id]?.let { view.presencePaths[it.documentId] == "src/second.rs" } == true
            }
            check(editors.selectedFiles.firstOrNull() == main)
            mark("stop-confirmed")
        }

        stage("clearing editor presence on departure")
        until { !service.state.value.busy }
        check(service.state.value.presence.isEmpty())
        check(service.state.value.following == null)
        check(carets(editor).isEmpty() && selections(editor).isEmpty())
        editors.selectedTextEditor?.let { check(carets(it).isEmpty() && selections(it).isEmpty()) }
    }

    private suspend fun select(file: VirtualFile): Editor {
        editors.openFile(file, FileEditorOpenRequest.withFocus(false))
        return checkNotNull(editors.selectedTextEditor).also {
            check(editors.selectedFiles.firstOrNull() == file)
        }
    }

    private fun visibleLine(line: Int): Boolean {
        val editor = editors.selectedTextEditor ?: return false
        val y = editor.logicalPositionToXY(com.intellij.openapi.editor.LogicalPosition(line, 0)).y
        val area = editor.scrollingModel.visibleArea
        return y >= area.y && y + editor.lineHeight <= area.y + area.height
    }

    private fun carets(editor: Editor): List<Inlay<*>> =
        editor.inlayModel.getInlineElementsInRange(0, editor.document.textLength)
            .filter { it.renderer is RemoteCaretRenderer }

    private fun selections(editor: Editor): List<RangeHighlighter> =
        editor.markupModel.allHighlighters.filter { it.layer == HighlighterLayer.SELECTION - 1 }

    private suspend fun assertPainted(editor: Editor, expected: Color, name: String, minPixels: Int) {
        val component = editor.contentComponent
        val area = editor.scrollingModel.visibleArea
        check(component.isShowing && area.width > 0 && area.height > 0)
        val image = BufferedImage(area.width, area.height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.translate(-area.x, -area.y)
            component.paint(graphics)
        } finally {
            graphics.dispose()
        }
        withContext(Dispatchers.IO) {
            ImageIO.write(image, "png", exchange.resolve("$role-$name.png").toFile())
            var matching = 0
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val pixel = Color(image.getRGB(x, y))
                if (kotlin.math.abs(expected.red - pixel.red) <= 2 &&
                    kotlin.math.abs(expected.green - pixel.green) <= 2 &&
                    kotlin.math.abs(expected.blue - pixel.blue) <= 2
                ) matching++
            }
            check(matching >= minPixels) { "Expected $name color $expected in the painted editor, found $matching pixels" }
        }
    }

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(50)
    }
}
