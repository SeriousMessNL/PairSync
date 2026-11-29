package dev.pairsync.plugin.ui

import com.intellij.icons.AllIcons
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.components.*
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.ColorIcon
import com.intellij.util.ui.JBUI
import dev.pairsync.core.model.Participant
import dev.pairsync.plugin.CollaborationService
import dev.pairsync.plugin.CollaborationView
import dev.pairsync.plugin.contrasting
import dev.pairsync.plugin.participantColor
import dev.pairsync.plugin.presenceName
import dev.pairsync.plugin.settings.PairSyncConfigurable
import dev.pairsync.plugin.settings.PairSyncSettings
import dev.pairsync.plugin.settings.Preferences
import dev.pairsync.plugin.settings.colorFromHex
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Component
import java.awt.Font
import java.awt.event.HierarchyEvent
import javax.swing.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine

class PairSyncToolWindowFactory : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val service = project.service<CollaborationService>()
        val model = ToolWindowView(project, service)
        val content = ContentFactory.getInstance().createContent(model.component, "", false)
        val ui = CoroutineScope(SupervisorJob() + Dispatchers.EDT)
        val lifetime = Disposer.newDisposable("PairSync tool window")
        Disposer.register(lifetime) {
            ui.cancel()
            service.setChatReading(false)
        }
        content.setDisposer(lifetime)
        ApplicationManager.getApplication().messageBus.connect(lifetime)
            .subscribe(LafManagerListener.TOPIC, LafManagerListener { model.themeChanged() })
        toolWindow.contentManager.addContent(content)
        ui.launch {
            service.state.combine(PairSyncSettings.get().changes, ::Pair).collect { (state, preferences) ->
                model.render(state, preferences)
            }
        }
    }
}

private class ToolWindowView(project: Project, private val service: CollaborationService) {
    private var state = CollaborationView()
    private var settings = PairSyncSettings.get().getState()
    private val relay = JBTextField(settings.relayUrl, 14).apply { name = "PairSync relay URL" }
    private val name = JBTextField(settings.name(), 14).apply { name = "PairSync display name" }
    private val invitation = JPasswordField(14).apply {
        name = "PairSync invitation"
        accessibleContext.accessibleName = "Invitation token"
    }
    private val welcomeTitle = plainLabel("Code together.").apply {
        font = font.deriveFont(Font.BOLD, font.size2D + JBUI.scale(6))
    }
    private val welcome = JBTextArea("Share a project, edit files together, and stay in touch while you code.", 2, 14).apply {
        isEditable = false
        isOpaque = false
        lineWrap = true
        wrapStyleWord = true
        border = null
        isFocusable = false
        font = com.intellij.util.ui.UIUtil.getLabelFont()
    }
    private val options = JCheckBox("Session options")
    private val invitationRow = column(fieldLabel("Invitation token", invitation), invitation).apply { isVisible = false }
    private val connectOptions = column(fieldLabel("Display name", name), name, fieldLabel("Relay URL", relay), relay).apply {
        isVisible = false
    }
    private val create = actionButton("Create session") { service.connect(relay.text, name.text, null) }
    private val join = actionButton("Join session") {
        val token = invitation.password
        try {
            if (token.isEmpty()) {
                invitationRow.isVisible = true
                invitation.requestFocusInWindow()
            } else {
                service.connect(relay.text, name.text, String(token))
                invitation.text = ""
            }
        } finally {
            token.fill('\u0000')
        }
    }
    private val cancelConnection = actionButton("Cancel connection", service::leave)

    private val participantPanel = ParticipantsPanel(service)
    private val files = PairSyncFilesPanel(project, service)
    private val chat = PairSyncChatPanel(service)
    private val tabs = JBTabbedPane().apply {
        name = "PairSync navigation"
        addTab("Session", participantPanel.component)
        addTab("Files", files.component)
        addTab("Chat", chat.component)
    }
    private val overview = plainLabel()
    private val connection = plainLabel()
    private val copy = actionButton("Copy invitation", service::copyInvitation)
    private val leave = actionButton("Leave session", service::leave)
    private val footer = plainLabel()
    private val brand = JBLabel("PairSync", PairSyncIcons.logo, SwingConstants.LEADING).apply {
        font = font.deriveFont(Font.BOLD)
    }
    private val cards = CardLayout()
    private val body = JPanel(cards).apply {
        val start = column(verticalGap(8), welcomeTitle, verticalGap(4), welcome, verticalGap(10),
            row(create, join), options, connectOptions, invitationRow, cancelConnection)
        val landing = JPanel(BorderLayout()).apply { add(start, BorderLayout.NORTH) }
        add(JBScrollPane(landing).apply {
            border = null
            horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        }, "start")
        add(section(column(overview, connection, row(copy, leave)), tabs), "active")
    }
    val component: JComponent

