package dev.pairsync.core.model

data class UserIdentity(val id: UserId, val displayName: String) {
    init {
        require(displayName.isNotBlank()) { "displayName cannot be blank" }
    }
}
