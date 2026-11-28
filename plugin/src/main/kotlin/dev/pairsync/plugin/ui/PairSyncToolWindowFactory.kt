package dev.pairsync.plugin.ui

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.*
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.dsl.builder.panel
import dev.pairsync.plugin.CollaborationService
import kotlinx.coroutines.*
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JPasswordField

class PairSyncToolWindowFactory : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val service = project.service<CollaborationService>()
        val relay = JBTextField("ws://127.0.0.1:8080/ws", 24)
        val name = JBTextField(System.getProperty("user.name", "Developer"), 18)
        val token = JPasswordField(24)
        val status = JBLabel()
        val room = JBLabel()
        val participants = JBList<String>()
        val document = JBLabel()
        val create = JButton("Create session")
        val join = JButton("Join session")
        val copy = JButton("Copy invitation")
        val leave = JButton("Leave session")
        val share = JButton()
        create.addActionListener { service.connect(relay.text, name.text, null) }
        join.addActionListener {
            service.connect(relay.text, name.text, String(token.password))
            token.text = ""
        }
        copy.addActionListener { service.invitation()?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) } }
        share.addActionListener { service.shareActive() }
        leave.addActionListener { service.leave() }
        val form = panel {
            row("Relay URL") { cell(relay) }
            row("Display name") { cell(name) }
            row("Invitation") { cell(token) }
            row { cell(create); cell(join) }
            row { cell(copy); cell(leave) }
            row { cell(status) }
            row { cell(room) }
            row("Participants") { cell(participants) }
            row { cell(share) }
            row { cell(document) }
        }
        val content = ContentFactory.getInstance().createContent(JBScrollPane(form), "", false)
        val ui = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        content.setDisposer { ui.cancel() }
        ui.launch {
            service.state.collect { state ->
                create.isEnabled = !state.busy
                join.isEnabled = !state.busy
                leave.isEnabled = state.busy
                share.isEnabled = state.session != null
                copy.isEnabled = state.host
                share.text = if (state.host) "Share active file" else "Synchronize active file"
                status.text = state.connection
                room.text = state.session?.let { "Session ${it.id.value}" } ?: ""
                participants.setListData(state.session?.participants?.values.orEmpty().map { it.displayName }.toTypedArray())
                document.text = state.document
            }
        }
        toolWindow.contentManager.addContent(content)
    }
}

