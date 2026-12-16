package studio.otherstuff.ambulando.core.crypto

import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.UUID

/** A fixed term starts at approval, including time spent offline. */
enum class SpendingTerm(val seconds: Long) {
    DAY(86400), WEEK(604800), THREE_WEEKS(1814400), FOREVER(0);

    fun expiresAt(approvedAt: Instant): Instant? =
        if (this == FOREVER) null else approvedAt.plusSeconds(seconds)
}

enum class SpendingState { OFF, ACTIVE, EXPIRED, REVOKED, INSUFFICIENT_CREDIT }

@Serializable
data class AgentSpending internal constructor(
    val payer: String, val authority: String, val state: String, val duration: Long? = null,
    val expiresAt: Long? = null, val request: String? = null,
) {
    val term get() = SpendingTerm.entries.singleOrNull { it.seconds == duration }

    fun status(now: Instant): SpendingState = when (state) {
        "revoked" -> SpendingState.REVOKED
        "expired" -> SpendingState.EXPIRED
        "active", "insufficient_credit" -> when {
            expiresAt != null && now.epochSecond >= expiresAt -> SpendingState.EXPIRED
            state == "insufficient_credit" -> SpendingState.INSUFFICIENT_CREDIT
            else -> SpendingState.ACTIVE
        }
        else -> SpendingState.OFF
    }
}

private val digest = Regex("[0-9a-f]{64}")

internal fun AgentRecord.permission(): AgentSpending? = runCatching {
    require(key == AgentSlots.host(host, agent))
    Json.decodeFromJsonElement<AgentSpending>(requireNotNull(spending)).also {
        require(it.payer == owner && digest.matches(it.authority))
        require(it.state in setOf("off", "active", "expired", "revoked", "insufficient_credit"))
        require(it.duration == null || it.term != null)
        require(it.expiresAt == null || it.expiresAt in 1..253402300799L)
        if (it.state in setOf("active", "insufficient_credit") && it.term != null && it.term != SpendingTerm.FOREVER)
            require(it.expiresAt != null)
        it.request?.let { id -> require(UUID.fromString(id).toString().equals(id, true)) }
    }
}.getOrNull()

enum class SpendingAction { APPROVE, RENEW, REVOKE }

@Serializable
internal data class SpendingRequest(
    val v: Int, val owner: String, val host: String, val agent: String, val payer: String,
    val authority: String, val request: String, val revision: String,
    val action: String, val duration: Long, val createdAt: Long,
) {
    fun validFor(record: AgentRecord, snapshot: AgentRecord, now: Instant): Boolean {
        val current = snapshot.permission() ?: return false
        return v == 1 && owner == record.owner && payer == owner && owner == snapshot.owner &&
            agent == record.agent && host == record.host && agent == snapshot.agent && host == snapshot.host &&
            request == record.request && revision == record.revision && authority == current.authority &&
            record.base == snapshot.base && createdAt <= now.epochSecond && createdAt > now.epochSecond - 180 &&
            SpendingTerm.entries.any { it.seconds == duration } && when (action) {
                "approve" -> true
                "renew" -> current.duration == duration
                "revoke" -> duration == 0L
                else -> false
            }
    }
}

internal fun AgentRecord.command() = spendingRequest?.let {
    runCatching { Json.decodeFromJsonElement<SpendingRequest>(it) }.getOrNull()
}
