package dev.pairsync.plugin.ui

import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import dev.pairsync.plugin.ChatEntry
import dev.pairsync.plugin.CollaborationService
import dev.pairsync.plugin.CollaborationView
import dev.pairsync.plugin.contrasting
import dev.pairsync.plugin.participantColor
import dev.pairsync.plugin.presenceName
import dev.pairsync.plugin.settings.Preferences
import dev.pairsync.protocol.MAX_CHAT_UNITS
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.text.*

internal class PairSyncChatPanel(private val service: CollaborationService) {
    private val history = JTextPane().apply {
        name = "PairSync transcript"
        isEditable = false
        accessibleContext.accessibleName = "Session chat transcript"
    }
    private val scroll = JBScrollPane(history)
    private val draft = JBTextArea(3, 18).apply {
        name = "PairSync message"
        lineWrap = true
        wrapStyleWord = true
        labeledText(this, "Chat message")
    }
    private val status = plainLabel()
    private var settings = Preferences()
    private var view = CollaborationView()
    private var entries = emptyList<ChatEntry>()
    private var submittedDraft: String? = null
    private val offsets = mutableListOf<Int>()
    private val send = actionButton("Send", ::submit)
    private val clear = actionButton("Clear local history") { service.clearChat() }
    val component = section(row(clear), scroll, column(JBScrollPane(draft), row(send, status))).apply { name = "PairSync chat" }

    init {
        (draft.document as AbstractDocument).documentFilter = object : DocumentFilter() {
            override fun insertString(fb: FilterBypass, offset: Int, string: String?, attr: AttributeSet?) =
                replace(fb, offset, 0, string, attr)

            override fun replace(fb: FilterBypass, offset: Int, length: Int, text: String?, attrs: AttributeSet?) {
                if (fb.document.length - length + text.orEmpty().length <= MAX_CHAT_UNITS) {
                    fb.replace(offset, length, text, attrs)
                } else {
                    status.text = "Maximum $MAX_CHAT_UNITS characters"
                }
            }
        }
        draft.onTextChanged(::refreshComposer)
        draft.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "PairSync.enter")
        draft.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK), DefaultEditorKit.insertBreakAction)
        draft.inputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK), "PairSync.send")
        draft.actionMap.put("PairSync.enter", object : AbstractAction() {
            override fun actionPerformed(event: java.awt.event.ActionEvent) {
                if (settings.enterSends) submit() else draft.replaceSelection("\n")
            }
        })
        draft.actionMap.put("PairSync.send", object : AbstractAction() {
            override fun actionPerformed(event: java.awt.event.ActionEvent) = submit()
        })
        history.componentPopupMenu = JPopupMenu().apply {
            add(JMenuItem("Copy message").apply {
                addActionListener {
                    val index = offsets.indexOfLast { it <= history.caretPosition }
                    entries.getOrNull(index)?.let { entry ->
                        CopyPasteManager.getInstance().setContents(StringSelection(entry.message.text))
                    }
                }
            })
        }
        history.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mousePressed(event: java.awt.event.MouseEvent) = positionMenu(event)
            override fun mouseReleased(event: java.awt.event.MouseEvent) = positionMenu(event)
            private fun positionMenu(event: java.awt.event.MouseEvent) {
                if (event.isPopupTrigger) history.caretPosition = history.viewToModel2D(event.point).coerceAtLeast(0)
            }
        })
    }

    fun render(state: CollaborationView, preferences: Preferences, themeChanged: Boolean = false) {
        val sessionChanged = view.session?.id != state.session?.id
        val styleChanged = themeChanged || preferences.chatTimestamps != settings.chatTimestamps ||
            preferences.accent != settings.accent || preferences.second != settings.second ||
            preferences.third != settings.third || preferences.personalColor != settings.personalColor
        val next = state.chat.entries
        val canAppend = !styleChanged && !sessionChanged && next.size >= entries.size &&
            next.subList(0, entries.size) == entries
        if (sessionChanged || state.chat.accepted != view.chat.accepted && submittedDraft == draft.text) draft.text = ""
        if (sessionChanged || state.chat.accepted != view.chat.accepted || view.chat.sending && !state.chat.sending) {
            submittedDraft = null
        }
        view = state
        settings = preferences
        if (!canAppend || next.size != entries.size) {
            val bar = scroll.verticalScrollBar
            val atEnd = bar.value + bar.visibleAmount >= bar.maximum - 8
            var seen = entries.size
            if (!canAppend) {
                history.text = ""
                offsets.clear()
                seen = 0
            }
            next.drop(seen).forEach(::append)
            entries = next
            if (atEnd) history.caretPosition = history.document.length
        }
        clear.isEnabled = entries.isNotEmpty()
        refreshComposer()
    }

    private fun append(entry: ChatEntry) {
        val document = history.styledDocument
        if (document.length > 0) document.insertString(document.length, "\n\n", null)
        offsets.add(document.length)
        val color = participantColor(entry.sender, history.background, settings, entry.sender.id == view.selfId)
        val header = SimpleAttributeSet().apply {
            StyleConstants.setBold(this, true)
            StyleConstants.setForeground(this, contrasting(color, history.background, 4.5))
        }
        val stamp = if (settings.chatTimestamps) "  " + clock.format(entry.message.sentAt.atZone(ZoneId.systemDefault())) else ""
        document.insertString(document.length, presenceName(entry.sender) + stamp + "\n", header)
        document.insertString(document.length, entry.message.text.filterNot { it.isISOControl() && it !in "\n\t" }, null)
    }

    private fun submit() {
        if (!send.isEnabled) return
        submittedDraft = draft.text
        service.sendChat(draft.text)
    }

    private fun refreshComposer() {
        send.isEnabled = view.session != null && !view.chat.sending && draft.text.isNotBlank()
        draft.isEnabled = view.session != null
        status.text = view.chat.status.ifEmpty { "${draft.document.length}/$MAX_CHAT_UNITS" }
        status.toolTipText = status.text
    }

    private companion object {
        val clock: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
    }
}

