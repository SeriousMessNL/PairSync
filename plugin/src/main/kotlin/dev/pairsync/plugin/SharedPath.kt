package dev.pairsync.plugin

import dev.pairsync.core.model.DocumentId
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

internal fun sharedPath(root: Path, file: Path): String {
    val base = root.toRealPath()
    val real = file.toRealPath()
    require(real.startsWith(base) && Files.isRegularFile(real)) { "Choose an existing file inside the project root" }
    return base.relativize(real).joinToString("/")
}

internal fun documentId(path: String) = DocumentId(UUID.nameUUIDFromBytes(path.encodeToByteArray()))