    init {
        fun openSettings() = ShowSettingsUtil.getInstance().showSettingsDialog(project, PairSyncConfigurable::class.java)
        val gear = JButton(AllIcons.General.Settings).apply {
            toolTipText = "PairSync settings"
            accessibleContext.accessibleName = "PairSync settings"
            preferredSize = java.awt.Dimension(JBUI.scale(28), preferredSize.height)
            addActionListener { openSettings() }
        }
        val more = JButton("…").apply {
            toolTipText = "More PairSync actions"
            accessibleContext.accessibleName = "More PairSync actions"
            preferredSize = java.awt.Dimension(JBUI.scale(28), preferredSize.height)
            addActionListener {
                JPopupMenu().apply {
                    fun item(title: String, enabled: Boolean = true, action: () -> Unit) {
                        add(JMenuItem(title).apply { isEnabled = enabled; addActionListener { action() } })
                    }
                    item("Settings", action = ::openSettings)
                    item("Copy invitation", state.host, service::copyInvitation)
                    item("Leave session", state.busy, service::leave)
                    item("Stop following", state.following != null) { service.followParticipant(null) }
                }.show(this, 0, height)
            }
        }
        val header = JPanel(BorderLayout()).apply {
            add(brand, BorderLayout.WEST)
            add(row(gear, more), BorderLayout.EAST)
        }
        component = section(header, body, footer).apply { name = "PairSync tool window" }
        options.addActionListener { connectOptions.isVisible = options.isSelected }
        tabs.addChangeListener { updateReading() }
        tabs.addHierarchyListener {
            if (it.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) updateReading()
        }
        render(state, settings)
    }

    fun themeChanged() = render(state, settings, true)

    fun render(next: CollaborationView, preferences: Preferences, themeChanged: Boolean = false) {
        if (preferences.relayUrl != settings.relayUrl) relay.text = preferences.relayUrl
        if (preferences.displayName != settings.displayName) name.text = preferences.name()
        settings = preferences
        if (state.session?.id != next.session?.id) tabs.selectedIndex = 0
        state = next
        val connected = next.session != null
        cards.show(body, if (connected) "active" else "start")
        component.border = JBUI.Borders.empty(densityGap(preferences.density))
        for (label in listOf(brand, welcomeTitle)) {
            label.foreground = contrasting(colorFromHex(settings.accent), component.background, 4.5)
        }
        create.isEnabled = !next.busy
        join.isEnabled = !next.busy
        cancelConnection.isVisible = next.busy && !connected
        copy.isVisible = next.host
        copy.isEnabled = next.host && connected
        leave.isEnabled = next.busy
        overview.text = next.projectName
        val members = next.session?.participants?.size ?: 0
        val role = if (next.host) "Hosting" else "Participating"
        val metric = next.latencyMillis?.let { " · $it ms" }.orEmpty()
        connection.text = "$role · $members participant${if (members == 1) "" else "s"}$metric"
        connection.icon = ColorIcon(8, contrasting(colorFromHex(settings.second), connection.background))
        footer.text = next.syncSummary()
        footer.toolTipText = footer.text
        participantPanel.render(next, settings)
        files.render(next)
        chat.render(next, settings, themeChanged)
        tabs.setTitleAt(2, if (settings.chatUnread && next.chat.unread > 0) "Chat (${next.chat.unread})" else "Chat")
        updateReading()
    }

    private fun updateReading() = service.setChatReading(state.session != null && tabs.selectedIndex == 2 && tabs.isShowing)
}

private class ParticipantsPanel(private val service: CollaborationService) {
    private data class ParticipantRow(val participant: Participant, val title: String, val detail: String,
        val canFollow: Boolean, val own: Boolean)

