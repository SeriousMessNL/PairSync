package dev.pairsync.plugin

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import dev.pairsync.core.model.*
import dev.pairsync.protocol.*
import dev.pairsync.sync.automerge.AutomergeTextDocuments
import dev.pairsync.sync.session.*
import dev.pairsync.transport.*
import dev.pairsync.transport.websocket.WebSocketTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.net.URI
import java.nio.file.Path
import java.util.UUID

internal data class CollaborationView(
    val connection: String = "Disconnected",
    val session: Session? = null,
    val host: Boolean = false,
    val document: String = "No shared file",
    val busy: Boolean = false,
)

/** UI state and attachment ownership are confined to EDT. The service scope follows the project and plugin. */
@Service(Service.Level.PROJECT)
internal class CollaborationService(private val project: Project, private val scope: CoroutineScope) {
    private val current = MutableStateFlow(CollaborationView())
    val state = current.asStateFlow()
    private var lifetime: Job? = null
    private var invitation: String? = null
    private var active: ActiveSession? = null
    private var departure: CompletableDeferred<String>? = null

    fun invitation() = invitation

    fun connect(endpoint: String, name: String, code: String?) {
        if (lifetime?.isCompleted == false) return
        current.value = CollaborationView("Connecting", busy = true)
        lifetime = scope.launch(Dispatchers.EDT) {
            var terminal = "Disconnected"
            try {
                val identity = UserIdentity(UserId.generate(), name.trim())
                val uri = runCatching { URI.create(endpoint.trim()) }.getOrNull()
                    ?: error("Invalid relay URL")
                val join = code?.let {
                    runCatching {
                        val parts = it.trim().split('.')
                        require(parts.size == 2)
                        JoinSessionRequest(SessionId(UUID.fromString(parts[0])), InvitationToken(parts[1]))
                    }.getOrNull() ?: error("Invalid invitation. Paste the complete copied invitation.")
                }
                // Keep ownership even if the project is cancelled while connect is returning.
                var socket: TransportConnection? = null
                try {
                    withContext(Dispatchers.IO) {
                        socket = WebSocketTransport().connect(uri, ClientHandshake(listOf(3), identity))
                    }
                    val connection = checkNotNull(socket)
                    val reply = connection.request(join ?: CreateSessionRequest(
                        SharedProject(ProjectId.generate(), project.name)
                    )).message
                    val room = when (reply) {
                        is CreateSessionResponse -> {
                            invitation = "${reply.session.id.value}.${reply.invitationToken.value}"
                            reply.session
                        }
                        is JoinSessionResponse -> reply.session
                        else -> error("Unexpected session reply")
                    }
                    current.value = CollaborationView("Connected", room, join == null, busy = true)
                    coroutineScope {
                        val ended = CompletableDeferred<String>()
                        departure = ended
                        val manager = DocumentSyncSession(connection, room.id, AutomergeTextDocuments(),
                            CoroutineScope(coroutineContext + Dispatchers.Default)) { envelope ->
                            withContext(Dispatchers.EDT) {
                                val session = current.value.session ?: return@withContext
                                val updated = when (val event = envelope.message) {
                                    is ParticipantJoined -> session.addParticipant(event.participant)
                                    is ParticipantLeft -> session.removeParticipant(event.participantId)
                                    is ParticipantUpdated -> session.updateParticipant(event.participant)
                                    is SessionEnded -> { ended.complete("Session ended by host"); session }
                                    else -> session
                                }
                                current.value = current.value.copy(session = updated)
                            }
                        }
                        val session = ActiveSession(manager, join == null, this)
                        active = session
                        val monitor = launch {
                            connection.state.first { it is TransportState.Disconnected }
                            ended.complete("Connection lost. Check local edits before rejoining.")
                        }
                        try {
                            terminal = ended.await()
                        } finally {
                            active = null
                            withContext(NonCancellable) {
                                session.close()
                                monitor.cancel()
                                if (connection.state.value is TransportState.Connected) {
                                    runCatching { connection.request(LeaveSession(room.id)) }
                                }
                                manager.close()
                            }
                        }
                    }
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) { socket?.close() }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                terminal = "Disconnected — ${error.message ?: error.javaClass.simpleName}"
            } catch (error: LinkageError) {
                terminal = "Incompatible plugin library — ${error.javaClass.simpleName}"
            } finally {
                invitation = null
                departure = null
                current.value = CollaborationView(terminal)
            }
        }
    }

