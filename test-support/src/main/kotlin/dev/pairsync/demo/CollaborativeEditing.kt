package dev.pairsync.demo

import dev.pairsync.core.model.DocumentId
import dev.pairsync.sync.session.DocumentPhase
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

fun main() = runBlocking {
    withTimeout(30.seconds) {
        withLocalRelay {
            val host = connect("Alex")
            val guest = connect("Sam")
            val room = create(host)
            join(guest, room)
            val id = DocumentId.generate()
            val source = "fn main() {\n    let value = 1;\n}\n"
            val a = documents(host, room).initialize(id, source)
            val b = documents(guest, room).subscribe(id)

            // Stage both edits against the same history before either client can observe the other's change.
            coroutineScope {
                launch(Dispatchers.Default) { a.replace(source.indexOf('1'), source.indexOf('1') + 1, "42") }
                launch(Dispatchers.Default) { b.insert(source.indexOf('}'), "    println!(\"{value}\");\n") }
            }
            coroutineScope {
                launch { a.flush() }
                launch { b.flush() }
            }
            for (doc in listOf(a, b)) doc.state.first { it.relayRevision == 2 && it.phase == DocumentPhase.READY }
            val expected = "fn main() {\n    let value = 42;\n    println!(\"{value}\");\n}\n"
            check(a.text == expected && b.text == expected)
            println("Host document\n${a.text}")
            println("Guest document\n${b.text}")
            println("Converged at relay revision 2 with both independent edits.")
        }
    }
}
