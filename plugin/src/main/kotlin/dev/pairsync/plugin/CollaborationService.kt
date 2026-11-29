package dev.pairsync.plugin

import com.intellij.openapi.application.EDT
import com.intellij.openapi.Disposable
import com.intellij.notification.Notification
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.*
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import dev.pairsync.core.model.*
import dev.pairsync.plugin.settings.*
import dev.pairsync.protocol.*
import dev.pairsync.sync.automerge.AutomergeTextDocuments
import dev.pairsync.sync.session.*
import dev.pairsync.transport.*
import dev.pairsync.transport.websocket.WebSocketTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.awt.Toolkit
import java.awt.KeyboardFocusManager
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.swing.JComponent

internal data class CollaborationView(
    val connection: String = "Disconnected",
    val session: Session? = null,
    val host: Boolean = false,
    val document: String = "No shared file",
    val busy: Boolean = false,
    val documents: Map<String, String> = emptyMap(),
    val manifest: ProjectManifest = ProjectManifest.EMPTY,
    val projectStatus: String = "",
    val projectProtocol: Boolean = false,
    val workspaceReady: Boolean = false,
    val workspaceRevision: Int = 0,
    val projectBusy: Boolean = false,
    val selfId: ParticipantId? = null,
    val presenceEnabled: Boolean = false,
    val presence: Map<ParticipantId, ParticipantAvailability> = emptyMap(),
    val presencePaths: Map<DocumentId, String> = emptyMap(),
    val following: ParticipantId? = null,
    val projectName: String = "",
    val protocol: Int? = null,
    val latencyMillis: Long? = null,
    val chat: ChatView = ChatView(),
    val sync: Map<String, DocumentProgress> = emptyMap(),
    val transfer: TransferProgress? = null,
) {
    fun syncSummary(): String {
        if (session == null) return connection
        if (sync.values.any { it.phase == DocumentPhase.RECOVERY_REQUIRED }) return "Out of sync"
        val pending = sync.values.sumOf { it.pending }
        if (pending > 0) return "$pending pending update${if (pending == 1) "" else "s"}"
        if (sync.values.any { it.phase != DocumentPhase.READY }) return "Synchronizing…"
        if (transfer != null) return "Transferring project files…"
        return if (sync.isEmpty()) "No attached documents" else "All attached documents synchronized"
    }
}

internal data class DocumentProgress(val phase: DocumentPhase, val pending: Int = 0)
internal data class TransferProgress(val bytes: Int, val total: Int)

/** UI state and attachment ownership are confined to EDT. The service scope follows the project and plugin. */
@Service(Service.Level.PROJECT)
internal class CollaborationService(private val project: Project, private val scope: CoroutineScope) : Disposable {
    private val current = MutableStateFlow(CollaborationView())
    val state = current.asStateFlow()
    @Volatile private var lifetime: Job? = null
    private var invitation: String? = null
    private var active: ActiveSession? = null
    private var departure: CompletableDeferred<String>? = null
    private val settings get() = PairSyncSettings.get().getState()
    private val log = Logger.getInstance(CollaborationService::class.java)

    fun invitation() = invitation

    fun hasLiveSessionWork() = lifetime?.isCompleted == false

