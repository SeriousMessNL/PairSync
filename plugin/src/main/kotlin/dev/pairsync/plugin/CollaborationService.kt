package dev.pairsync.plugin

import com.intellij.openapi.application.EDT
import com.intellij.openapi.components.Service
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
import dev.pairsync.protocol.*
import dev.pairsync.sync.automerge.AutomergeTextDocuments
import dev.pairsync.sync.session.*
import dev.pairsync.transport.*
import dev.pairsync.transport.websocket.WebSocketTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.net.URI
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
                        socket = WebSocketTransport().connect(uri, ClientHandshake(listOf(3, 4), identity))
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
                                    is ParticipantLeft -> session.removeParticipant(event.participantId)
                                    is ParticipantUpdated -> session.updateParticipant(event.participant)
                                    is SessionEnded -> { ended.complete("Session ended by host"); session }
                                    else -> session
                                }
                                current.value = current.value.copy(session = updated)
                            }
                        }
                        val session = ActiveSession(manager, join == null, this, connection, room.id)
                        active = session
                        current.value = CollaborationView("Connected", room, join == null, busy = true,
                            projectProtocol = (connection.state.value as? TransportState.Connected)?.version == 4)
                        if (join != null && current.value.projectProtocol) session.fetchManifest()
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

    fun publishProject(paths: String) {
        active?.publish(paths.split(';').map(String::trim).filter(String::isNotEmpty).toSet(), ::confirmManifest)
    }

    fun initializeWorkspaceAt(destination: String) = active?.install(destination)
    fun applyProjectChanges() = active?.install(null)
    fun cancelProjectWork() { active?.cancelWork() }
    fun openProjectEntry(entry: ProjectEntry) { active?.openEntry(entry) }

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
        private var rescan: Job? = null
        private var rescanRequested = false
        private val knownLocalText = object : LinkedHashMap<DocumentId, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<DocumentId, String>?) = size > ProjectLimits.ENTRIES
        }
        private val base = project.basePath?.let { Path.of(it).toAbsolutePath().normalize() }

        init {
            bus.subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
                override fun fileOpened(source: FileEditorManager, file: VirtualFile) = reconcileEditors()
                override fun fileClosed(source: FileEditorManager, file: VirtualFile) = reconcileEditors()
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    val path = event.newFile?.let { file -> relative(file, bindRoot()) }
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
                        current.value = current.value.copy(documents = docs, document = "Shared file closed")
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
                        documentStatus(path, "Out of sync — ${error.message ?: error.javaClass.simpleName}", true)
                    }
                }
                attachments[id] = Attachment(file, path, job)
                job.start()
            }
        }

        fun select(file: VirtualFile) {
            if (current.value.manifest.revision == 0) {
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
            val jobs = attachments.values.map { it.job } + provisioning.values + listOfNotNull(rescan, work)
            jobs.forEach { it.cancel() }
            jobs.joinAll()
            attachments.clear()
            provisioning.clear()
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
                val candidate = withContext(Dispatchers.IO) { scanProject(root, includes, snapshot, moved, legacyIds) }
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
                projectStatus("Preparing workspace")
                val download: suspend (Path, ProjectEntry) -> Unit = { path, entry ->
                    downloadProjectFile(path, entry, { offset ->
                        val key = ProjectChunkKey(manifest.revision, entry.fileId, transfer, offset)
                        (connection.request(GetProjectChunk(room, key)).message as ProjectChunkReply).data.toByteArray()
                    }) {
                        bytes += it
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
                bindEditor(path, doc, shared) { mayApplyHistory && doc.immutableCharSequence.toString() == initial }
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

        private suspend fun bindEditor(path: String, doc: Document, shared: SharedText,
            canReplace: () -> Boolean,
        ): Unit = coroutineScope {
            check(doc.isWritable) { "Local document is read-only" }
            val displayed = shared.forkView()
            val failure = CompletableDeferred<Exception>()
            val binding = EditorBinding(project, doc, shared, displayed) { failure.complete(it) }
            try {
                binding.attach {
                    if (canReplace()) return@attach true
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
                        documentStatus(path, "$path — ${if (latest.text == doc.immutableCharSequence.toString()) latest.phase.name else "Applying changes"} (r${latest.relayRevision})")
                    }
                }
                throw failure.await()
            } finally {
                Disposer.dispose(binding)
            }
        }
    }
}