    private var settings = Preferences()
    private var state = CollaborationView()
    private var shown = emptyList<ParticipantRow>()
    private val people = object : JBList<ParticipantRow>() {
        override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
            val index = locationToIndex(event.point)
            if (index < 0 || getCellBounds(index, index)?.contains(event.point) != true) return null
            val row = model.getElementAt(index)
            return "Participant · ${row.title} · ${row.detail}"
        }
    }.apply {
        name = "PairSync participants"
        toolTipText = ""
        accessibleContext.accessibleName = "Session participants"
        selectionMode = ListSelectionModel.SINGLE_SELECTION
    }
    private val heading = plainLabel("Participants")
    private val follow = actionButton("Follow participant") {
        people.selectedValue?.let { service.followParticipant(it.participant.id) }
    }
    private val stop = actionButton("Stop following") { service.followParticipant(null) }
    val component = section(heading, JBScrollPane(people), column(follow, stop))

    init {
        people.cellRenderer = object : ListCellRenderer<ParticipantRow> {
            private val title = plainLabel()
            private val detail = plainLabel()
            private val avatar = plainLabel()
            private val panel = JPanel(BorderLayout(JBUI.scale(7), 0)).apply {
                add(avatar, BorderLayout.WEST)
                add(column(title, detail), BorderLayout.CENTER)
            }

            override fun getListCellRendererComponent(list: JList<out ParticipantRow>, row: ParticipantRow, index: Int,
                selected: Boolean, focused: Boolean): Component {
                panel.background = if (selected) list.selectionBackground else list.background
                val fg = if (selected) list.selectionForeground else list.foreground
                title.text = row.title
                title.foreground = fg
                detail.text = row.detail
                detail.foreground = fg
                detail.font = list.font.deriveFont((list.font.size2D - 1f).coerceAtLeast(9f))
                val color = participantColor(row.participant, panel.background, settings, row.own)
                avatar.icon = if (settings.avatars) AvatarIcon(initials(row.participant.displayName), color)
                    else ColorIcon(JBUI.scale(8), color)
                panel.border = if (focused) UIManager.getBorder("List.focusCellHighlightBorder")
                    else JBUI.Borders.empty(densityGap(settings.density) / 2, 5)
                panel.accessibleContext.accessibleName = "${row.title}, ${row.detail}"
                return panel
            }
        }
        people.addListSelectionListener { updateButtons() }
    }

    fun render(next: CollaborationView, preferences: Preferences) {
        state = next
        val sizeChanged = settings.density != preferences.density || settings.avatars != preferences.avatars
        settings = preferences
        val members = next.session?.participants?.values.orEmpty()
        val duplicate = members.groupingBy(::presenceName).eachCount()
        val rows = members.map { member ->
            val name = presenceName(member)
            val own = member.id == next.selfId
            val title = buildList {
                add(if ((duplicate[name] ?: 0) > 1) "$name (${member.colorSlot?.plus(1) ?: member.id.value.toString().take(8)})" else name)
                if (member.id == next.session?.hostId) add("Host")
                if (own) add("You")
            }.joinToString(" · ")
            val active = next.presence[member.id]
            val detail = buildList {
                add(member.connectionState.name.lowercase().replaceFirstChar(Char::uppercaseChar))
                if (next.presenceEnabled) {
                    if (active == null) add("Unavailable")
                    else {
                        if (settings.showActiveFile) add(next.presencePaths[active.documentId] ?: "Shared file")
                        if (!active.focused) add("Unfocused")
                    }
                }
                if (member.id == next.following) add("Following")
            }.joinToString(" · ")
            ParticipantRow(member, title, detail, active != null && !own && next.presencePaths.containsKey(active.documentId), own)
        }
        if (shown != rows || sizeChanged) {
            val selected = people.selectedValue?.participant?.id
            shown = rows
            people.setListData(rows.toTypedArray())
            people.selectedIndex = rows.indexOfFirst { it.participant.id == selected }
        }
        people.repaint()
        heading.text = next.following?.let { id -> members.firstOrNull { it.id == id }?.let { "Following ${presenceName(it)}" } }
            ?: "Participants"
        updateButtons()
    }

    private fun updateButtons() {
        val selected = people.selectedValue
        follow.isVisible = state.presenceEnabled
        stop.isVisible = state.presenceEnabled && state.following != null
        follow.isEnabled = selected?.canFollow == true && selected.participant.id != state.following
        stop.isEnabled = state.following != null
    }
}