    fun connect(endpoint: String, name: String, code: String?) {
        if (hasLiveSessionWork()) return
        current.value = CollaborationView("Connecting", busy = true)
        lifetime = scope.launch(Dispatchers.EDT) {
            var terminal = "Disconnected"
            try {
                val identity = UserIdentity(UserId.generate(), name.trim())
                val uri = validateRelayUrl(endpoint.trim())
                val config = settings.transport()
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
                    val request = join ?: CreateSessionRequest(SharedProject(ProjectId.generate(), project.name))
                    suspend fun requestWithVersions(offers: List<Int>): ProtocolMessage {
                        withContext(Dispatchers.IO) {
                            socket = WebSocketTransport(config).connect(uri, ClientHandshake(offers, identity))
                        }
                        return checkNotNull(socket).request(request).message
                    }
                    val reply = try {
                        requestWithVersions(ProtocolVersion.supportedVersions.filter { it >= 3 })
                    } catch (error: TransportException) {
                        val version = error.supportedVersions?.singleOrNull()
                        if (join == null || error.protocolCode != ProtocolErrorCode.UNSUPPORTED_VERSION ||
                            version !in 3..ProtocolVersion.PRESENCE) throw error
                        checkNotNull(socket).close()
                        socket = null
                        requestWithVersions(listOf(checkNotNull(version)))
                    }
                    val connection = checkNotNull(socket)
                    val projectName = when (reply) {
                        is CreateSessionResponse -> reply.projectName ?: project.name
                        is JoinSessionResponse -> reply.projectName ?: "Shared project"
                        else -> "Shared project"
                    }.filterNot(Char::isISOControl)
                    val (room, selfId) = when (reply) {
                        is CreateSessionResponse -> {
                            invitation = "${reply.session.id.value}.${reply.invitationToken.value}"
                            reply.session to reply.selfId
                        }
                        is JoinSessionResponse -> reply.session to reply.selfId
                        else -> error("Unexpected session reply")
                    }
                    coroutineScope {
                        val ended = CompletableDeferred<String>()
                        departure = ended
                        val manager = DocumentSyncSession(connection, room.id, AutomergeTextDocuments(),
                            CoroutineScope(coroutineContext + Dispatchers.Default)) { envelope ->
                            withContext(Dispatchers.EDT) {
                                if (envelope.message is ProjectMessage) {
                                    active?.projectEvent(envelope.message)
                                    return@withContext
                                }
                                val session = current.value.session ?: return@withContext
                                val updated = when (val event = envelope.message) {
                                    is ParticipantJoined -> session.addParticipant(event.participant)
                                    is ParticipantLeft -> {
                                        active?.participantDeparted(event.participantId)
                                        session.removeParticipant(event.participantId)
                                    }
                                    is ParticipantUpdated -> session.updateParticipant(event.participant)
                                    is PresenceUpdated -> {
                                        active?.presence?.receive(event, session)
                                        session
                                    }
                                    is ChatBroadcast -> {
                                        if (event.sessionId == session.id) {
                                            session.getParticipant(event.message.senderId)?.let { sender ->
                                                active?.receiveChat(event.message, sender)
                                            }
                                        }
                                        session
                                    }
                                    is SessionEnded -> { ended.complete("Session ended by host"); session }
                                    else -> session
                                }
                                current.value = current.value.copy(session = updated)
                            }
                        }
                        val version = (connection.state.value as? TransportState.Connected)?.version ?: 0
                        val session = ActiveSession(manager, join == null, this, connection, room.id, selfId)
                        active = session
                        current.value = CollaborationView("Connected", room, join == null, busy = true,
                            projectProtocol = version >= 4, selfId = selfId,
                            presenceEnabled = version >= ProtocolVersion.PRESENCE,
                            projectName = projectName, protocol = version)
                        if (settings.diagnostics) log.info("PairSync session connected using protocol v$version")
                        if (current.value.presenceEnabled) session.startPresence()
                        if (join != null && current.value.projectProtocol) session.fetchManifest()
                        val latency = launch {
                            connection.roundTripMillis.collect { sample -> current.update { it.copy(latencyMillis = sample) } }
                        }
                        val preferences = launch {
                            PairSyncSettings.get().changes.collect { session.trimChat(it.chatHistory) }
                        }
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
                                latency.cancel()
                                preferences.cancel()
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
                if (settings.diagnostics) log.info("PairSync session closed")
                invitation = null
                departure = null
                current.value = CollaborationView(terminal)
            }
        }
    }

    fun leave() {
        if (departure?.complete("Disconnected") == null) lifetime?.cancel()
    }

    override fun dispose() { lifetime?.cancel() }

    fun copyInvitation() {
        invitation?.let {
            com.intellij.openapi.ide.CopyPasteManager.getInstance()
                .setContents(java.awt.datatransfer.StringSelection(it))
        }
    }

    fun sendChat(text: String) { active?.sendChat(text) }
    fun setChatReading(visible: Boolean) { active?.setChatReading(visible) }
    fun clearChat() { active?.clearChat() }
    fun refreshManifest() { active?.fetchManifest() }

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

    fun publishProject(paths: String) {
        active?.publish(paths.split(';').map(String::trim).filter(String::isNotEmpty).toSet(), ::confirmManifest)
    }

    fun initializeWorkspaceAt(destination: String) = active?.install(destination)
    fun applyProjectChanges() = active?.install(null)
    fun cancelProjectWork() { active?.cancelWork() }
    fun openProjectEntry(entry: ProjectEntry) { active?.openEntry(entry) }
    fun followParticipant(id: ParticipantId?) { active?.follow(id) }

    private fun confirmManifest(manifest: ProjectManifest): Boolean {
        val dialog = object : DialogWrapper(project) {
            init {
                title = "Share Project Files"
                setOKButtonText("Publish Manifest")
                init()
            }

            override fun createCenterPanel(): JComponent {
                val listing = manifest.entries.joinToString("\n") {
                    if (it.kind == ProjectEntryKind.DIRECTORY) "${it.path}/"
                    else "${it.path}  (${it.bytes} bytes, ${it.kind.name.lowercase()})"
                }
                return JBScrollPane(JBTextArea(
                    "Participants can download these on-disk files. Review the list for sensitive content.\n\n$listing",
                    22, 72,
                ).apply { isEditable = false; caretPosition = 0 })
            }
        }
        return dialog.showAndGet()
    }

    private data class Attachment(val file: VirtualFile, val path: String, val job: Job)

    private inner class ActiveSession(
        val manager: DocumentSyncSession,
        val host: Boolean,
        val owner: CoroutineScope,
        val connection: TransportConnection,
        val room: SessionId,
        val selfId: ParticipantId,
    ) {
        private val legacy = mutableSetOf<VirtualFile>()
        private var publishedFiles = emptyMap<String, VirtualFile>()
        private val attachments = mutableMapOf<DocumentId, Attachment>()
        private val opening = Mutex()
        private val provisioning = mutableMapOf<DocumentId, Job>()
        private val bus = project.messageBus.connect()
        private var work: Job? = null
        private var snapshot: ProjectSnapshot? = null
        private var proposed: ProjectSnapshot? = null
        private var workspace: GuestWorkspace? = null
        private var stopping = false
        private val chat = SessionChat(selfId)
        private var chatSend: Job? = null
        private var lastChatAlert = 0L
        var presence: EditorPresence? = null
            private set
        private var presenceJob: Job? = null
        private var followOpen: Job? = null
        private var followDocument: DocumentId? = null
        private val openedForFollow = mutableSetOf<DocumentId>()
        private var rescan: Job? = null
        private var rescanRequested = false
        private val knownLocalText = object : LinkedHashMap<DocumentId, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DocumentId, String>?) = size > ProjectLimits.ENTRIES
        }
        private val base = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }

        fun receiveChat(message: ChatMessage, sender: Participant) {
            if (message.text.length > MAX_CHAT_UNITS) return
            val prefs = settings
            val hidden = chat.receive(message, sender, prefs.chatHistory)
            current.update { it.copy(chat = chat.view(it.chat)) }
            val now = System.nanoTime()
            val away = KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow == null
            if (hidden && away && (prefs.chatNotify || prefs.chatSound) &&
                (lastChatAlert == 0L || now - lastChatAlert >= 3_000_000_000L)) {
                lastChatAlert = now
                if (prefs.chatNotify) Notification("PairSync Chat", "PairSync", "New session chat message",
                    NotificationType.INFORMATION).notify(project)
                if (prefs.chatSound) Toolkit.getDefaultToolkit().beep()
            }
        }

        fun sendChat(text: String) {
            if (stopping || chatSend?.isActive == true) return
            if (text.isBlank() || text.length > MAX_CHAT_UNITS || text.any { it.isISOControl() && it !in "\n\t" }) {
                chatStatus(false, "Enter a message of up to $MAX_CHAT_UNITS characters.")
                return
            }
            chatStatus(true, "Sending…")
            chatSend = owner.launch {
                try {
                    connection.request(ChatSubmit(room, text))
                    current.update { it.copy(chat = it.chat.copy(sending = false,
                        status = "Accepted by relay", accepted = it.chat.accepted + 1)) }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (error: TransportException) {
                    chatStatus(false, if (error.protocolCode != null) "Relay rejected the message"
                        else "Delivery unconfirmed. Your draft was kept.")
                }
            }
        }

        fun setChatReading(visible: Boolean) {
            if (chat.visible == visible) return
            chat.setReading(visible)
            current.update { it.copy(chat = chat.view(it.chat)) }
        }

        fun clearChat() {
            chat.clear()
            current.update { it.copy(chat = chat.view(it.chat.copy(status = ""))) }
        }

        fun trimChat(limit: Int) {
            chat.trim(limit)
            current.update { it.copy(chat = chat.view(it.chat)) }
        }

        private fun chatStatus(sending: Boolean, status: String) {
            current.update { it.copy(chat = it.chat.copy(sending = sending, status = status)) }
        }

        init {
            bus.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) = reconcileEditors()
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) = reconcileEditors()
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    val root = if (host) base else workspace?.root ?: base
                    val path = root?.let { event.newFile?.let { file -> relative(file, root) } }
                    path?.let { current.value.documents[it] }?.let(::status)
                }
            })
            bus.subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
                override fun after(events: List<VFileEvent>) {
                    if (events.any { it is VFileDeleteEvent || it is VFileMoveEvent ||
                            it is VFilePropertyChangeEvent && it.propertyName == VirtualFile.PROP_NAME }) reconcileEditors()
                }
            })
        }

        private fun relative(file: VirtualFile, root: Path): String? {
            if (!file.isValid || !file.isInLocalFileSystem) return null
            val path = file.toNioPath().toAbsolutePath().normalize()
            if (!path.startsWith(root) || path == root) return null
            return root.relativize(path).joinToString("/")
        }

        private fun reconcileEditors() {
            if (stopping) return
            rescanRequested = true
            if (rescan?.isActive == true) return
            rescan = owner.launch {
                // File-editor close and VFS callbacks may fire before the editor manager updates its list.
                yield()
                while (rescanRequested) {
                    rescanRequested = false
                    reconcileOpenFiles()
                }
            }
        }

        private suspend fun reconcileOpenFiles() {
            val open = FileEditorManager.getInstance(project).openFiles
            val manifest = current.value.manifest
            val byPath = manifest.entries.associateBy { it.path }
            val wanted = mutableMapOf<DocumentId, Pair<VirtualFile, String>>()
            for (file in open) {
                if (manifest.revision == 0) {
                    val path = base?.let { relative(file, it) }
                    if (path != null && file in legacy) wanted[documentId(path)] = file to path
                } else {
                    val root = (if (host) base else workspace?.root) ?: continue
                    val path = relative(file, root) ?: continue
                    val entry = byPath[path] ?: continue
                    if (!host && workspace?.entry(path)?.fileId != entry.fileId) continue
                    entry.documentId?.let { wanted[it] = file to path }
                }
            }
            for ((id, attachment) in attachments.toMap()) {
                if (wanted[id] != (attachment.file to attachment.path)) {
                    attachment.job.cancelAndJoin()
                    attachments.remove(id)
                    if (!stopping) {
                        val docs = current.value.documents - attachment.path
                        current.update { it.copy(documents = docs, document = "Shared file closed", sync = it.sync - attachment.path) }
                    }
                }
            }
            for ((id, target) in wanted) {
                val (file, path) = target
                if (id in attachments) continue
                val job = owner.launch(start = CoroutineStart.LAZY) {
                    try {
                        bind(file, path, id)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        updateProgress(path, DocumentProgress(DocumentPhase.RECOVERY_REQUIRED))
                        documentStatus(path, "Out of sync — ${error.message ?: error.javaClass.simpleName}", true)
                    }
                }
                attachments[id] = Attachment(file, path, job)
                job.start()
            }
        }

        fun select(file: VirtualFile) {
            if (current.value.manifest.revision == 0) {
                val path = base?.let { relative(file, it) }
                val blocked = exclusions(project.service<PairSyncProjectSettings>().getState().excludedPaths)
                if (path != null && isSharingExcluded(path, blocked)) {
                    status("This file is excluded by PairSync privacy settings")
                    return
                }
                if (legacy.size >= ProjectLimits.ENTRIES && file !in legacy) {
                    status("Shared file selection limit reached")
                    return
                }
                legacy.add(file)
            }
            attachments.entries.removeIf { it.value.file == file && it.value.job.isCompleted }
            reconcileEditors()
        }

        suspend fun close() {
            stopping = true
            bus.disconnect()
            val jobs = attachments.values.map { it.job } + provisioning.values +
                listOfNotNull(rescan, work, presenceJob, followOpen, chatSend)
            jobs.forEach { it.cancel() }
            jobs.joinAll()
            attachments.clear()
            provisioning.clear()
        }

        fun startPresence() {
            val editorPresence = EditorPresence(project, selfId)
            presence = editorPresence
            presenceJob = owner.launch(start = CoroutineStart.UNDISPATCHED) {
                var published: ActiveDocumentPresence? = null
                var samplesSinceSend = 0
                try {
                    while (isActive) {
                        val view = current.value
                        val session = view.session ?: break
                        val local = editorPresence.capture().takeIf { settings.publishPresence }
                        // A quiet refresh repairs the final state if a relay rate limit dropped a burst.
                        if (local != published || ++samplesSinceSend >= 100) {
                            withContext(Dispatchers.IO) { connection.send(PresenceUpdate(room, local)) }
                            published = local
                            samplesSinceSend = 0
                        }
                        editorPresence.render(session, settings)
                        updateFollowing(editorPresence)
                        val availability = session.participants.keys.mapNotNull { id ->
                            editorPresence.active(id)?.let { id to ParticipantAvailability(it.documentId, it.focused) }
                        }.toMap()
                        val paths = if (view.manifest.revision == 0) attachments.mapValues { it.value.path }
                        else view.manifest.entries.mapNotNull { entry ->
                            entry.documentId?.let { it to entry.path }
                        }.toMap()
                        current.update { it.copy(presence = availability, presencePaths = paths,
                            following = editorPresence.following) }
                        delay(50)
                    }
                } catch (_: TransportException) {
                    // The connection monitor owns socket failure and session teardown.
                } finally {
                    presence = null
                    Disposer.dispose(editorPresence)
                }
            }
        }

        fun participantDeparted(id: ParticipantId) {
            presence?.departed(id)
        }

        fun follow(id: ParticipantId?) {
            if (presence?.following != id) {
                followOpen?.cancel()
                followDocument = null
                presence?.follow(id)
                current.update { it.copy(following = presence?.following) }
            }
        }

        private fun updateFollowing(editorPresence: EditorPresence) {
            val target = editorPresence.following?.let(editorPresence::active)
            if (target == null) {
                followOpen?.cancel()
                followDocument = null
                return
            }
            val id = target.documentId
            if (followDocument != null && followDocument != id && !settings.followFileSwitches) {
                follow(null)
                return
            }
            if (followDocument != id) {
                followOpen?.cancel()
                followDocument = id
                followOpen = owner.launch {
                    try {
                        val existing = attachments[id]?.file
                        val entry = current.value.manifest.entries.firstOrNull { it.documentId == id }
                        val file = existing ?: entry?.let { findFollowFile(it) }
                        if (file == null || !file.isValid) {
                            follow(null)
                            return@launch
                        }
                        val editors = FileEditorManager.getInstance(project)
                        if (editors.selectedFiles.firstOrNull() != file) {
                            if (id !in attachments) openedForFollow.add(id)
                            try {
                                // Open at the IDE's own caret, then scroll once the displayed history catches up.
                                OpenFileDescriptor(project, file).navigate(false)
                                if (!editors.isFileOpen(file)) {
                                    follow(null)
                                    return@launch
                                }
                                reconcileEditors()
                            } finally {
                                if (!editors.isFileOpen(file)) openedForFollow.remove(id)
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        follow(null)
                    }
                }
            }
            if (attachments[id]?.job?.isCompleted == true) {
                follow(null)
                return
            }
            editorPresence.scrollToTarget(target, settings.centerFollowedCaret)
        }

        private suspend fun findFollowFile(entry: ProjectEntry): VirtualFile? {
            val root = (if (host) base else workspace?.root) ?: return null
            if (!host && workspace?.entry(entry.path)?.fileId != entry.fileId) return null
            return withContext(Dispatchers.IO) {
                runCatching {
                    val path = resolveProjectPath(root, entry.path)
                    if (!safeExisting(path).isRegularFile) return@runCatching null
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                }.getOrNull()
            }
        }

        private fun manifestChanged(manifest: ProjectManifest) {
            if (manifest.revision <= current.value.manifest.revision) return
            current.value = current.value.copy(manifest = manifest,
                projectStatus = if (host) "Shared ${manifest.entries.size} entries"
                else "Project manifest r${manifest.revision} available")
            reconcileEditors()
        }

        fun fetchManifest() = projectWork {
            val response = connection.request(GetProjectManifest(room)).message as ProjectManifestReply
            manifestChanged(response.manifest)
        }

        suspend fun projectEvent(message: ProtocolMessage) {
            when (message) {
                is ProjectManifestChanged -> if (message.sessionId == room) manifestChanged(message.manifest)
                is ProjectChunkDemand -> if (host && message.sessionId == room) {
                    val key = message.chunk
                    val source = listOfNotNull(proposed, snapshot).firstOrNull { it.manifest.revision == key.revision }
                    val bytes = source?.contents?.get(key.fileId)
                    val data = withContext(Dispatchers.Default) {
                        if (bytes != null && key.offset < bytes.size) {
                            BinaryPayload.fromBytes(bytes.copyOfRange(key.offset, minOf(bytes.size, key.offset + ProjectLimits.CHUNK_BYTES)))
                        } else null
                    }
                    // An expired/cancelled ticket or disconnected guest must not close the document stream.
                    try {
                        connection.request(SupplyProjectChunk(room, message.ticket, data))
                    } catch (_: TransportException) { }
                }
                is ProjectDocumentNeeded -> if (host && message.sessionId == room && message.documentId !in provisioning) {
                    val id = message.documentId
                    val entry = current.value.manifest.entries.firstOrNull { it.documentId == id } ?: return
                    val job = owner.launch(start = CoroutineStart.LAZY) {
                        try {
                            opening.withLock {
                                if (attachments[id]?.job?.isActive == true) return@withLock
                                val bytes = (proposed ?: snapshot)?.contents?.get(entry.fileId) ?: return@withLock
                                val text = bytes.decodeToString(throwOnInvalidSequence = true)
                                    .removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
                                subscribeHost(id, text)
                                manager.unsubscribe(id)
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            documentStatus(entry.path, "Out of sync — ${error.message ?: error.javaClass.simpleName}", true)
                        } finally {
                            provisioning.remove(id)
                        }
                    }
                    provisioning[id] = job
                    job.start()
                }
                else -> Unit
            }
        }

        fun publish(includes: Set<String>, confirm: (ProjectManifest) -> Boolean) {
            if (!host || !current.value.projectProtocol) return
            projectWork {
                val root = checkNotNull(base) { "Open a local project first" }
                projectStatus("Scanning project files")
                val moved = publishedFiles.mapNotNull { (id, file) -> relative(file, root)?.let { it to id } }.toMap()
                val legacyIds = legacy.mapNotNull { file -> relative(file, root)?.let { it to documentId(it) } }.toMap()
                val blocked = exclusions(project.service<PairSyncProjectSettings>().getState().excludedPaths)
                val candidate = withContext(Dispatchers.IO) { scanProject(root, includes, snapshot, moved, legacyIds, blocked) }
                if (snapshot?.manifest?.entries == candidate.manifest.entries) {
                    projectStatus("Shared project is up to date")
                    return@projectWork
                }
                if (!confirm(candidate.manifest)) {
                    projectStatus("Project sharing cancelled")
                    return@projectWork
                }
                proposed = candidate
                try {
                    connection.request(PublishProjectManifest(room, candidate.manifest))
                    snapshot = candidate
                } catch (error: TransportException) {
                    val published = runCatching {
                        (connection.request(GetProjectManifest(room)).message as ProjectManifestReply).manifest
                    }.getOrNull()
                    if (published != candidate.manifest) throw error
                    snapshot = candidate
                } finally {
                    proposed = null
                }
                publishedFiles = withContext(Dispatchers.IO) {
                    candidate.manifest.entries.mapNotNull { entry ->
                        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve(entry.path))
                            ?.let { entry.fileId to it }
                    }.toMap()
                }
                manifestChanged(candidate.manifest)
            }
        }

        fun install(destination: String?) {
            if (host || current.value.manifest.revision == 0) return
            projectWork {
                val existing = workspace
                if (destination == null && existing == null || destination != null && existing != null) return@projectWork
                val manifest = current.value.manifest
                val transfer = newFileId()
                val total = existing?.downloadSize(manifest) ?: manifest.entries.sumOf { it.bytes }
                var bytes = 0
                current.update { it.copy(transfer = TransferProgress(0, total)) }
                projectStatus("Preparing workspace")
                val download: suspend (Path, ProjectEntry) -> Unit = { path, entry ->
                    downloadProjectFile(path, entry, { offset ->
                        val key = ProjectChunkKey(manifest.revision, entry.fileId, transfer, offset)
                        (connection.request(GetProjectChunk(room, key)).message as ProjectChunkReply).data.toByteArray()
                    }) {
                        bytes += it
                        current.update { state -> state.copy(transfer = TransferProgress(bytes, total)) }
                        projectStatus("Transferred $bytes of $total bytes")
                    }
                }
                try {
                    if (existing != null) {
                        existing.apply(manifest, download) {
                            check(current.value.manifest.revision == manifest.revision) { "Manifest changed. Apply again." }
                        }
                    } else {
                        val root = Path.of(checkNotNull(destination)).toAbsolutePath().normalize()
                        require(ProjectManager.getInstance().openProjects.none { open ->
                            open.basePath?.let { root.startsWith(Path.of(it).toAbsolutePath().normalize()) } == true
                        }) { "Choose a destination outside open IDE projects" }
                        initializeWorkspace(root, manifest, download) {
                            withContext(Dispatchers.EDT) {
                                check(current.value.manifest.revision == manifest.revision) { "Manifest changed. Initialize again." }
                            }
                        }
                        workspace = GuestWorkspace(project, root, manifest)
                        LocalFileSystem.getInstance().refreshNioFiles(listOf(root), true, true, null)
                    }
                    current.value = current.value.copy(workspaceReady = true, workspaceRevision = manifest.revision)
                    projectStatus("Workspace ready at manifest r${manifest.revision}")
                } finally {
                    current.update { it.copy(transfer = null) }
                    withContext(NonCancellable) {
                        if (connection.state.value is TransportState.Connected) {
                            runCatching { connection.request(CancelProjectTransfer(room, transfer)) }
                        }
                    }
                    reconcileEditors()
                }
            }
        }

        fun openEntry(entry: ProjectEntry) {
            if (entry.kind == ProjectEntryKind.DIRECTORY) return
            val root = (if (host) base else workspace?.root) ?: return
            if (!host && workspace?.entry(entry.path)?.fileId != entry.fileId) {
                projectStatus("Apply project changes before opening ${entry.path}")
                return
            }
            projectWork {
                val file = withContext(Dispatchers.IO) {
                    val path = resolveProjectPath(root, entry.path)
                    require(safeExisting(path).isRegularFile) { "Shared file is missing" }
                    LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                } ?: error("Shared file is missing")
                OpenFileDescriptor(project, file).navigate(true)
                reconcileEditors()
            }
        }

        fun cancelWork() { work?.cancel() }

        private fun projectWork(action: suspend () -> Unit) {
            if (stopping || work?.isCompleted == false) return
            current.value = current.value.copy(projectBusy = true)
            work = owner.launch {
                try {
                    action()
                } catch (cancel: CancellationException) {
                    if (!stopping) projectStatus("Project operation cancelled")
                    throw cancel
                } catch (error: Exception) {
                    // Filesystem exceptions can contain absolute paths. Keep those details local.
                    projectStatus("Project operation failed — ${error.message ?: error.javaClass.simpleName}")
                } finally {
                    current.value = current.value.copy(projectBusy = false)
                }
            }
        }

        private fun bindRoot(): Path = checkNotNull(if (host) base else workspace?.root ?: base)

        private suspend fun subscribeHost(id: DocumentId, text: String): SharedText = try {
            manager.subscribe(id, true)
        } catch (error: TransportException) {
            if (error.protocolCode != ProtocolErrorCode.DOCUMENT_NOT_FOUND) throw error
            manager.initialize(id, text)
        }

        private suspend fun subscribeGuest(id: DocumentId): SharedText {
            for (attempt in 0..20) {
                try {
                    return manager.subscribe(id)
                } catch (error: TransportException) {
                    if (error.protocolCode != ProtocolErrorCode.DOCUMENT_NOT_FOUND ||
                        current.value.manifest.revision == 0 || attempt == 20) throw error
                }
                delay(250)
            }
            error("Shared document is unavailable")
        }

        private suspend fun bind(file: VirtualFile, path: String, id: DocumentId) {
            val followingFile = openedForFollow.remove(id)
            val root = bindRoot()
            val nio = file.toNioPath()
            withContext(Dispatchers.IO) {
                if (current.value.manifest.revision == 0) {
                    check(sharedPath(root, nio) == path)
                } else {
                    require(resolveProjectPath(root, path) == nio && safeExisting(nio).isRegularFile)
                }
            }
            val doc = checkNotNull(FileDocumentManager.getInstance().getDocument(file)) { "Choose a text file" }
            updateProgress(path, DocumentProgress(DocumentPhase.OPENING))
            documentStatus(path, "Opening $path", true)
            val initial = doc.immutableCharSequence.toString()
            val installed = workspace?.entry(path)
            val downloadedBaseline = installed != null && !FileDocumentManager.getInstance().isDocumentUnsaved(doc) &&
                withContext(Dispatchers.IO) {
                    val bytes = Files.newInputStream(nio, NOFOLLOW_LINKS).use {
                        it.readNBytes(ProjectLimits.TEXT_BYTES + 1)
                    }
                    sha256(bytes) == installed.sha256 && bytes.decodeToString().removePrefix("\uFEFF")
                        .replace("\r\n", "\n").replace('\r', '\n') == initial
                }
            val mayApplyHistory = downloadedBaseline || installed != null && knownLocalText[id] == sha256(initial.encodeToByteArray())
            val shared = if (host) opening.withLock { subscribeHost(id, initial) } else subscribeGuest(id)
            try {
                bindEditor(path, doc, shared, followingFile) {
                    mayApplyHistory && (!followingFile || !FileDocumentManager.getInstance().isDocumentUnsaved(doc)) &&
                        doc.immutableCharSequence.toString() == initial
                }
            } finally {
                withContext(NonCancellable) {
                    try {
                        if (shared.state.value.unconfirmedEdits > 0) shared.flush()
                        if (shared.state.value.unconfirmedEdits == 0 && shared.text == doc.immutableCharSequence.toString()) {
                            knownLocalText[id] = sha256(shared.text.encodeToByteArray())
                        }
                    } finally {
                        manager.unsubscribe(id)
                    }
                }
            }
        }

        private fun documentStatus(path: String, message: String, select: Boolean = false) {
            val view = current.value
            current.value = view.copy(documents = view.documents + (path to message),
                document = if (select || FileEditorManager.getInstance(project).selectedFiles.any {
                    relative(it, bindRoot()) == path
                }) message else view.document)
        }

        private fun projectStatus(message: String) {
            current.update { it.copy(projectStatus = message) }
        }

        private fun updateProgress(path: String, progress: DocumentProgress) {
            current.update { it.copy(sync = it.sync + (path to progress)) }
        }

        private suspend fun bindEditor(path: String, doc: Document, shared: SharedText, followingFile: Boolean,
            canReplace: () -> Boolean,
        ): Unit = coroutineScope {
            check(doc.isWritable) { "Local document is read-only" }
            val displayed = shared.forkView()
            val failure = CompletableDeferred<Exception>()
            val binding = EditorBinding(project, doc, shared, displayed) { failure.complete(it) }
            try {
                binding.attach {
                    if (canReplace()) return@attach true
                    if (followingFile) return@attach false
                    val answer = Messages.showYesNoDialog(project,
                        "Replace the current local contents of $path with the shared document?",
                        "PairSync — Different File Contents", "Replace Local Contents", "Keep Local Contents",
                        Messages.getQuestionIcon())
                    ensureActive()
                    answer == Messages.YES
                }
                presence?.attach(shared.id, doc, binding)
                launch(Dispatchers.IO) {
                    for (request in binding.flushRequests) shared.flush()
                }
                launch {
                    shared.state.collect {
                        binding.render()
                        val latest = shared.state.value
                        updateProgress(path, DocumentProgress(latest.phase, latest.unconfirmedEdits))
                        documentStatus(path, "$path — ${if (latest.text == doc.immutableCharSequence.toString()) latest.phase.name else "Applying changes"} (r${latest.relayRevision})")
                    }
                }
                throw failure.await()
            } finally {
                presence?.detach(shared.id)
                Disposer.dispose(binding)
            }
        }
    }
}
