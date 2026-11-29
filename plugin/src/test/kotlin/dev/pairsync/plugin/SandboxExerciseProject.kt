package dev.pairsync.plugin

import com.intellij.openapi.application.EDT
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBTextField
import dev.pairsync.protocol.ProjectEntry
import kotlinx.coroutines.*
import java.awt.Component
import java.awt.Container
import java.awt.Dialog
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.DataFlavor
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JButton
import javax.swing.JPasswordField
import javax.swing.JTabbedPane
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.TreePath
import javax.swing.Timer
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Exercises the built plugin through two separate RustRover processes. */
class SandboxExerciseProject : ProjectActivity {
    override suspend fun execute(project: Project) {
        val presenceRole = System.getProperty("pairsync.presenceExercise")
        val uiRole = System.getProperty("pairsync.uiExercise")
        val restartRole = System.getProperty("pairsync.uiRestart")
        val role = presenceRole ?: uiRole ?: restartRole ?: System.getProperty("pairsync.projectExercise") ?: return
        val lobby = Path.of(checkNotNull(project.basePath))
        if (lobby.fileName.toString() != "rust-project" || lobby.parent.fileName.toString() != role) return
        val exchange = lobby.parent.parent
        if (restartRole != null) {
            val value = dev.pairsync.plugin.settings.PairSyncSettings.get().getState()
            check(value.accent == "#6168DB" && value.cursorThickness == 5 && value.selectionOpacity == 55)
            withContext(Dispatchers.IO) { Files.writeString(exchange.resolve("$role-restart-passed"), "restored IDE settings") }
            return
        }
        val host = role == "A"
        val peer = if (host) "B" else "A"
        val root = if (host) lobby else lobby.parent.resolve("workspace")
        val service = project.service<CollaborationService>()
        var stage = "startup"
        suspend fun mark(step: String) = withContext(Dispatchers.IO) {
            Files.writeString(exchange.resolve("$role-$step"), step)
        }
        suspend fun waitFor(step: String) {
            while (!withContext(Dispatchers.IO) { Files.exists(exchange.resolve("$peer-$step")) }) delay(100)
        }
        fun controls(c: Component): Sequence<Component> = sequence {
            yield(c)
            if (c is Container) c.components.forEach { yieldAll(controls(it)) }
        }
        try {
            withTimeout(5.minutes) {
                withContext(Dispatchers.EDT) {
                    val ui = if (uiRole != null) SandboxExerciseUi(project, service, exchange, role) else null
                    ui?.configureTheme()
                    val window = checkNotNull(ToolWindowManager.getInstance(project).getToolWindow("PairSync"))
                    window.show()
                    while (window.contentManager.contentCount == 0) delay(100)
                    val form = window.contentManager.getContent(0)!!.component
                    ui?.disconnected(window, form)
                    suspend fun click(text: String) {
                        stage = text
                        val nav = controls(form).filterIsInstance<JTabbedPane>().first { it.name == "PairSync navigation" }
                        when (text) {
                            "Share project", "Review and publish project changes", "Initialize workspace",
                            "Apply project changes", "Open shared file" -> nav.selectedIndex = 1
                            "Follow participant", "Stop following" -> nav.selectedIndex = 0
                        }
                        while (true) {
                            val button = controls(form).filterIsInstance<JButton>().firstOrNull { it.text == text && it.isEnabled }
                            if (button != null && Window.getWindows().filterIsInstance<Dialog>().none { it.isShowing && it.isModal }) {
                                button.doClick()
                                return
                            }
                            delay(100)
                        }
                    }
                    val editorManager = FileEditorManager.getInstance(project)
                    val documents = FileDocumentManager.getInstance()
                    fun vfs(path: String) = checkNotNull(LocalFileSystem.getInstance().findFileByNioFile(root.resolve(path)))
                    suspend fun ready(path: String, revision: Int) {
                        stage = "waiting for $path at r$revision"
                        while (!service.state.value.documents[path].orEmpty().endsWith("READY (r$revision)")) {
                            val view = service.state.value
                            check(view.busy && view.documents[path]?.startsWith("Out of sync") != true) { view.documents[path].orEmpty() }
                            delay(100)
                        }
                    }
                    suspend fun open(path: String, revision: Int): com.intellij.openapi.editor.Document {
                        val tree = controls(form).filterIsInstance<JTree>().first { it.name == "PairSync manifest" }
                        val rootNode = tree.model.root as DefaultMutableTreeNode
                        val node = rootNode.depthFirstEnumeration().asSequence().filterIsInstance<DefaultMutableTreeNode>()
                            .first { (it.userObject as? ProjectEntry)?.path == path }
                        val selected = TreePath(node.path)
                        tree.selectionPath = selected
                        tree.scrollPathToVisible(selected)
                        click("Open shared file")
                        ready(path, revision)
                        return checkNotNull(documents.getDocument(vfs(path)))
                    }
                    suspend fun publish(button: String, revision: Int) {
                        val timer = Timer(100) {
                            Window.getWindows().filter { it.isShowing }.asSequence().flatMap(::controls)
                                .filterIsInstance<JButton>().firstOrNull { it.text == "Publish Manifest" && it.isEnabled }?.doClick()
                        }
                        timer.start()
                        try {
                            val previous = service.state.value.projectStatus
                            click(button)
                            if (withTimeoutOrNull(3.seconds) {
                                    while (service.state.value.projectStatus == previous &&
                                        service.state.value.manifest.revision != revision) delay(100)
                                    true
                                } == null) click(button)
                            while (service.state.value.manifest.revision != revision || service.state.value.projectBusy) {
                                val view = service.state.value
                                check(!view.projectStatus.startsWith("Project operation failed")) { view.projectStatus }
                                if (!view.projectBusy && view.projectStatus == "Project sharing cancelled") click(button)
                                delay(100)
                            }
                        } finally {
                            timer.stop()
                        }
                    }
                    val main = "src/main.rs"
                    val second = "src/second.rs"
                    if (host) {
                        click("Create session")
                        publish("Share project", 1)
                        withContext(Dispatchers.IO) {
                            Files.writeString(exchange.resolve("A-published"), checkNotNull(service.state.value.session).id.value.toString())
                        }
                        waitFor("ready-for-invitation")
                        withTimeout(30.seconds) {
                            do {
                                click("Copy invitation")
                                delay(500)
                            } while (!withContext(Dispatchers.IO) { Files.exists(exchange.resolve("B-invitation-read")) })
                        }
                        // Wait for the guest to open first to exercise lazy genesis.
                        waitFor("workspace-open")
                    } else {
                        waitFor("published")
                        stage = "reading copied invitation"
                        val sessionId = withContext(Dispatchers.IO) { Files.readString(exchange.resolve("A-published")) }
                        mark("ready-for-invitation")
                        val invitation = withTimeout(30.seconds) {
                            var copied: String? = null
                            while (copied == null) {
                                copied = runCatching {
                                    Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
                                }.getOrNull()?.takeIf { it.substringBefore('.') == sessionId }
                                if (copied == null) delay(100)
                            }
                            copied
                        }
                        controls(form).filterIsInstance<JPasswordField>().single().text = invitation
                        mark("invitation-read")
                        click("Join session")
                        controls(form).filterIsInstance<JBTextField>()
                            .first { it.name == "PairSync workspace destination" }.text = root.toString()
                        click("Initialize workspace")
                        while (!service.state.value.workspaceReady) delay(100)
                        check(withContext(Dispatchers.IO) {
                            Files.readAllBytes(root.resolve("data.bin")).contentEquals(ByteArray(256) { it.toByte() }) &&
                                Files.exists(root.resolve("Cargo.toml"))
                        })
                        open(main, 0)
                        open(second, 0)
                        mark("workspace-open")
                    }
                    val firstDoc = open(main, 0)
                    val secondDoc = open(second, 0)
                    if (ui != null) {
                        open(main, 0)
                        while (editorManager.selectedFiles.firstOrNull() != vfs(main)) delay(50)
                        ui.exercise(window, form, ::mark, ::waitFor) { stage = it }
                        if (!host) mark("passed")
                        return@withContext
                    }
                    if (presenceRole != null) {
                        open(main, 0)
                        while (editorManager.selectedFiles.firstOrNull() != vfs(main)) delay(50)
                        SandboxExercisePresence(project, editorManager, service, exchange, role, host).run(
                            vfs(main), vfs(second), click = ::click, controls = { controls(form) },
                            mark = ::mark, waitFor = ::waitFor, stage = { stage = it },
                        )
                        mark("passed")
                        return@withContext
                    }
                    fun append(doc: com.intellij.openapi.editor.Document, text: String) {
                        WriteCommandAction.writeCommandAction(project).withName("PairSync demo edit").run<RuntimeException> {
                            doc.insertString(doc.textLength, text)
                        }
                    }
                    mark("different-files")
                    waitFor("different-files")
                    if (host) append(firstDoc, "// host's first file edit\n") else append(secondDoc, "// guest's second file edit\n")
                    ready(main, 1)
                    ready(second, 1)
                    check(firstDoc.text.endsWith("// host's first file edit\n"))
                    check(secondDoc.text.endsWith("// guest's second file edit\n"))
                    mark("same-file")
                    waitFor("same-file")
                    if (host) WriteCommandAction.writeCommandAction(project).run<RuntimeException> {
                        firstDoc.insertString(0, "// host prefix\n")
                    } else append(firstDoc, "// guest suffix\n")
                    ready(main, 3)
                    check(firstDoc.text.startsWith("// host prefix\n") && firstDoc.text.endsWith("// guest suffix\n"))
                    val secondText = secondDoc.text
                    documents.saveDocument(firstDoc)
                    documents.saveDocument(secondDoc)
                    editorManager.closeFile(vfs(second))
                    while (second in service.state.value.documents) delay(100)
                    mark("saved")
                    waitFor("saved")
                    val renamed = "src/renamed.rs"
                    if (host) {
                        WriteCommandAction.writeCommandAction(project).withName("Rename shared demo file").run<RuntimeException> {
                            vfs(second).rename(this, "renamed.rs")
                        }
                        publish("Review and publish project changes", 2)
                    } else {
                        click("Apply project changes")
                        while (service.state.value.workspaceRevision != 2) delay(100)
                        check(withContext(Dispatchers.IO) { Files.notExists(root.resolve(second)) })
                    }
                    check(open(renamed, 1).text == secondText)
                    mark("converged")
                    waitFor("converged")
                    if (host) click("Leave session")
                    while (service.state.value.busy) delay(100)
                    check(service.state.value.documents.isEmpty())
                    mark("passed")
                }
            }
        } catch (error: Throwable) {
            if (uiRole != null && host && project.isDisposed && error is CancellationException) return
            withContext(NonCancellable + Dispatchers.IO) {
                val view = service.state.value
                Files.writeString(exchange.resolve("$role-failed"),
                    "$stage: ${view.connection}, ${view.projectStatus}, ${view.documents}; ${error.javaClass.simpleName}: ${error.message}")
            }
            throw error
        }
    }
}
