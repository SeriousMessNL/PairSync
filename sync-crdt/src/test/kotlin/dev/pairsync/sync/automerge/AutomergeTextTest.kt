package dev.pairsync.sync.automerge

import dev.pairsync.core.model.DocumentId
import dev.pairsync.sync.*
import java.net.URLClassLoader
import java.util.UUID
import kotlin.random.Random
import kotlin.test.*
import org.automerge.Document
import org.automerge.ObjectId
import org.automerge.ObjectType
import org.junit.jupiter.api.Test

class AutomergeTextTest {
    private val id = DocumentId.generate()
    private val factory = AutomergeTextDocuments()

    @Test
    fun relativeCursorsUseUtf16AndSurviveConcurrentEditsAndDeletion() {
        pair("a\uD83D\uDE00bc\n") { a, b ->
            val sender = a as RelativeTextPositions
            val receiver = b as RelativeTextPositions
            assertNull(sender.anchorAt(2))
            val start = sender.anchorAt(3)!!
            val end = sender.anchorAt(5)!!
            assertEquals(3, receiver.resolveAnchor(start))
            assertEquals(a.text.length, receiver.resolveAnchor(sender.anchorAt(a.text.length)!!))
            val prefix = a.insert(0, "\uD83C\uDF0D")!!
            val inside = b.insert(4, "xx")!!
            a.apply(inside)
            b.apply(prefix)
            assertEquals(a.text, b.text)
            for (positions in listOf(sender, receiver)) {
                assertEquals(5, positions.resolveAnchor(start))
                assertEquals(9, positions.resolveAnchor(end))
            }
            b.delete(2, 6)
            assertEquals("\uD83C\uDF0Dxxc\n", b.text)
            assertEquals(2, receiver.resolveAnchor(start))
            assertEquals(5, receiver.resolveAnchor(end))
            assertNull(receiver.resolveAnchor("invalid"))
        }
    }

    @Test
    fun cursorBasisBecomesAvailableAfterItsChangesAndSurvivesRestore() {
        pair("") { a, b ->
            val from = a as RelativeTextPositions
            val to = b as RelativeTextPositions
            val end = from.anchorAt(0)!!
            assertEquals(0, to.resolveAnchor(end))
            val insert = a.insert(0, "new")!!
            val heads = from.positionHeads()
            val anchor = from.anchorAt(1)!!
            assertFalse(to.containsPositionHeads(heads))
            assertNull(to.resolveAnchor(anchor))
            b.apply(insert)
            assertTrue(to.containsPositionHeads(heads))
            assertEquals(1, to.resolveAnchor(anchor))
            factory.restore(id, b.snapshot()).use {
                assertEquals(1, (it as RelativeTextPositions).resolveAnchor(anchor))
                assertTrue(it.containsPositionHeads(heads))
            }
        }
    }

    @Test
    fun utf16EditsPreserveEmojiEmptyTextAndMultilineSource() {
        factory.create(id, "").use { doc ->
            doc.insert(0, "A😀BC\nfn main() {}\n")
            doc.replace(3, 4, "β")
            assertEquals("A😀βC\nfn main() {}\n", doc.text)
            assertFailsWith<IllegalArgumentException> { doc.insert(2, "split") }
            assertFailsWith<IllegalArgumentException> { doc.delete(1, 2) }
            assertFailsWith<IllegalArgumentException> { doc.insert(0, "\uD800") }
            assertFailsWith<IllegalArgumentException> { doc.replace(-1, 2, "") }
            doc.delete(1, 3)
            assertEquals("AβC\nfn main() {}\n", doc.text)
            assertNull(doc.replace(1, 2, "β"))
            doc.delete(0, doc.text.length)
            assertEquals("", doc.text)
        }
    }

    @Test
    fun concurrentSamePositionInsertsPreserveBothIndependentChanges() {
        pair("ab") { a, b ->
            val left = a.insert(1, "LEFT")!!
            val right = b.insert(1, "RIGHT")!!
            a.apply(right)
            b.apply(left)
            assertEquals(a.text, b.text)
            assertTrue(a.text in setOf("aLEFTRIGHTb", "aRIGHTLEFTb"))
        }
    }

    @Test
    fun concurrentInsertionAndDeletionKeepTheIndependentInsertion() {
        pair("abcdef") { a, b ->
            val delete = a.delete(1, 5)!!
            val insert = b.insert(3, "X")!!
            a.apply(insert)
            b.apply(delete)
            assertEquals("aXf", a.text)
            assertEquals(a.text, b.text)
        }
    }