    fun leave() {
        if (departure?.complete("Disconnected") == null) lifetime?.cancel()
    }

    fun shareActive() {
        val session = active ?: return
        val editor = FileEditorManager.getInstance(project).selectedTextEditor
        val file = editor?.let { FileDocumentManager.getInstance().getFile(it.document) }
        if (file == null || !file.isInLocalFileSystem) {
            status("Open a local source file first")
            return
        }
        session.select(file)
    }

    private fun status(message: String) {
        current.value = current.value.copy(document = message)
    }

    private inner class ActiveSession(
        val manager: DocumentSyncSession,
        val host: Boolean,
        val owner: CoroutineScope,
    ) {
        private val selection = MutableStateFlow<VirtualFile?>(null)
        private var tracked: VirtualFile? = null
        private val bus = project.messageBus.connect()
        private val attachment: Job

        init {
            bus.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) {
                    if (file == tracked) selection.value = file
                }
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                    if (file == tracked && !source.isFileOpen(file)) selection.value = null
                }
            })
            attachment = owner.launch {
                selection.collectLatest { file ->
                    if (file == null) {
                        if (tracked != null) status("Shared file closed")
                        return@collectLatest
                    }
                    try {
                        bind(file)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        status("Out of sync — ${error.message ?: error.javaClass.simpleName}")
                        selection.value = null
                        tracked = null
                    }
                }
            }
        }

        fun select(file: VirtualFile) {
            tracked = file
            selection.value = file
        }

        suspend fun close() {
            bus.disconnect()
            attachment.cancelAndJoin()
        }

        private suspend fun bind(file: VirtualFile) {
            val doc = checkNotNull(FileDocumentManager.getInstance().getDocument(file)) { "Choose a text file" }
            val path = sharedPath(Path.of(checkNotNull(project.basePath)), file.toNioPath())
            val id = documentId(path)
            status("Opening $path")
            val initial = doc.immutableCharSequence.toString()
            val shared = try {
                manager.subscribe(id, host)
            } catch (error: TransportException) {
                if (!host || error.protocolCode != ProtocolErrorCode.DOCUMENT_NOT_FOUND) throw error
                manager.initialize(id, initial)
            }
            try {
                bindEditor(path, doc, shared)
            } finally {
                withContext(NonCancellable) {
                    try {
                        if (shared.state.value.unconfirmedEdits > 0) shared.flush()
                    } finally {
                        manager.unsubscribe(id)
                    }
                }
            }
        }

        private suspend fun bindEditor(path: String, doc: Document, shared: SharedText): Unit = coroutineScope {
            check(doc.isWritable) { "Local document is read-only" }
            val displayed = shared.forkView()
            val failure = CompletableDeferred<Exception>()
            val binding = EditorBinding(project, doc, shared, displayed) { failure.complete(it) }
            try {
                binding.attach {
                    val answer = Messages.showYesNoDialog(project,
                        "Replace the current local contents of $path with the shared document?",
                        "PairSync — Different File Contents", "Replace Local Contents", "Keep Local Contents",
                        Messages.getQuestionIcon())
                    ensureActive()
                    answer == Messages.YES
                }
                launch(Dispatchers.IO) {
                    for (request in binding.flushRequests) shared.flush()
                }
                launch {
                    shared.state.collect {
                        binding.render()
                        val latest = shared.state.value
                        status("$path — ${if (latest.text == doc.immutableCharSequence.toString()) latest.phase.name else "Applying changes"} (r${latest.relayRevision})")
                    }
                }
                throw failure.await()
            } finally {
                Disposer.dispose(binding)
            }
        }
    }
}

