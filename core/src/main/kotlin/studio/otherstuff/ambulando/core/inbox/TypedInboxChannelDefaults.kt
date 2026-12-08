package studio.otherstuff.ambulando.core.inbox

/**
 * The Inbox channel's default instructions, saved as `metadata.agent_chat.context_prompt` so ordinary agent dispatch carries the
 * app contract. The text is the Autopilot document `docs/ambulando-inbox-channel-defaults.md` verbatim; Tower accepts at most
 * [MAX_CHARACTERS] characters.
 */
object TypedInboxChannelDefaults {
    const val MAX_CHARACTERS = 8_000
    private const val RESOURCE = "inbox/inbox-channel-defaults.md"

    fun bundled(): String {
        val stream = TypedInboxChannelDefaults::class.java.classLoader!!.getResourceAsStream(RESOURCE) ?: error("Missing bundled $RESOURCE")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }.trim().also { check(it.length <= MAX_CHARACTERS) { "Inbox channel defaults exceed Tower's limit" } }
    }
}
