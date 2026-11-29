package dev.pairsync.plugin

import com.intellij.openapi.Disposable
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.command.undo.DocumentReferenceManager
import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.command.undo.UndoUtil
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.project.Project
import dev.pairsync.sync.TextDocument
import dev.pairsync.sync.RelativeTextPositions
import dev.pairsync.protocol.ActiveDocumentPresence
import dev.pairsync.protocol.MAX_PRESENCE_CARETS
import dev.pairsync.protocol.MAX_PRESENCE_HEADS
import dev.pairsync.protocol.PresenceCaret
import dev.pairsync.sync.session.DocumentPhase
import dev.pairsync.sync.session.SharedText
import kotlinx.coroutines.channels.Channel

/** The fork owns the character identities the user saw, including while a remote repaint is queued. */
internal class EditorBinding(
    private val project: Project,
    private val document: Document,
    private val shared: SharedText,
    private var displayed: TextDocument,
    private val failed: (Exception) -> Unit,
) : Disposable {
    val flushRequests = Channel<Unit>(Channel.CONFLATED)
    private var applying = false
    @Volatile private var stopped = false
    private var revision = -1
    var presenceVersion = 0L
        private set
    private data class Capture(val carets: List<ResolvedCaret>, val focused: Boolean, val value: ActiveDocumentPresence?)
    private var previousCapture: Capture? = null
    private var cachedHeads: List<String>? = null

    val presenceAvailable: Boolean
        get() = !stopped && !applying && shared.state.value.phase in editablePhases

    fun capture(editor: Editor, focused: Boolean): ActiveDocumentPresence? {
        if (!presenceAvailable || editor.isDisposed || editor.document !== document) return null
        val positions = displayed as? RelativeTextPositions ?: return null
        val heads = cachedHeads ?: positions.positionHeads().also { cachedHeads = it }
        if (heads.size !in 1..MAX_PRESENCE_HEADS) return null
        val primary = editor.caretModel.primaryCaret
        val carets = sequenceOf(primary) + editor.caretModel.allCarets.asSequence().filter { it !== primary }
        val offsets = carets.take(MAX_PRESENCE_CARETS).map { caret ->
            ResolvedCaret(caret.offset, if (caret.hasSelection()) caret.selectionStart until caret.selectionEnd else null)
        }.toList()
        val previous = previousCapture
        if (previous?.carets == offsets && previous.focused == focused) return previous.value
        val anchors = offsets.mapNotNull { caret ->
            val anchor = positions.anchorAt(caret.offset) ?: return@mapNotNull null
            val selection = caret.selection ?: return@mapNotNull PresenceCaret(anchor)
            val start = positions.anchorAt(selection.first) ?: return@mapNotNull PresenceCaret(anchor)
            val end = positions.anchorAt(selection.last + 1) ?: return@mapNotNull PresenceCaret(anchor)
            PresenceCaret(anchor, start, end)
        }
        val value = if (anchors.isEmpty()) null else ActiveDocumentPresence(shared.id, heads, anchors, focused)
        previousCapture = Capture(offsets, focused, value)
        return value
    }

    fun resolve(active: ActiveDocumentPresence): List<ResolvedCaret> {
        if (!presenceAvailable || active.documentId != shared.id) return emptyList()
        val positions = displayed as? RelativeTextPositions ?: return emptyList()
        if (!positions.containsPositionHeads(active.heads)) return emptyList()
        return active.carets.mapNotNull { caret ->
            val offset = positions.resolveAnchor(caret.caret) ?: return@mapNotNull null
            val start = caret.start?.let(positions::resolveAnchor)
            val end = caret.end?.let(positions::resolveAnchor)
            val selection = if (start != null && end != null && start < end) start until end else null
            ResolvedCaret(offset, selection)
        }
    }

    fun attach(confirmReplacement: () -> Boolean = { false }) {
        val local = document.immutableCharSequence.toString()
        if (local != displayed.text) {
            check(confirmReplacement() && document.immutableCharSequence.toString() == local) {
                "Local contents preserved"
            }
        }
        applyText(displayed.text)
        document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                if (applying || stopped) return
                try {
                    val start = event.offset
                    val end = start + event.oldLength
                    val before = displayed.text
                    check(before.regionMatches(start, event.oldFragment.toString(), 0, event.oldLength))
                    val inserted = event.newFragment.toString()
                    check(before.replaceRange(start, end, inserted) == document.immutableCharSequence.toString()) {
                        "Editor changed outside the shared history"
                    }
                    displayed.replace(start, end, inserted)?.let {
                        shared.submitViewEdit(it)
                        advancePresence()
                    }
                    flushRequests.trySend(Unit)
                } catch (error: Exception) {
                    stopped = true
                    failed(error)
                }
            }
        }, this)
    }

    fun render() {
        if (stopped) return
        val view = shared.state.value
        if (view.phase !in editablePhases) return
        if (revision == view.relayRevision && displayed.text == view.text) return
        val next = shared.forkView()
        try {
            check(document.immutableCharSequence.toString() == displayed.text) { "Editor diverged from its displayed revision" }
            applyText(next.text)
        } catch (error: Throwable) {
            next.close()
            throw error
        }
        displayed.close()
        displayed = next
        revision = view.relayRevision
        advancePresence()
    }

    private fun advancePresence() {
        presenceVersion++
        previousCapture = null
        cachedHeads = null
    }

    private fun applyText(target: String) {
        val old = document.immutableCharSequence.toString()
        if (old == target) return
        require('\r' !in target) { "Shared text contains unsupported carriage returns" }
        val start = old.commonPrefixWith(target).length
        val suffix = old.substring(start).commonSuffixWith(target.substring(start)).length
        // Kotlin's commonPrefix/Suffix already avoid splitting surrogate pairs.
        applying = true
        try {
            WriteCommandAction.writeCommandAction(project).withName("PairSync remote edit").run<RuntimeException> {
                UndoUtil.disableUndoIn(document) {
                    document.replaceString(start, old.length - suffix, target.substring(start, target.length - suffix))
                }
                // Earlier local commands contain offsets into an obsolete version of the file.
                UndoManager.getInstance(project).nonundoableActionPerformed(
                    DocumentReferenceManager.getInstance().create(document), false
                )
                check(document.immutableCharSequence.toString() == target) { "IDE changed the remote replacement" }
            }
        } finally {
            applying = false
        }
    }

    override fun dispose() {
        stopped = true
        flushRequests.close()
        displayed.close()
    }

    private companion object {
        val editablePhases = setOf(DocumentPhase.READY, DocumentPhase.SENDING, DocumentPhase.LOCAL_CHANGES)
    }
}