    @Test
    fun overlappingDeletionsAndReplacementsConverge() {
        pair("abcdef") { a, b ->
            val left = a.delete(1, 4)!!
            val right = b.delete(2, 5)!!
            a.apply(right)
            b.apply(left)
            assertEquals("af", a.text)
            assertEquals(a.text, b.text)
        }
        pair("abc") { a, b ->
            val left = a.replace(1, 2, "L")!!
            val right = b.replace(1, 2, "R")!!
            a.apply(right)
            b.apply(left)
            assertTrue(a.text in setOf("aLRc", "aRLc"))
            assertEquals(a.text, b.text)
        }
    }

    @Test
    fun missingPredecessorsAreBoundedAndResolvedWithoutFeedback() {
        pair("") { a, b ->
            val first = a.insert(0, "a")!!
            val second = a.insert(1, "b")!!
            val third = a.insert(2, "😀")!!
            assertEquals(ChangeOrigin.LOCAL, a.view.value.origin)
            assertEquals(ApplyResult.WAITING_FOR_DEPENDENCIES, b.apply(third))
            assertEquals(ApplyResult.WAITING_FOR_DEPENDENCIES, b.apply(second))
            assertEquals(ReplicaState.WAITING_FOR_DEPENDENCIES, b.view.value.state)
            assertFailsWith<IllegalStateException> { b.snapshot() }
            assertEquals(ApplyResult.APPLIED, b.apply(first))
            val accepted = b.view.value
            assertEquals("ab😀", accepted.text)
            assertEquals(ChangeOrigin.REMOTE, accepted.origin)
            assertEquals(ReplicaState.READY, accepted.state)
            assertEquals(ApplyResult.DUPLICATE, b.apply(second))
            assertEquals(accepted, b.view.value)
            factory.restore(id, b.snapshot()).use { restored ->
                assertEquals(ApplyResult.DUPLICATE, restored.apply(third))
                assertEquals(a.text, restored.text)
            }
        }
    }

    @Test
    fun randomizedReplicasConvergeAfterShuffledDeliveryAndDuplicates() {
        for (seed in listOf(17, 139, 20261128)) {
            val random = Random(seed)
            val actorIds = Random(seed)
            val seededFactory = AutomergeTextDocuments(ReplicaLimits()) { actorIds.nextBytes(16) }
            val seededId = DocumentId(UUID(0, seed.toLong()))
            seededFactory.create(seededId, "fn main() {}\n").use { original ->
                val initial = original.snapshot()
                val replicas = List(4) { seededFactory.restore(seededId, initial) }
                try {
                    val changes = mutableListOf<SyncBytes>()
                    repeat(48) { index ->
                        val doc = replicas[random.nextInt(replicas.size)]
                        val start = random.nextInt(doc.text.length + 1)
                        val end = random.nextInt(start, doc.text.length + 1)
                        val addition = if (random.nextBoolean()) "x$index\n" else ""
                        doc.replace(start, end, addition)?.let(changes::add)
                        if (changes.isNotEmpty() && index % 3 == 0) {
                            // Deliver causal changes in order here so these replicas can continue editing.
                            changes.forEach(replicas.random(random)::apply)
                        }
                    }
                    val markers = replicas.mapIndexed { i, doc ->
                        val marker = "<replica-$i>"
                        changes.add(doc.insert(doc.text.length, marker)!!)
                        marker
                    }
                    for (doc in replicas) {
                        (changes + changes.shuffled(random).take(6)).shuffled(random).forEach(doc::apply)
                        assertEquals(ReplicaState.READY, doc.view.value.state, "seed $seed")
                    }
                    assertEquals(1, replicas.map { it.text }.distinct().size, "seed $seed")
                    markers.forEach { assertContains(replicas.first().text, it, message = "seed $seed") }
                } finally {
                    replicas.forEach(TextDocument::close)
                }
            }
        }
    }

    @Test
    fun invalidAndTruncatedPayloadsLeaveTheLastAcceptedTextIntact() {
        pair("base") { a, b ->
            val update = a.insert(4, " ok")!!
            val corrupted = update.toByteArray().also { it[it.lastIndex] = (it.last() + 1).toByte() }
            for (bytes in listOf(byteArrayOf(), byteArrayOf(1, 2), corrupted, update.toByteArray().copyOf(10))) {
                assertFailsWith<InvalidSyncData> { b.apply(SyncBytes.from(bytes)) }
                assertEquals("base", b.text)
            }
            assertFailsWith<InvalidSyncData> { factory.restore(DocumentId.generate(), a.snapshot()) }
            assertFailsWith<InvalidSyncData> { factory.restore(id, update) }
            factory.create(id, "other genesis").use { other ->
                assertFailsWith<InvalidSyncData> { b.apply(other.snapshot()) }
            }
            assertEquals(ApplyResult.APPLIED, b.apply(update))
            assertEquals(a.text, b.text)
        }
    }

