package dev.pairsync.plugin

import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.FileEditorOpenRequest
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindowManager
import kotlinx.coroutines.*
import java.awt.Component
import java.awt.Container
import java.awt.datatransfer.DataFlavor
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JPasswordField
import javax.swing.JTabbedPane
import kotlin.time.Duration.Companion.minutes

/** Optional test plugin installed only in fresh demo sandboxes. Drives production tool window actions. */
class SandboxExercise : ProjectActivity {
    override suspend fun execute(project: Project) {
        val role = System.getProperty("pairsync.exercise") ?: return
        val root = Path.of(checkNotNull(project.basePath))
        if (root.fileName.toString() != "rust-project" || root.parent.fileName.toString() != role) return
        val exchange = root.parent.parent
        var stage = "opening editor"
        suspend fun mark(step: String) = withContext(Dispatchers.IO) {
            Files.writeString(exchange.resolve("$role-$step"), step)
        }
        suspend fun waitFor(step: String) {
            while (!withContext(Dispatchers.IO) { Files.exists(exchange.resolve(step)) }) delay(100)
        }
        try {
            withTimeout(5.minutes) {
                withContext(Dispatchers.EDT) {
                    val file = checkNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("src/main.rs")))
                    val editors = FileEditorManager.getInstance(project)
                    val doc = checkNotNull(editors.openTextEditor(OpenFileDescriptor(project, file), FileEditorOpenRequest.withFocus(true))).document
                    val original = doc.text
                    val window = checkNotNull(ToolWindowManager.getInstance(project).getToolWindow("PairSync"))
                    window.show()
                    while (window.contentManager.contentCount == 0) delay(100)
                    val form = window.contentManager.getContent(0)!!.component
                    val service = project.service<CollaborationService>()
                    fun controls(c: Component): Sequence<Component> = sequence {
                        yield(c)
                        if (c is Container) c.components.forEach { yieldAll(controls(it)) }
                    }
                    suspend fun click(text: String) {
                        stage = text
                        if (text == "Share active file" || text == "Synchronize active file") {
                            controls(form).filterIsInstance<JTabbedPane>().first { it.name == "PairSync navigation" }.selectedIndex = 1
                        }
                        while (true) {
                            val button = controls(form).filterIsInstance<JButton>().firstOrNull { it.text == text && it.isEnabled }
                            if (button != null) {
                                if (text == "Share active file" || text == "Synchronize active file") {
                                    editors.openTextEditor(OpenFileDescriptor(project, file), FileEditorOpenRequest.withFocus(true))
                                }
                                button.doClick()
                                mark(text.replace(' ', '-'))
                                return
                            }
                            val status = service.state.value
                            check(status.busy || text == "Create session" || text == "Join session") { status.connection }
                            delay(100)
                        }
                    }
                    suspend fun ready(revision: Int) {
                        stage = "waiting for revision $revision"
                        while (!service.state.value.document.endsWith("READY (r$revision)")) {
                            val view = service.state.value
                            check(view.busy && !view.document.startsWith("Out of sync")) { "${view.connection}, ${view.document}" }
                            delay(100)
                        }
                    }
                    fun append(text: String) {
                        WriteCommandAction.writeCommandAction(project).withName("Demo edit").run<RuntimeException> {
                            doc.insertString(doc.textLength, text)
                        }
                    }
                    if (role == "A") {
                        click("Create session")
                        click("Copy invitation")
                        click("Share active file")
                        ready(0)
                        mark("shared")
                        waitFor("B-attached")
                        append("// from A\n")
                    } else {
                        waitFor("A-shared")
                        controls(form).filterIsInstance<JPasswordField>().single().text =
                            checkNotNull(CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
                        click("Join session")
                        click("Synchronize active file")
                        ready(0)
                        mark("attached")
                        ready(1)
                        check(doc.text == original + "// from A\n")
                        append("// from B\n")
                    }
                    ready(2)
                    val baseline = original + "// from A\n// from B\n"
                    check(doc.text == baseline)
                    mark("concurrent")
                    waitFor(if (role == "A") "B-concurrent" else "A-concurrent")
                    if (role == "A") {
                        WriteCommandAction.writeCommandAction(project).withName("Demo prefix").run<RuntimeException> {
                            doc.insertString(0, "// prefix\n")
                        }
                    } else append("// suffix\n")
                    ready(4)
                    check(doc.text == "// prefix\n" + baseline + "// suffix\n")
                    FileDocumentManager.getInstance().saveDocument(doc)
                    if (role == "B") {
                        editors.closeFile(file)
                        while (service.state.value.document != "Shared file closed") delay(100)
                        val reopened = checkNotNull(editors.openTextEditor(
                            OpenFileDescriptor(project, file), FileEditorOpenRequest.withFocus(true)
                        ))
                        ready(4)
                        check(reopened.document.text == doc.text)
                    }
                    mark("converged")
                    waitFor(if (role == "A") "B-converged" else "A-converged")
                    if (role == "A") click("Leave session")
                    while (service.state.value.busy) delay(100)
                    mark("passed")
                }
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                val state = project.service<CollaborationService>().state.value
                Files.writeString(exchange.resolve("$role-failed"), "$stage: ${state.connection}, ${state.document}; ${error.javaClass.simpleName}")
            }
            throw error
        }
    }
}

