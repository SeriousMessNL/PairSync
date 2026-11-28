package dev.pairsync.plugin

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.pairsync.core.model.*
import dev.pairsync.protocol.*
import dev.pairsync.relay.RelayConfig
import dev.pairsync.relay.RelayServer
import dev.pairsync.sync.automerge.AutomergeTextDocuments
import dev.pairsync.sync.session.*
import dev.pairsync.transport.websocket.WebSocketTransport
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.net.URI
import java.nio.file.Files
import kotlin.time.Duration.Companion.seconds

class EditorIntegrationTest : BasePlatformTestCase() {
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