    @Test
    fun snapshotAndLiveApplicationEnforceTheSameTextObjectIdentity() {
        factory.create(id, "keep").use { target ->
            val baseline = target.snapshot()
            val editor = Document()
            try {
                editor.applyEncodedChanges(baseline.toByteArray())
                val heads = editor.heads
                editor.startTransaction().use { tx ->
                    val replacement = tx.set(ObjectId.ROOT, "text", ObjectType.TEXT)
                    tx.spliceText(replacement, 0, 0, "new object")
                    tx.commit()
                }
                val change = editor.encodeChangesSince(heads)
                assertFailsWith<InvalidSyncData> { target.apply(SyncBytes.from(change)) }
                val checkpoint = SyncBytes.from(baseline.toByteArray() + change)
                assertFailsWith<InvalidSyncData> { factory.restore(id, checkpoint) }
                assertEquals(baseline, target.snapshot())
                target.insert(4, " editing")
                factory.restore(id, target.snapshot()).use { assertEquals("keep editing", it.text) }
            } finally {
                editor.free()
            }
        }
    }

    @Test
    fun limitsRejectOversizedHistoryTextAndPendingDataWithoutPartialEdits() {
        val small = AutomergeTextDocuments(ReplicaLimits(maxTextUnits = 5, maxChanges = 2, maxPendingChanges = 1))
        small.create(id, "abc").use { doc ->
            val initial = doc.snapshot()
            assertFailsWith<SyncLimitExceeded> { doc.insert(0, "too long") }
            doc.insert(3, "d")
            assertFailsWith<SyncLimitExceeded> { doc.insert(4, "e") }
            assertEquals("abcd", doc.text)
            factory.restore(id, initial).use { source ->
                val update = source.insert(0, "long")!!
                small.restore(id, initial).use { target ->
                    assertFailsWith<SyncLimitExceeded> { target.apply(update) }
                    assertEquals("abc", target.text)
                    assertEquals(initial, target.snapshot())
                }
                val second = source.insert(0, "1")!!
                val third = source.insert(0, "2")!!
                small.restore(id, initial).use { target ->
                    target.apply(third)
                    assertFailsWith<SyncLimitExceeded> { target.apply(second) }
                }
            }
        }
    }

    @Test
    fun largeSourceHasIncrementalChangesAndRestorableHistory() {
        val source = "fn calculate() -> i32 { 42 }\n".repeat(4000)
        factory.create(id, source).use { doc ->
            val initial = doc.snapshot()
            val update = doc.insert(source.indexOf("42"), "1 + ")!!
            assertTrue(update.size < 512)
            factory.restore(id, initial).use { replica ->
                replica.apply(update)
                assertEquals(doc.text, replica.text)
                assertEquals(source.length + 4, replica.text.length)
            }
        }
    }

    @Test
    fun closingIsIdempotentAndReleasesContent() {
        val doc = factory.create(id, "text")
        doc.close()
        doc.close()
        assertEquals(ReplicaState.CLOSED, doc.view.value.state)
        assertEquals("", doc.text)
        assertFailsWith<IllegalStateException> { doc.insert(0, "x") }
        assertFailsWith<IllegalStateException> { doc.snapshot() }
    }

    @Test
    fun packagedNativeLibraryLoadsInIndependentJvmClassloaders() {
        val urls = listOf(Document::class.java, Class.forName("org.slf4j.LoggerFactory"), Unit::class.java,
            TextDocument::class.java, DocumentId::class.java, kotlinx.coroutines.flow.StateFlow::class.java,
            AutomergeTextDocuments::class.java, IsolatedReplicaProbe::class.java)
            .map { it.protectionDomain.codeSource.location }.toTypedArray()
        val previous = Thread.currentThread().contextClassLoader
        repeat(2) {
            URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).use { loader ->
                val type = loader.loadClass(IsolatedReplicaProbe::class.java.name)
                assertSame(loader, type.classLoader)
                type.getMethod("run").invoke(null)
                assertSame(previous, Thread.currentThread().contextClassLoader)
            }
        }
    }

    private fun pair(text: String, block: (TextDocument, TextDocument) -> Unit) {
        factory.create(id, text).use { a -> factory.restore(id, a.snapshot()).use { b -> block(a, b) } }
    }
}

object IsolatedReplicaProbe {
    @JvmStatic
    fun run() {
        val id = DocumentId.generate()
        val factory = AutomergeTextDocuments()
        factory.create(id, "hello").use { a ->
            factory.restore(id, a.snapshot()).use { b ->
                b.apply(a.insert(5, "😀")!!)
                check(a.text == b.text)
            }
        }
    }
}
