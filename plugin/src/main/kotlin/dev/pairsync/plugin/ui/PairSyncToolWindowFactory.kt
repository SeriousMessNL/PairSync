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
import com.intellij.ui.dsl.builder.AlignX
import dev.pairsync.plugin.CollaborationService
import dev.pairsync.plugin.participantColor
import dev.pairsync.plugin.presenceName
import dev.pairsync.core.model.Participant
import dev.pairsync.protocol.ProjectEntry
import dev.pairsync.protocol.ProjectEntryKind
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import javax.swing.ListSelectionModel
import javax.swing.DefaultListCellRenderer
import javax.swing.JList
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import kotlinx.coroutines.*
import java.awt.datatransfer.StringSelection
import javax.swing.JButton
import javax.swing.JPasswordField
import com.intellij.util.ui.ColorIcon

class PairSyncToolWindowFactory : ToolWindowFactory {
    private data class ParticipantRow(val participant: Participant, val description: String, val canFollow: Boolean)

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val service = project.service<CollaborationService>()
        val relay = JBTextField("ws://127.0.0.1:8080/ws", 16)
        val name = JBTextField(System.getProperty("user.name", "Developer"), 16)
        val token = JPasswordField(16)
        val status = JBLabel()
        val room = JBLabel()
        val participants = JBList<ParticipantRow>()
        participants.name = "PairSync participants"
        participants.selectionMode = ListSelectionModel.SINGLE_SELECTION
        participants.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>, value: Any?, index: Int,
                selected: Boolean, focus: Boolean): java.awt.Component {
                super.getListCellRendererComponent(list, "", index, selected, focus)
                val row = value as? ParticipantRow ?: return this
                putClientProperty("html.disable", true)
                text = row.description
                icon = ColorIcon(10, participantColor(row.participant, background))
                return this
            }
        }
        val follow = JButton("Follow participant")
        val stopFollowing = JButton("Stop following")
        val document = JBLabel()
        val create = JButton("Create session")
        val join = JButton("Join session")
        val copy = JButton("Copy invitation")
        val leave = JButton("Leave session")
        val share = JButton()
        val includes = JBTextField(16)
        val destination = JBTextField(16)
        val publish = JButton("Share project")
        val initialize = JButton("Initialize workspace")
        val choose = JButton("Choose directory")
        val apply = JButton("Apply project changes")
        val cancel = JButton("Cancel project operation")
        val open = JButton("Open shared file")
        val projectStatus = JBTextArea(2, 16).apply {
            isEditable = false
            isOpaque = false
            lineWrap = true
            wrapStyleWord = true
            border = null
        }
        val manifestLabel = JBLabel()
        val files = JBList<ProjectEntry>()
        files.visibleRowCount = 8
        files.selectionMode = ListSelectionModel.SINGLE_SELECTION
        files.cellRenderer = object : DefaultListCellRenderer() {
            override fun getListCellRendererComponent(list: JList<*>, value: Any?, index: Int,
                selected: Boolean, focus: Boolean): java.awt.Component {
                super.getListCellRendererComponent(list, value, index, selected, focus)
                val entry = value as? ProjectEntry
                text = if (entry == null) "" else {
                    val suffix = if (entry.kind == ProjectEntryKind.DIRECTORY) "/" else " · ${entry.bytes} bytes"
                    val sync = service.state.value.documents[entry.path]?.substringAfter(" — ")
                    entry.path + suffix + (sync?.let { " · $it" } ?: "")
                }
                return this
            }
        }
        publish.addActionListener { service.publishProject(includes.text) }
        initialize.addActionListener {
            if (destination.text.isNotBlank()) service.initializeWorkspaceAt(destination.text.trim())
        }
        choose.addActionListener {
            val descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor()
                .withTitle("Choose Empty Workspace Directory")
            com.intellij.openapi.fileChooser.FileChooser.chooseFile(descriptor, project, null) {
                destination.text = it.path
            }
        }
        apply.addActionListener { service.applyProjectChanges() }
        cancel.addActionListener { service.cancelProjectWork() }
        open.addActionListener { files.selectedValue?.let(service::openProjectEntry) }
        files.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (event.clickCount == 2 && open.isEnabled) open.doClick()
            }
        })
        create.addActionListener { service.connect(relay.text, name.text, null) }
        join.addActionListener {
            service.connect(relay.text, name.text, String(token.password))
            token.text = ""
        }
        copy.addActionListener { service.invitation()?.let { CopyPasteManager.getInstance().setContents(StringSelection(it)) } }
        share.addActionListener { service.shareActive() }
        leave.addActionListener { service.leave() }
        follow.addActionListener { participants.selectedValue?.let { service.followParticipant(it.participant.id) } }
        stopFollowing.addActionListener { service.followParticipant(null) }
        val form = panel {
            row { label("Relay URL") }
            row { cell(relay).resizableColumn().align(AlignX.FILL) }
            row { label("Display name") }
            row { cell(name).resizableColumn().align(AlignX.FILL) }
            row { label("Invitation") }
            row { cell(token).resizableColumn().align(AlignX.FILL) }
            row { cell(create); cell(join) }
            row { cell(copy); cell(leave) }
            row { cell(status) }
            row { cell(room) }
            row { label("Participants") }
            row { cell(participants).resizableColumn().align(AlignX.FILL) }
            row { cell(follow); cell(stopFollowing) }
            row { cell(share) }
            row { cell(document) }
            row { label("Include paths (semicolon separated)") }
            row { cell(includes).resizableColumn().align(AlignX.FILL) }
            row { cell(publish) }
            row { cell(manifestLabel) }
            row { cell(JBScrollPane(files)).resizableColumn().align(AlignX.FILL) }
            row { cell(open) }
            row { label("Workspace destination") }
            row { cell(destination).resizableColumn().align(AlignX.FILL) }
            row { cell(choose) }
            row { cell(initialize) }
            row { cell(apply) }
            row { cell(cancel) }
            row { cell(projectStatus).resizableColumn().align(AlignX.FILL) }
        }
        val content = ContentFactory.getInstance().createContent(JBScrollPane(form), "", false)
        val ui = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        content.setDisposer { ui.cancel() }
        var shown = emptyList<ProjectEntry>()
        var shownParticipants = emptyList<ParticipantRow>()
        fun updateFollow() {
            val following = service.state.value.following
            val selected = participants.selectedValue
            follow.isEnabled = selected?.canFollow == true && selected.participant.id != following
            stopFollowing.isEnabled = following != null
        }
        fun updateOpen() {
            val state = service.state.value
            val selected = files.selectedValue
            open.isEnabled = !state.projectBusy && (state.host || state.workspaceReady) &&
                selected != null && selected.kind != ProjectEntryKind.DIRECTORY
        }
        files.addListSelectionListener { updateOpen() }
        participants.addListSelectionListener { updateFollow() }
        ui.launch {
            service.state.collect { state ->
                create.isEnabled = !state.busy
                join.isEnabled = !state.busy
                leave.isEnabled = state.busy
                share.isEnabled = state.session != null && state.manifest.revision == 0
                val canPublish = state.host && state.projectProtocol && !state.projectBusy
                publish.isEnabled = canPublish
                publish.text = if (state.manifest.revision == 0) "Share project" else "Review and publish project changes"
                includes.isEnabled = canPublish
                val canInitialize = !state.host && state.manifest.revision > 0 && !state.workspaceReady && !state.projectBusy
                initialize.isEnabled = canInitialize
                destination.isEnabled = canInitialize
                choose.isEnabled = canInitialize
                apply.isEnabled = state.workspaceReady && state.workspaceRevision < state.manifest.revision && !state.projectBusy
                cancel.isEnabled = state.projectBusy && !state.host
                if (projectStatus.text != state.projectStatus) projectStatus.text = state.projectStatus
                manifestLabel.text = if (state.manifest.revision > 0) "Shared project · manifest r${state.manifest.revision}" else ""
                if (shown != state.manifest.entries) {
                    val selected = files.selectedValue?.fileId
                    shown = state.manifest.entries
                    files.setListData(shown.toTypedArray())
                    files.selectedIndex = shown.indexOfFirst { it.fileId == selected }
                }
                files.repaint()
                updateOpen()
                copy.isEnabled = state.host
                share.text = if (state.host) "Share active file" else "Synchronize active file"
                status.text = state.connection
                room.text = state.session?.let { "Session ${it.id.value}" } ?: ""
                val members = state.session?.participants?.values.orEmpty()
                val duplicateNames = members.groupingBy(::presenceName).eachCount()
                val rows = members.map { member ->
                    val active = state.presence[member.id]
                    val description = buildList {
                        val displayName = presenceName(member)
                        add(if ((duplicateNames[displayName] ?: 0) > 1)
                            "$displayName (${member.colorSlot?.plus(1) ?: member.id.value.toString().take(8)})"
                        else displayName)
                        if (member.id == state.session?.hostId) add("Host")
                        if (member.id == state.selfId) add("You")
                        add(member.connectionState.name.lowercase().replaceFirstChar(Char::uppercaseChar))
                        if (state.presenceEnabled) {
                            if (active == null) add("Unavailable")
                            else {
                                add(state.presencePaths[active.documentId] ?: "Shared file")
                                if (!active.focused) add("Editor unfocused")
                            }
                        }
                        if (member.id == state.following) add("Following")
                    }.joinToString(" · ")
                    ParticipantRow(member, description, active != null && member.id != state.selfId &&
                        state.presencePaths.containsKey(active.documentId))
                }
                if (shownParticipants != rows) {
                    val selected = participants.selectedValue?.participant?.id
                    shownParticipants = rows
                    participants.setListData(rows.toTypedArray())
                    participants.selectedIndex = rows.indexOfFirst { it.participant.id == selected }
                }
                follow.isVisible = state.presenceEnabled
                stopFollowing.isVisible = state.presenceEnabled
                updateFollow()
                document.text = state.document
            }
        }
        toolWindow.contentManager.addContent(content)
    }
}
