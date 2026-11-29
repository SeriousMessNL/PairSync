package dev.pairsync.plugin

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.pairsync.core.model.*
import dev.pairsync.protocol.*
import dev.pairsync.plugin.settings.Palette
import dev.pairsync.plugin.settings.Preferences
import dev.pairsync.relay.RelayConfig
import dev.pairsync.relay.RelayServer
import dev.pairsync.sync.automerge.AutomergeTextDocuments
import dev.pairsync.sync.RelativeTextPositions
import dev.pairsync.sync.session.*
import dev.pairsync.transport.websocket.WebSocketTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.net.URI
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds

class EditorIntegrationTest : BasePlatformTestCase() {
    fun testPresenceUsesDisplayedHistoryAndCleansAllSplits() = runBlocking {
        withTimeout(30.seconds) {
            val relay = withContext(Dispatchers.IO) { RelayServer.start(RelayConfig(port = 0)) }
            val network = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val connection = WebSocketTransport().connect(URI.create("ws://127.0.0.1:${relay.port}/ws"),
                ClientHandshake(listOf(5), UserIdentity(UserId.generate(), "Same name")))
            try {
                val room = connection.request(CreateSessionRequest(SharedProject(ProjectId.generate(), "example")))
                    .message as CreateSessionResponse
                val manager = DocumentSyncSession(connection, room.session.id, AutomergeTextDocuments(), network)
                val other = Participant(ParticipantId.generate(), "Same name", ConnectionState.CONNECTED, 1)
                val third = Participant(ParticipantId.generate(), "Third", ConnectionState.CONNECTED, 2)
                val session = room.session.addParticipant(other).addParticipant(third)
                val factory = EditorFactory.getInstance()
                val id = DocumentId.generate()
                val shared = manager.initialize(id, "a\uD83D\uDE00bc\ndef")
                val document = factory.createDocument(shared.text)
                val editor = factory.createEditor(document, project, EditorKind.MAIN_EDITOR)
                val split = factory.createEditor(document, project, EditorKind.MAIN_EDITOR)
                val binding = EditorBinding(project, document, shared, shared.forkView()) { throw AssertionError(it) }
                val presence = EditorPresence(project, room.selfId)
                fun carets() = listOf(editor, split).map { pane ->
                    pane.inlayModel.getInlineElementsInRange(0, document.textLength).filter { it.renderer is RemoteCaretRenderer }
                }
                fun selections() = listOf(editor, split).map { pane ->
                    pane.markupModel.allHighlighters.filter { it.layer == HighlighterLayer.SELECTION - 1 }
                }
                try {
                    binding.attach()
                    presence.attach(id, document, binding)
                    editor.caretModel.moveToOffset(4)
                    editor.selectionModel.setSelection(3, 9)
                    assertNotNull(editor.caretModel.addCaret(editor.offsetToVisualPosition(0), false))
                    val local = checkNotNull(binding.capture(editor, true))
                    assertEquals(listOf(ResolvedCaret(4, 3 until 9), ResolvedCaret(0, null)), binding.resolve(local))
                    assertTrue(local.focused)
                    val fork = shared.forkView()
                    val future = fork.use {
                        val positions = it as RelativeTextPositions
                        val edit = it.insert(0, "++")!!
                        val caret = PresenceCaret(positions.anchorAt(6)!!, positions.anchorAt(5), positions.anchorAt(11))
                        shared.submitViewEdit(edit)
                        local.copy(heads = positions.positionHeads(), carets = listOf(caret))
                    }
                    presence.receive(PresenceUpdated(session.id, other.id, 2, future), session)
                    presence.receive(PresenceUpdated(session.id, other.id, 1, local), session)
                    presence.receive(PresenceUpdated(SessionId.generate(), third.id, 1, local), session)
                    presence.render(session)
                    assertTrue(carets().all { it.isEmpty() })
                    binding.render()
                    presence.receive(PresenceUpdated(session.id, third.id, 1, future), session)
                    presence.render(session)
                    assertTrue(carets().all { pane -> pane.map { it.offset } == listOf(6, 6) })
                    assertTrue(selections().all { pane ->
                        pane.single().let { it.startOffset == 5 && it.endOffset == 11 &&
                            it.getTextAttributes(editor.colorsScheme)?.backgroundColor?.alpha == 80 }
                    })
                    for (background in listOf(java.awt.Color.WHITE, java.awt.Color.DARK_GRAY)) {
                        assertFalse(participantColor(other, background) == participantColor(third, background))
                    }
                    val themed = Preferences().withPalette(Palette.NORD)
                        .copy(cursorThickness = 5, showLabels = false, selectionOpacity = 50)
                    presence.render(session, themed)
                    assertTrue(carets().all { pane -> pane.all { it.widthInPixels == com.intellij.util.ui.JBUI.scale(6) } })
                    assertTrue(selections().all { pane ->
                        pane.single().getTextAttributes(editor.colorsScheme)?.backgroundColor?.alpha == 144
                    })
                    presence.render(session, themed.copy(showPresence = false))
                    assertTrue(carets().all { it.isEmpty() } && selections().all { it.isEmpty() })
                    presence.follow(other.id)
                    assertEquals(other.id, presence.following)
                    presence.receive(PresenceUpdated(session.id, other.id, 3, null), session)
                    assertNull(presence.following)
                    presence.departed(third.id)
                    presence.render(session)
                    assertTrue(carets().all { it.isEmpty() } && selections().all { it.isEmpty() })

                    presence.receive(PresenceUpdated(session.id, other.id, 4, future), session)
                    presence.render(session)
                    assertTrue(carets().all { it.size == 1 })
                    presence.detach(id)
                    assertTrue(carets().all { it.isEmpty() } && selections().all { it.isEmpty() })
                    presence.attach(id, document, binding)
                    presence.render(session)
                    assertTrue(carets().all { it.size == 1 })
                } finally {
                    Disposer.dispose(presence)
                    assertTrue(carets().all { it.isEmpty() } && selections().all { it.isEmpty() })
                    Disposer.dispose(binding)
                    factory.releaseEditor(split)
                    factory.releaseEditor(editor)
                    manager.close()
                }
            } finally {
                network.cancel()
                connection.close()
                relay.close()
            }
        }
    }

