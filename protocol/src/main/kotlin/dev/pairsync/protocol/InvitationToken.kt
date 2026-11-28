package dev.pairsync.protocol

/** A bearer invitation. Keep the wire value out of logs and diagnostics. */
@JvmInline
value class InvitationToken(val value: String) {
    init {
        require(format.matches(value)) { "Invalid invitation token format" }
    }

    override fun toString(): String = "InvitationToken(redacted)"

    private companion object {
        val format = Regex("[A-Za-z0-9_-]{43}")
    }
}
