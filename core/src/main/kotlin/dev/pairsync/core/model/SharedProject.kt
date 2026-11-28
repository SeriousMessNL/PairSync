package dev.pairsync.core.model

data class SharedProject(val id: ProjectId, val name: String) {
    init {
        require(name.isNotBlank()) { "name cannot be blank" }
    }
}