    fun testEditsRacingQueuedRemoteRendering() = runBlocking {
        withTimeout(40.seconds) {
            val relay = withContext(Dispatchers.IO) { RelayServer.start(RelayConfig(port = 0)) }
            val endpoint = URI.create("ws://127.0.0.1:${relay.port}/ws")
            val network = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            suspend fun connect(name: String) = WebSocketTransport().connect(endpoint,
                ClientHandshake(listOf(3), UserIdentity(UserId.generate(), name)))
            val host = connect("Host")
            val guest = connect("Guest")
            try {
                val room = host.request(CreateSessionRequest(SharedProject(ProjectId.generate(), "example"))).message as CreateSessionResponse
                guest.request(JoinSessionRequest(room.session.id, room.invitationToken))
                val a = DocumentSyncSession(host, room.session.id, AutomergeTextDocuments(), network)
                val b = DocumentSyncSession(guest, room.session.id, AutomergeTextDocuments(), network)
                val id = documentId("src/main.rs")
                val original = "a😀bc\n"
                val left = a.initialize(id, original)
                val right = b.subscribe(id)
                val docA = myFixture.configureByText("a.txt", original).viewProvider.document!!
                val docB = myFixture.configureByText("b.txt", "local work").viewProvider.document!!
                val bindA = EditorBinding(project, docA, left, left.forkView()) { throw AssertionError(it) }
                val bindB = EditorBinding(project, docB, right, right.forkView()) { throw AssertionError(it) }
                val split = EditorFactory.getInstance().createEditor(docB, project)
                try {
                    bindA.attach()
                    assertTrue(runCatching { bindB.attach { false } }.isFailure)
                    assertEquals("local work", docB.text)
                    bindB.attach { true }
                    assertEquals(original, docB.text)
                    WriteCommandAction.runWriteCommandAction(project) { docA.insertString(0, "//\n") }
                    left.flush()
                    right.state.first { it.relayRevision == 1 }
                    // B still displays the original offsets while its network replica has advanced.
                    WriteCommandAction.runWriteCommandAction(project) {
                        docB.replaceString(1, 3, "🌍")
                        split.document.deleteString(4, 5)
                    }
                    right.flush()
                    for (shared in listOf(left, right)) shared.state.first { it.relayRevision == 3 && it.phase == DocumentPhase.READY }
                    bindA.render()
                    bindB.render()
                    assertEquals("//\na🌍b\n", docA.text)
                    assertEquals(docA.text, docB.text)
                    assertEquals(0, left.state.value.unconfirmedEdits + right.state.value.unconfirmedEdits)
                } finally {
                    EditorFactory.getInstance().releaseEditor(split)
                    Disposer.dispose(bindA)
                    Disposer.dispose(bindB)
                }
                WriteCommandAction.runWriteCommandAction(project) { docA.setText("detached") }
                assertEquals(right.text, left.text)
                a.unsubscribe(id)
                assertEquals(right.text, a.subscribe(id, true).text)
                relay.close()
                right.state.first { it.phase == DocumentPhase.CLOSED }
                a.close()
                b.close()
            } finally {
                network.cancel()
                host.close()
                guest.close()
                relay.close()
            }
        }
    }

    fun testRealPathContainment() {
        val root = Files.createTempDirectory("pairsync-path")
        val outside = Files.createTempFile(root.parent, "outside", ".rs")
        val inside = Files.createFile(root.resolve("example.rs"))
        try {
            assertEquals("example.rs", sharedPath(root, inside))
            assertTrue(runCatching { sharedPath(root, root.resolve("..").resolve(outside.fileName)) }.isFailure)
        } finally {
            Files.delete(inside)
            Files.delete(root)
            Files.delete(outside)
        }
    }
}

