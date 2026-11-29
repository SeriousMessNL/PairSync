package dev.pairsync.demo

import dev.pairsync.core.model.DocumentId
import dev.pairsync.protocol.*
import dev.pairsync.sync.session.DocumentPhase
import dev.pairsync.transport.TransportException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class ProjectSyncIntegrationTest {
    private val fileId = UUID.randomUUID().toString()
    private val transfer = UUID.randomUUID().toString()
    private val data = ByteArray(ProjectLimits.CHUNK_BYTES + 13) { it.toByte() }

    private fun binary(path: String = "image.bin") =
        ProjectEntry(path, fileId, ProjectEntryKind.BINARY, data.size,
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)))

    @Test
    fun chunkRoutingIsBoundedCorrelatedAndAuthorized() = runBlocking {
        withTimeout(30.seconds) {
            withLocalRelay {
                val host = connect("host", 4)
                val guest = connect("guest", 4)
                val stranger = connect("stranger", 4)
                val room = create(host)
                val id = room.session.id
                create(stranger)
                join(guest, room)
                val manifest = ProjectManifest(1, listOf(binary()))
                val publish = PublishProjectManifest(id, manifest)
                assertEquals(ProtocolErrorCode.NOT_AUTHORIZED,
                    assertFailsWith<TransportException> { guest.request(publish) }.protocolCode)
                host.request(publish)
                assertEquals(ProtocolErrorCode.REVISION_CONFLICT,
                    assertFailsWith<TransportException> { host.request(publish) }.protocolCode)
                assertEquals(manifest, (guest.request(GetProjectManifest(id)).message as ProjectManifestReply).manifest)
                assertEquals(ProtocolErrorCode.NOT_AUTHORIZED,
                    assertFailsWith<TransportException> { stranger.request(GetProjectManifest(id)) }.protocolCode)
                val key = ProjectChunkKey(1, fileId, transfer, 0)
                assertEquals(ProtocolErrorCode.NOT_AUTHORIZED, assertFailsWith<TransportException> {
                    guest.request(GetProjectChunk(id, key.copy(fileId = UUID.randomUUID().toString())))
                }.protocolCode)
                assertEquals(ProtocolErrorCode.NOT_AUTHORIZED, assertFailsWith<TransportException> {
                    stranger.request(GetProjectChunk(id, key))
                }.protocolCode)
                suspend fun demand() = host.incoming.first { it.message is ProjectChunkDemand }.message as ProjectChunkDemand
                for (offset in listOf(0, ProjectLimits.CHUNK_BYTES)) {
                    val request = GetProjectChunk(id, key.copy(offset = offset))
                    val reply = async { guest.request(request).message as ProjectChunkReply }
                    val event = demand()
                    assertEquals(request.chunk, event.chunk)
                    val bytes = data.copyOfRange(offset, minOf(data.size, offset + ProjectLimits.CHUNK_BYTES))
                    assertEquals(ProtocolErrorCode.NOT_AUTHORIZED, assertFailsWith<TransportException> {
                        guest.request(SupplyProjectChunk(id, event.ticket, BinaryPayload.fromBytes(bytes)))
                    }.protocolCode)
                    host.request(SupplyProjectChunk(id, event.ticket, BinaryPayload.fromBytes(bytes)))
                    assertContentEquals(bytes, reply.await().data.toByteArray())
                }
                val malformed = async { runCatching { guest.request(GetProjectChunk(id, key)) } }
                host.request(SupplyProjectChunk(id, demand().ticket, BinaryPayload.fromBytes(byteArrayOf(1))))
                assertEquals(ProtocolErrorCode.INVALID_REQUEST, (malformed.await().exceptionOrNull() as TransportException).protocolCode)
                val cancelled = async { runCatching { guest.request(GetProjectChunk(id, key)) } }
                val unused = demand()
                guest.request(CancelProjectTransfer(id, transfer))
                assertEquals(ProtocolErrorCode.INVALID_REQUEST, (cancelled.await().exceptionOrNull() as TransportException).protocolCode)
                host.request(SupplyProjectChunk(id, unused.ticket, null))
                val stale = async { runCatching { guest.request(GetProjectChunk(id, key)) } }
                demand()
                host.request(PublishProjectManifest(id, ProjectManifest(2, listOf(binary("new.bin")))))
                assertEquals(ProtocolErrorCode.REVISION_CONFLICT, (stale.await().exceptionOrNull() as TransportException).protocolCode)
                val shutdown = async { runCatching { guest.request(GetProjectChunk(id, key.copy(revision = 2)), 2.seconds) } }
                demand()
                host.request(LeaveSession(id))
                guest.incoming.first { it.message is SessionEnded }
                assertTrue(shutdown.await().isFailure)
            }
        }
    }

    @Test
    fun simultaneousDocumentsRetainSeparateHistoriesAcrossRenameAndReopen() = runBlocking {
        withTimeout(30.seconds) {
            withLocalRelay {
                val host = connect("host", 4)
                val guest = connect("guest", 4)
                val room = create(host)
                val id = room.session.id
                join(guest, room)
                val leftId = DocumentId.generate()
                val rightId = DocumentId.generate()
                fun text(path: String, doc: DocumentId) =
                    ProjectEntry(path, doc.value.toString(), ProjectEntryKind.TEXT, 0, "0".repeat(64), doc)
                val first = text("a.rs", leftId)
                val second = text("b.rs", rightId)
                host.request(PublishProjectManifest(id, ProjectManifest(1, listOf(first, second))))
                val a = documents(host, room)
                val b = documents(guest, room)
                val al = a.initialize(leftId, "[A]")
                val ar = a.initialize(rightId, "[B]")
                val bl = b.subscribe(leftId)
                val br = b.subscribe(rightId)
                al.insert(0, "host")
                br.insert(3, "guest")
                coroutineScope { launch { al.flush() }; launch { br.flush() } }
                assertEquals("host[A]", bl.state.first { it.relayRevision == 1 }.text)
                assertEquals("[B]guest", ar.state.first { it.relayRevision == 1 }.text)
                b.unsubscribe(leftId)
                assertEquals(DocumentPhase.CLOSED, bl.state.value.phase)
                host.request(PublishProjectManifest(id, ProjectManifest(2, listOf(second, first.copy(path = "renamed.rs")))))
                ar.insert(0, "other")
                al.insert(7, "!")
                coroutineScope { launch { al.flush() }; launch { ar.flush() } }
                val reopened = b.subscribe(leftId)
                assertEquals("host[A]!", reopened.text)
                assertEquals("other[B]guest", br.state.first { it.relayRevision == 2 }.text)
                val late = connect("late", 4)
                join(late, room)
                val c = documents(late, room)
                assertEquals(reopened.text, c.subscribe(leftId).text)
                assertEquals(br.text, c.subscribe(rightId).text)
                c.unsubscribe(leftId)
                host.request(PublishProjectManifest(id, ProjectManifest(3, listOf(second))))
                assertEquals(ProtocolErrorCode.DOCUMENT_NOT_FOUND,
                    assertFailsWith<TransportException> { c.subscribe(leftId) }.protocolCode)
            }
        }
    }
}
