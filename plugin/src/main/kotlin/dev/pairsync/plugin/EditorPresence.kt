package dev.pairsync.plugin

import com.intellij.openapi.Disposable
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import dev.pairsync.core.model.DocumentId
import dev.pairsync.core.model.ParticipantId
import dev.pairsync.core.model.Session
import dev.pairsync.protocol.ActiveDocumentPresence
import dev.pairsync.protocol.PresenceUpdated
import dev.pairsync.plugin.settings.Preferences
import java.awt.KeyboardFocusManager
import javax.swing.SwingUtilities

internal data class ParticipantAvailability(val documentId: DocumentId, val focused: Boolean)

/** All state here belongs to the session's EDT owner. */
internal class EditorPresence(private val project: Project, private val selfId: ParticipantId) : Disposable {
    private class Attached(val document: Document, val binding: EditorBinding) {
        data class Resolution(val active: ActiveDocumentPresence, val version: Long, val carets: List<ResolvedCaret>)

        private val resolved = mutableMapOf<ParticipantId, Resolution>()

        fun resolve(id: ParticipantId, active: ActiveDocumentPresence): List<ResolvedCaret> {
            if (!binding.presenceAvailable) return emptyList()
            val earlier = resolved[id]
            if (earlier?.active == active && earlier.version == binding.presenceVersion) return earlier.carets
            return binding.resolve(active).also { resolved[id] = Resolution(active, binding.presenceVersion, it) }
        }

        fun retain(ids: Set<ParticipantId>) {
            resolved.keys.retainAll(ids)
        }
    }

    private val documents = mutableMapOf<DocumentId, Attached>()
    private val remote = mutableMapOf<ParticipantId, PresenceUpdated>()
    private val markup = RemotePresenceMarkup()
    private val factory = EditorFactory.getInstance()
    private var local: ActiveDocumentPresence? = null
    var following: ParticipantId? = null
        private set
    private var lastScroll: Pair<DocumentId, Int>? = null

    init {
        factory.addEditorFactoryListener(object : EditorFactoryListener {
            override fun editorReleased(event: EditorFactoryEvent) = markup.release(event.editor)
        }, this)
    }

    fun attach(id: DocumentId, document: Document, binding: EditorBinding) {
        documents[id] = Attached(document, binding)
    }

    fun detach(id: DocumentId) {
        documents.remove(id)?.let { attached ->
            factory.getEditors(attached.document, project).forEach(markup::release)
        }
    }

    fun receive(event: PresenceUpdated, session: Session) {
        val id = event.participantId
        if (event.sessionId != session.id || id == selfId || !session.hasParticipant(id)) return
        if ((remote[id]?.sequence ?: 0) >= event.sequence) return
        remote[id] = event
        if (event.active == null && following == id) follow(null)
    }

    fun departed(id: ParticipantId) {
        remote.remove(id)
        if (following == id) follow(null)
    }

    fun active(id: ParticipantId): ActiveDocumentPresence? = if (id == selfId) local else remote[id]?.active

    fun capture(): ActiveDocumentPresence? {
        val manager = FileEditorManager.getInstance(project)
        val selected = manager.selectedEditor as? TextEditor
        val editor = selected?.editor?.takeUnless(Editor::isDisposed)
        local = if (editor == null || editor.editorKind != EditorKind.MAIN_EDITOR) null else {
            val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().focusOwner
            val focused = focus != null && SwingUtilities.isDescendingFrom(focus, editor.contentComponent)
            documents.values.firstOrNull { it.document === editor.document }?.binding?.capture(editor, focused)
        }
        return local
    }

    fun render(session: Session, settings: Preferences = Preferences()) {
        val desired = mutableMapOf<Editor, List<ParticipantEditorPresence>>()
        val activeByDocument = remote.values.filter { it.active != null }.groupBy { it.active?.documentId }
        for ((id, attached) in documents) {
            val participants = activeByDocument[id].orEmpty().mapNotNull { event ->
                val participant = session.participants[event.participantId] ?: return@mapNotNull null
                val carets = attached.resolve(participant.id, checkNotNull(event.active))
                if (carets.isEmpty()) null else ParticipantEditorPresence(participant, carets)
            }
            attached.retain(activeByDocument[id].orEmpty().mapTo(mutableSetOf()) { it.participantId })
            if (participants.isEmpty()) continue
            for (editor in factory.getEditors(attached.document, project)) {
                if (editor.editorKind == EditorKind.MAIN_EDITOR && !editor.isDisposed) desired[editor] = participants
            }
        }
        markup.render(desired, settings)
    }

    fun follow(id: ParticipantId?) {
        following = id?.takeIf { it != selfId && active(it) != null }
        lastScroll = null
    }

    fun scrollToTarget(active: ActiveDocumentPresence, center: Boolean = false) {
        val target = following ?: return
        val attached = documents[active.documentId] ?: return
        val editor = FileEditorManager.getInstance(project).selectedTextEditor ?: return
        if (editor.isDisposed || editor.document !== attached.document) return
        val offset = attached.resolve(target, active).firstOrNull()?.offset ?: return
        val key = active.documentId to offset
        if (key != lastScroll) {
            editor.scrollingModel.scrollTo(editor.offsetToLogicalPosition(offset), if (center) ScrollType.CENTER else ScrollType.RELATIVE)
            lastScroll = key
        }
    }

    override fun dispose() {
        markup.clear()
        documents.clear()
        remote.clear()
        local = null
        follow(null)
    }
}
