package dev.pairsync.protocol

import java.time.Instant
import java.util.UUID
import dev.pairsync.core.model.ChatMessage
import dev.pairsync.core.model.ChatMessageId
import dev.pairsync.core.model.ConnectionState
import dev.pairsync.core.model.CursorPosition
import dev.pairsync.core.model.DocumentId
import dev.pairsync.core.model.Participant
import dev.pairsync.core.model.ParticipantId
import dev.pairsync.core.model.ProjectId
import dev.pairsync.core.model.SelectionRange
import dev.pairsync.core.model.Session
import dev.pairsync.core.model.SessionId
import dev.pairsync.core.model.SharedProject
import dev.pairsync.core.model.UserId
import dev.pairsync.core.model.UserIdentity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class ProtocolCodecTest {
    private val requestId = RequestId(uuid(1))
    private val project = SharedProject(ProjectId(uuid(2)), "PairSync")
    private val invitation = InvitationToken("a".repeat(43))
    private val host = Participant(ParticipantId(uuid(3)), "Alex", ConnectionState.CONNECTED)
    private val guest = Participant(ParticipantId(uuid(4)), "Sam", ConnectionState.RECONNECTING)
    private val identity = UserIdentity(UserId(uuid(5)), "Alex")
    private val session = Session(
        SessionId(uuid(6)), project.id, host.id, mapOf(host.id to host, guest.id to guest),
    )
    private val documentId = DocumentId(uuid(7))
    private val sentAt = Instant.parse("2026-11-28T14:15:16.123456789Z")
    private val chat = ChatMessage(ChatMessageId(uuid(8)), host.id, "Hi 👋\nReady to pair?", sentAt)
    private val cursor = CursorPosition(4)
    private val selection = SelectionRange(cursor, CursorPosition(9))
    private val binaryPayload = BinaryPayload.fromBytes(byteArrayOf(0, 1, -1, -128))
    private val chatBroadcast = ProtocolEnvelope(ChatBroadcast(session.id, chat))

    @TestFactory
    fun everyMessageRoundTripsWithItsStableType(): List<DynamicTest> {
        val cases = mapOf(
            "client_handshake" to correlated(ClientHandshake(listOf(1, 2), identity)),
            "server_handshake" to correlated(ServerHandshake(2)),
            "ping" to correlated(Ping),
            "pong" to correlated(Pong),
            "protocol_error" to ProtocolEnvelope(
                ProtocolError(ProtocolErrorCode.UNSUPPORTED_VERSION, "No common version", listOf(2)),
                requestId,
            ),
            "create_session_request" to correlated(CreateSessionRequest(project)),
            "create_session_response" to correlated(CreateSessionResponse(session, host.id, invitation)),
            "join_session_request" to correlated(JoinSessionRequest(session.id, invitation)),
            "join_session_response" to correlated(JoinSessionResponse(session, guest.id)),
            "leave_session" to correlated(LeaveSession(session.id)),
            "participant_joined" to ProtocolEnvelope(ParticipantJoined(session.id, guest)),
            "participant_left" to ProtocolEnvelope(ParticipantLeft(session.id, guest.id)),
            "participant_updated" to ProtocolEnvelope(ParticipantUpdated(session.id, guest)),
            "update_participant" to correlated(UpdateParticipant(session.id, "New name")),
            "session_ended" to ProtocolEnvelope(SessionEnded(session.id)),
            "command_acknowledgement" to correlated(CommandAcknowledgement(session.id)),
            "document_subscribe" to correlated(DocumentSubscribe(session.id, documentId)),
            "document_unsubscribe" to correlated(DocumentUnsubscribe(session.id, documentId)),
            "document_snapshot" to correlated(DocumentSnapshot(session.id, documentId, binaryPayload, 0)),
            "publish_document_snapshot" to correlated(PublishDocumentSnapshot(session.id, documentId, binaryPayload)),
            "sync_payload" to correlated(SyncPayload(session.id, documentId, binaryPayload)),
            "sync_acknowledgement" to correlated(SyncAcknowledgement(session.id, documentId, 1)),
            "cursor_update" to ProtocolEnvelope(CursorUpdate(session.id, documentId, cursor)),
            "cursor_updated" to ProtocolEnvelope(CursorUpdated(session.id, documentId, host.id, cursor)),
            "selection_update" to ProtocolEnvelope(SelectionUpdate(session.id, documentId, selection)),
            "selection_updated" to ProtocolEnvelope(SelectionUpdated(session.id, documentId, host.id, selection)),
            "chat_submit" to correlated(ChatSubmit(session.id, chat.text)),
            "chat_broadcast" to chatBroadcast,
        )

        return cases.map { (type, envelope) ->
            dynamicTest(type) {
                val wire = ProtocolCodec.encode(envelope)
                val header = Json.parseToJsonElement(wire).jsonObject
                assertEquals(envelope, ProtocolCodec.decode(wire))
                assertEquals(Json.parseToJsonElement(envelope.version.toString()), header["version"])
                assertEquals(type, header["type"]?.jsonPrimitive?.content)
                val expectedKeys = if (envelope.requestId == null) {
                    setOf("version", "type", "payload")
                } else {
                    setOf("version", "type", "payload", "requestId")
                }
                assertEquals(expectedKeys, header.keys)
                assertEquals(envelope.requestId?.value?.toString(), header["requestId"]?.jsonPrimitive?.content)
            }
        }
    }

    @Test
    fun handshakeUsesPlainUuidStringsAndNumericVersions() {
        val wire = ProtocolCodec.encode(correlated(ClientHandshake(listOf(2, 1), identity)))
        val expected = frame(
            "client_handshake",
            """{"supportedVersions":[2,1],"identity":{"id":"${identity.id.value}","displayName":"Alex"}}""",
        )
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(wire))
    }

    @Test
    fun uppercaseUuidInputIsNormalizedAndRequestIdsAreDistinct() {
        val upper = "FABCDEF0-1234-4ABC-8ABC-ABCDEF012345"
        val envelope = ProtocolCodec.decode(frame("ping", request = "\"$upper\""))
        val encoded = Json.parseToJsonElement(ProtocolCodec.encode(envelope)).jsonObject
        assertEquals(RequestId(UUID.fromString(upper)), envelope.requestId)
        assertEquals(upper.lowercase(), encoded["requestId"]?.jsonPrimitive?.content)
        assertNotEquals(RequestId.generate(), RequestId.generate())
    }

    @Test
    fun timestampsUseIso8601AndPreserveNanosecondsAndPreEpochInstants() {
        val wire = ProtocolCodec.encode(chatBroadcast)
        val expected = frame(
            "chat_broadcast",
            """{"sessionId":"${session.id.value}","message":{"id":"${chat.id.value}","senderId":"${host.id.value}","text":"Hi 👋\nReady to pair?","sentAt":"2026-11-28T14:15:16.123456789Z"}}""",
            request = null,
        )
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(wire))
        val beforeEpoch = chat.copy(sentAt = Instant.ofEpochSecond(-1, 999_999_999))
        val decoded = ProtocolCodec.decode(wire.replace(sentAt.toString(), "1969-12-31T23:59:59.999999999Z"))
        assertEquals(ProtocolEnvelope(ChatBroadcast(session.id, beforeEpoch)), decoded)
    }

    @Test
    fun binaryPayloadRoundTripsAllByteValuesAndOwnsItsData() {
        val bytes = ByteArray(256) { it.toByte() }
        val expected = bytes.copyOf()
        val payload = BinaryPayload.fromBytes(bytes)
        bytes.fill(0)
        payload.toByteArray().fill(0)

        val decoded = roundTrip(correlated(SyncPayload(session.id, documentId, payload))).message as SyncPayload

        assertContentEquals(expected, decoded.payload.toByteArray())
        assertEquals(BinaryPayload.fromBytes(expected), decoded.payload)
        assertNotEquals(BinaryPayload.fromBytes(bytes), decoded.payload)
    }

    @Test
    fun binaryPayloadUsesPaddedBase64AndSupportsEmptyBytes() {
        val wire = ProtocolCodec.encode(correlated(SyncPayload(session.id, documentId, binaryPayload)))
        val expected = frame(
            "sync_payload", """{"sessionId":"${session.id.value}","documentId":"${documentId.value}","payload":"AAH/gA=="}""",
        )
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(wire))
        val decoded = ProtocolCodec.decode(wire.replace("AAH/gA==", "")).message as SyncPayload
        assertEquals(BinaryPayload.fromBytes(byteArrayOf()), decoded.payload)
        assertContentEquals(byteArrayOf(), decoded.payload.toByteArray())
    }

    @Test
    fun requestAndResponsePairsKeepTheirCorrelationAndErrorsMayBeUncorrelated() {
        val pairs = listOf(
            ClientHandshake(listOf(2), identity) to ServerHandshake(2),
            Ping to Pong,
            CreateSessionRequest(project) to CreateSessionResponse(session, host.id, invitation),
            JoinSessionRequest(session.id, invitation) to JoinSessionResponse(session, guest.id),
            DocumentSubscribe(session.id, documentId) to DocumentSnapshot(session.id, documentId, binaryPayload, 0),
            SyncPayload(session.id, documentId, binaryPayload) to SyncAcknowledgement(session.id, documentId, 1),
        )
        val error = ProtocolError(ProtocolErrorCode.INVALID_REQUEST, "Request rejected")

        pairs.forEachIndexed { index, (request, response) ->
            val id = RequestId(uuid(index + 20))
            assertEquals(id, roundTrip(ProtocolEnvelope(request, id)).requestId)
            assertEquals(id, roundTrip(ProtocolEnvelope(response, id)).requestId)
            assertEquals(id, roundTrip(ProtocolEnvelope(error, id)).requestId)
        }
        assertEquals(ProtocolEnvelope(error), roundTrip(ProtocolEnvelope(error)))
    }

    @Test
    fun nullSelectionClearsPresenceAndEmptyRangeRemainsDistinct() {
        val clearing = ProtocolEnvelope(SelectionUpdate(session.id, documentId, null))
        val broadcast = ProtocolEnvelope(SelectionUpdated(session.id, documentId, host.id, null))
        val emptySelection = ProtocolEnvelope(SelectionUpdate(session.id, documentId, SelectionRange(cursor, cursor)))

        assertEquals(clearing, roundTrip(clearing))
        assertEquals(broadcast, roundTrip(broadcast))
        assertEquals(emptySelection, roundTrip(emptySelection))
        assertNotEquals(clearing, roundTrip(emptySelection))
    }

    @Test
    fun allCoreConnectionStatesRoundTripInParticipantEvents() {
        for (state in ConnectionState.entries) {
            val update = ProtocolEnvelope(ParticipantUpdated(session.id, guest.copy(connectionState = state)))
            assertEquals(update, roundTrip(update))
        }
    }

    @Test
    fun negotiationSelectsTheHighestCommonVersionOrReportsNoOverlap() {
        assertEquals(1, ProtocolVersion.BOOTSTRAP)
        assertEquals(2, ProtocolVersion.negotiate(listOf(9, 2, 1)))
        assertEquals(2, ProtocolVersion.negotiate(listOf(1, 2, 9)))
        assertEquals(3, ProtocolVersion.negotiate(listOf(1, 2, 3)))
        assertEquals(4, ProtocolVersion.negotiate(listOf(1, 3, 4)))
        assertEquals(5, ProtocolVersion.negotiate(listOf(3, 5, 4)))
        assertEquals(6, ProtocolVersion.negotiate(listOf(1, 6)))
        assertNull(ProtocolVersion.negotiate(listOf(1, 7)))
        assertNull(ProtocolVersion.negotiate(emptyList()))
        val futureOnly = correlated(ClientHandshake(listOf(9), identity))
        assertEquals(futureOnly, roundTrip(futureOnly))
    }

    @Test
    fun relativePresenceIsAtomicBoundedAndVersioned() {
        val active = ActiveDocumentPresence(documentId, listOf("a".repeat(64)),
            listOf(PresenceCaret("s"), PresenceCaret("5@0123", "3@0123", "e")), true)
        val update = ProtocolEnvelope(PresenceUpdate(session.id, active))
        val broadcast = ProtocolEnvelope(PresenceUpdated(session.id, guest.id, 3, active))
        assertEquals(update, roundTrip(update))
        assertEquals(broadcast, roundTrip(broadcast))
        val encoded = ProtocolCodec.encode(broadcast)
        assertDecodeError(encoded.replace("\"version\":6", "\"version\":4"), ProtocolErrorCode.UNSUPPORTED_VERSION, null)
        assertDecodeError(encoded.replace("\"sequence\":3", "\"sequence\":0"), ProtocolErrorCode.MALFORMED_MESSAGE, null)
        assertDecodeError(encoded.replace("5@0123", "4@123"), ProtocolErrorCode.MALFORMED_MESSAGE, null)
        assertDecodeError(encoded.replace("\"end\":\"e\"", "\"end\":null"), ProtocolErrorCode.MALFORMED_MESSAGE, null)
        assertFailsWith<IllegalArgumentException> { active.copy(carets = List(MAX_PRESENCE_CARETS + 1) { PresenceCaret("s") }) }
    }

    @Test
    fun encodingRevalidatesVersionListsSuppliedByCallers() {
        val versions = mutableListOf(1)
        val handshake = correlated(ClientHandshake(versions, identity))
        val error = ProtocolEnvelope(ProtocolError(ProtocolErrorCode.UNSUPPORTED_VERSION, "No common version", versions))
        versions.clear()

        assertFailsWith<IllegalArgumentException> { ProtocolCodec.encode(handshake) }
        assertFailsWith<IllegalArgumentException> { ProtocolCodec.encode(error) }
    }

    @Test
    fun repeatedObjectMembersAreRejectedIncludingEscapedNames() {
        val nested = frame("server_handshake", """{"selectedVersion":2,"selectedVersi\u006fn":1}""")
        val topLevel = frame("ping").replace("\"type\":\"ping\"", "\"type\":\"pong\",\"type\":\"ping\"")
        assertDecodeError(nested, ProtocolErrorCode.MALFORMED_MESSAGE, null)
        assertDecodeError(topLevel, ProtocolErrorCode.MALFORMED_MESSAGE, null)
    }

    @Test
    fun invitationIsRequiredAndItsStringRepresentationIsRedacted() {
        val request = JoinSessionRequest(session.id, invitation)
        val wire = ProtocolCodec.encode(correlated(request))
        assertEquals(invitation.value, Json.parseToJsonElement(wire).jsonObject["payload"]
            ?.jsonObject?.get("invitationToken")?.jsonPrimitive?.content)
        assertEquals("InvitationToken(redacted)", invitation.toString())
        assertFailsWith<IllegalArgumentException> { InvitationToken("invalid") }
        assertDecodeError(frame("join_session_request", """{"sessionId":"${session.id.value}"}"""),
            ProtocolErrorCode.MALFORMED_MESSAGE)
    }

    @Test
    fun unsupportedVersionsHaveTheirOwnErrorAndKeepValidCorrelation() {
        assertDecodeError(frame("ping", version = "1"), ProtocolErrorCode.UNSUPPORTED_VERSION)
        assertDecodeError(frame("new_type", version = "7"), ProtocolErrorCode.UNSUPPORTED_VERSION)
        assertDecodeError(frame("server_handshake", """{"selectedVersion":1}"""), ProtocolErrorCode.UNSUPPORTED_VERSION)
        assertFailsWith<IllegalArgumentException> { ProtocolCodec.encode(ProtocolEnvelope(Ping, requestId, 1)) }
        assertFailsWith<IllegalArgumentException> { ProtocolCodec.encode(correlated(ServerHandshake(1))) }
    }

    @Test
    fun unknownMessageTypesHaveTheirOwnErrorWithOrWithoutCorrelation() {
        assertDecodeError(frame("made_up"), ProtocolErrorCode.UNKNOWN_MESSAGE_TYPE)
        assertDecodeError(frame("PING", request = null), ProtocolErrorCode.UNKNOWN_MESSAGE_TYPE, null)
    }

    @Test
    fun envelopeConstructorEnforcesCorrelationAndBootstrapVersion() {
        assertFailsWith<IllegalArgumentException> { ProtocolEnvelope(Ping) }
        assertFailsWith<IllegalArgumentException> { ProtocolEnvelope(ParticipantLeft(session.id, guest.id), requestId) }
        assertFailsWith<IllegalArgumentException> { ProtocolEnvelope(Ping, requestId, 0) }
        assertFailsWith<IllegalArgumentException> { ProtocolEnvelope(ClientHandshake(listOf(1), identity), requestId, 2) }
    }

    @TestFactory
    fun malformedEnvelopesHaveStableErrors(): List<DynamicTest> {
        val cases = mapOf(
            "invalid JSON" to ("{" to null),
            "trailing JSON" to (frame("ping") + " {}" to null),
            "top-level array" to ("[]" to null),
            "missing version" to ("""{"type":"ping","payload":{}}""" to null),
            "quoted version" to (frame("ping", version = "\"1\"") to requestId),
            "fractional version" to (frame("ping", version = "1.0") to requestId),
            "out of range version" to (frame("ping", version = "2147483648") to requestId),
            "zero version" to (frame("ping", version = "0") to requestId),
            "negative version" to (frame("ping", version = "-1") to requestId),
            "numeric type" to ("""{"version":1,"type":1,"payload":{}}""" to null),
            "blank type" to (frame(" ") to requestId),
            "missing type" to ("""{"version":1,"payload":{}}""" to null),
            "missing payload" to ("""{"version":1,"type":"ping"}""" to null),
            "null payload" to (frame("ping", "null") to requestId),
            "array payload" to (frame("ping", "[]") to requestId),
            "unknown envelope field" to ("""{"version":2,"type":"ping","payload":{},"other":1}""" to null),
            "missing correlation" to (frame("ping", request = null) to null),
            "invalid correlation" to (frame("ping", request = "\"1-1-1-1-1\"") to null),
            "numeric correlation" to (frame("ping", request = "123") to null),
            "null correlation" to (frame("ping", request = "null") to null),
            "unexpected correlation" to (frame(
                "participant_left", """{"sessionId":"${session.id.value}","participantId":"${guest.id.value}"}""",
            ) to requestId),
            "excessively nested JSON" to (frame("ping", """{"a":${"[".repeat(35)}0${"]".repeat(35)}}""") to null),
        )

        return cases.map { (name, case) ->
            dynamicTest(name) { assertDecodeError(case.first, ProtocolErrorCode.MALFORMED_MESSAGE, case.second) }
        }
    }

    @TestFactory
    fun malformedPayloadsAreRejected(): List<DynamicTest> {
        val docFields = """"sessionId":"${session.id.value}","documentId":"${documentId.value}""""
        val handshake = ProtocolCodec.encode(correlated(ClientHandshake(listOf(1), identity)))
        val sessionResponse = ProtocolCodec.encode(correlated(JoinSessionResponse(session, guest.id)))
        val chatWire = ProtocolCodec.encode(chatBroadcast)
        val cases = mapOf(
            "unexpected field in ping" to (frame("ping", """{"extra":1}""") to requestId),
            "missing session id" to (frame("join_session_request") to requestId),
            "short UUID" to (frame("join_session_request", """{"sessionId":"1-1-1-1-1"}""") to requestId),
            "invalid timestamp" to (chatWire.replace(sentAt.toString(), "2026-99-01T00:00:00Z") to null),
            "numeric timestamp" to (chatWire.replace("\"$sentAt\"", "0") to null),
            "blank chat" to (frame("chat_submit", """{"sessionId":"${session.id.value}","text":" "}""") to requestId),
            "numeric chat" to (frame("chat_submit", """{"sessionId":"${session.id.value}","text":123}""") to requestId),
            "client-supplied chat sender" to (frame(
                "chat_submit",
                """{"sessionId":"${session.id.value}","text":"hi","senderId":"${host.id.value}"}""",
            ) to requestId),
            "negative cursor" to (frame("cursor_update", """{$docFields,"position":-1}""", request = null) to null),
            "quoted cursor" to (frame("cursor_update", """{$docFields,"position":"1"}""", request = null) to null),
            "backwards selection" to (frame(
                "selection_update", """{$docFields,"selection":{"start":9,"endExclusive":1}}""", request = null,
            ) to null),
            "missing selection" to (frame("selection_update", """{$docFields}""", request = null) to null),
            "empty version offer" to (handshake.replace("[1]", "[]") to requestId),
            "duplicate version offer" to (handshake.replace("[1]", "[1,1]") to requestId),
            "quoted version offer" to (handshake.replace("[1]", "[\"1\"]") to requestId),
            "nonpositive version offer" to (handshake.replace("[1]", "[-1]") to requestId),
            "blank user identity" to (handshake.replace("\"Alex\"", "\" \"") to requestId),
            "invalid selected version" to (frame("server_handshake", """{"selectedVersion":0}""") to requestId),
            "unknown participant state" to (sessionResponse.replace("\"connected\"", "\"future\"") to requestId),
            "host missing from session" to
                (sessionResponse.replace("\"hostId\":\"${host.id.value}\"", "\"hostId\":\"${uuid(99)}\"") to requestId),
            "duplicate session participant" to
                (sessionResponse.replace(guest.id.value.toString(), host.id.value.toString()) to requestId),
            "self missing from session" to (sessionResponse.replace(
                "\"selfId\":\"${guest.id.value}\"", "\"selfId\":\"${uuid(99)}\"",
            ) to requestId),
            "invalid error code" to (frame("protocol_error", """{"code":"invented","message":"hi"}""") to requestId),
            "versions on unrelated error" to (frame(
                "protocol_error", """{"code":"invalid_request","message":"hi","supportedVersions":[1]}""",
            ) to requestId),
            "invalid base64 characters" to (frame("sync_payload", """{$docFields,"payload":"***"}""") to requestId),
            "missing base64 padding" to (frame("sync_payload", """{$docFields,"payload":"YQ"}""") to requestId),
            "noncanonical base64" to (frame("sync_payload", """{$docFields,"payload":"YR=="}""") to requestId),
            "base64 array" to (frame("sync_payload", """{$docFields,"payload":[97]}""") to requestId),
        )

        return cases.map { (name, case) ->
            dynamicTest(name) { assertDecodeError(case.first, ProtocolErrorCode.MALFORMED_MESSAGE, case.second) }
        }
    }

    @Test
    fun revisionedSnapshotsUpdatesAndAcknowledgementsPreserveOrderAndCorrelation() {
        val tail = listOf(BinaryPayload.fromBytes(byteArrayOf(1)), BinaryPayload.fromBytes(byteArrayOf(2)))
        val messages = listOf(
            DocumentSnapshot(session.id, documentId, binaryPayload, 17, tail),
            PublishDocumentSnapshot(session.id, documentId, binaryPayload, expectedRevision = 19),
            SyncPayload(session.id, documentId, tail.first(), revision = 20),
            SyncAcknowledgement(session.id, documentId, revision = 20),
            ProtocolError(ProtocolErrorCode.REVISION_CONFLICT, "Checkpoint superseded"),
        )
        for (message in messages) {
            val envelope = ProtocolEnvelope(message, requestId, 3)
            assertEquals(envelope, roundTrip(envelope))
            assertFailsWith<IllegalArgumentException> { envelope.copy(version = 2) }
        }
    }

    @Test
    fun legacyWireShapeSurvivesAndRejectsEvenEmptyV3Fields() {
        val scope = """"sessionId":"${session.id.value}","documentId":"${documentId.value}""""
        val withBytes = """$scope,"payload":"AAH/gA==""""
        for ((type, members, extra) in listOf(
            Triple("document_snapshot", withBytes, """"updates":[]"""),
            Triple("document_snapshot", withBytes, """"baseRevision":null"""),
            Triple("publish_document_snapshot", withBytes, """"expectedRevision":null"""),
            Triple("sync_payload", withBytes, """"revision":null"""),
            Triple("sync_acknowledgement", scope, """"revision":null"""),
        )) {
            val wire = frame(type, "{$members}", version = "2")
            val decoded = ProtocolCodec.decode(wire)
            assertEquals(Json.parseToJsonElement(wire), Json.parseToJsonElement(ProtocolCodec.encode(decoded)))
            assertDecodeError(frame(type, "{$members,$extra}", version = "2"), ProtocolErrorCode.MALFORMED_MESSAGE)
        }
    }

    @Test
    fun invalidRevisionsAndIncompleteV3ResponsesAreRejected() {
        val scope = """"sessionId":"${session.id.value}","documentId":"${documentId.value}""""
        val bytes = """$scope,"payload":"AAH/gA==""""
        for ((type, members) in listOf(
            "document_snapshot" to bytes,
            "sync_acknowledgement" to scope,
            "sync_payload" to """$bytes,"revision":0""",
            "sync_payload" to """$bytes,"revision":"1"""",
            "sync_payload" to """$bytes,"revision":1.0""",
            "publish_document_snapshot" to """$bytes,"expectedRevision":-1""",
            "document_snapshot" to """$bytes,"baseRevision":2147483647,"updates":["AA=="]""",
        )) assertDecodeError(frame(type, "{$members}"), ProtocolErrorCode.MALFORMED_MESSAGE)
    }

    private fun correlated(message: CorrelatedMessage): ProtocolEnvelope = ProtocolEnvelope(message, requestId)

    private fun roundTrip(envelope: ProtocolEnvelope) = ProtocolCodec.decode(ProtocolCodec.encode(envelope))

    private fun frame(
        type: String,
        payload: String = "{}",
        version: String = if (type == "client_handshake" || type == "server_handshake") "1" else ProtocolVersion.CURRENT.toString(),
        request: String? = "\"${requestId.value}\"",
    ): String {
        val correlation = request?.let { ""","requestId":$it""" }.orEmpty()
        return """{"version":$version,"type":"$type","payload":$payload$correlation}"""
    }

    private fun assertDecodeError(
        wire: String,
        code: ProtocolErrorCode,
        expectedRequestId: RequestId? = requestId,
    ) {
        val error = assertFailsWith<ProtocolDecodeException> { ProtocolCodec.decode(wire) }
        assertEquals(code, error.code)
        assertEquals(expectedRequestId, error.requestId)
    }

    private fun uuid(index: Int): UUID = UUID(0, index.toLong())
}
