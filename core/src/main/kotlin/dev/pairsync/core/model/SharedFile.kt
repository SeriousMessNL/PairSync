package dev.pairsync.core.model

/** [relativePath] is a slash-separated path from the shared project's root. */
data class SharedFile(val id: FileId, val projectId: ProjectId, val relativePath: String) {
    init {
        require(relativePath.isNotBlank()) { "relativePath cannot be blank" }
        require('\\' !in relativePath && '\u0000' !in relativePath && !drivePrefix.containsMatchIn(relativePath)) {
            "relativePath must use forward slashes and be relative to the project"
        }
        require(relativePath.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
            "relativePath cannot contain empty, '.' or '..' segments"
        }
    }

    private companion object {
        val drivePrefix = Regex("^[A-Za-z]:")
    }
}
