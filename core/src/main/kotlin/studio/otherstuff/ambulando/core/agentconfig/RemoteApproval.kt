package studio.otherstuff.ambulando.core.agentconfig

import kotlinx.serialization.json.*
import studio.otherstuff.ambulando.core.appdata.TypedRowOp

internal const val EVENTS = "agent_remote_events"

internal val approvalProfile: AgentConfigProfile? by lazy {
    studio.otherstuff.ambulando.core.appdata.RoutinesSchema.approvals?.review?.let {
        AgentConfigProfile(it.version, it.sha256)
    }
}

data class ProposalReview(
    val agent: String, val head: String, val revision: Int, val action: String,
    val reason: String, val spec: JsonObject, val proposer: String,
) {
    val actions get() = when (action) {
        "propose" -> listOf("approve", "reject", "request_changes")
        "approve" -> listOf("revoke")
        else -> emptyList()
    }
}

private fun JsonObject.required(key: String) = requireNotNull(text(key))
private fun JsonObject.validateSpec() {
    require(toString().toByteArray().size <= 32768)
    require(keys == setOf("machine_binding_id", "name", "harness", "model_id", "instructions",
        "working_folder", "folders", "internet", "instructors"))
    uuid("machine_binding_id")
    val working = required("working_folder")
    val folders = getValue("folders").jsonArray.map {
        val f = it.jsonObject
        require(f.keys == setOf("path", "mode"))
        AgentFolder.of(f.required("path"), requireNotNull(AgentFolderMode.from(f.text("mode")))).also {
            require(it.path != "/" && it.path == f.required("path"))
        }
    }
    require(folders.any { it.path == working } && working.startsWith("/"))
    require(required("instructions").let { it.isNotBlank() && it.length <= 8192 })
    require(required("model_id").let { it.isNotBlank() && it.length <= 128 })
    AgentSettings(required("name"), requireNotNull(AgentHarness.from(text("harness"))), required("model_id"),
        getValue("instructors").jsonArray.map { require(it.jsonPrimitive.isString); it.jsonPrimitive.content },
        requireNotNull(AgentInternet.from(text("internet"))), folders, AgentEdition.TEMPLATE_VERSION).validate()
}

// A missing link, fork or extra row invalidates the whole agent, never exposing an older actionable head.
internal fun reconstruct(rows: List<JsonObject>, owner: String): ProposalReview {
    val agent = rows.first().uuid("agent_id")
    val children = rows.groupBy { it.required("previous_id") }
    val seen = mutableSetOf<String>()
    var review: ProposalReview? = null
    repeat(rows.size) {
        val prior = review
        val row = children.getValue(prior?.head.orEmpty()).single()
        val id = row.uuid("id")
        require(seen.add(id) && row.uuid("owner_id") == owner && row.uuid("agent_id") == agent)
        val author = row.uuid("created_by_actor_id")
        val action = row.required("action")
        val reason = row.required("reason")
        require(reason.length <= 500 && (action !in setOf("request_changes", "failed", "provisioned") || reason.isNotBlank()))
        val allowed = when (prior?.action) {
            null, "request_changes" -> listOf("propose")
            "approve" -> listOf("claim", "revoke")
            "claim" -> listOf("provisioned", "failed")
            else -> prior.actions
        }
        require(action in allowed)
        val revision = (prior?.revision ?: 0) + if (action == "propose") 1 else 0
        require(row["revision_no"] == JsonPrimitive(revision))
        review = if (action == "propose") {
            require(author != owner)
            val spec = row.getValue("spec").jsonObject
            spec.validateSpec()
            ProposalReview(agent, id, revision, action, reason, spec, author)
        } else {
            require(author == owner && row["spec"] == JsonNull)
            requireNotNull(prior).copy(head = id, action = action, reason = reason)
        }
    }
    return requireNotNull(review)
}

fun AgentConfigSnapshot.reviews(): List<ProposalReview> {
    val owner = ownerActorId ?: return emptyList()
    if (!isOwner || availability != "ready") return emptyList()
    return events.groupBy { it.text("agent_id") }.values.mapNotNull { runCatching { reconstruct(it, owner) }.getOrNull() }
}

internal fun AgentConfigSnapshot.decision(review: ProposalReview, action: String, reason: String): JsonObject {
    require(review in reviews() && action in review.actions && reason.length <= 500)
    require(action != "request_changes" || reason.isNotBlank())
    require(action != "approve" || (review.proposer == chiefActorId &&
        machines.singleOrNull { it.bindingId == review.spec.text("machine_binding_id") }?.revoked == false &&
        offers.mapNotNull { runCatching { AgentMachineOffer.parse(it) }.getOrNull() }
            .singleOrNull { it.bindingId == review.spec.text("machine_binding_id") && it.ownerId == ownerActorId &&
                it.createdByActorId == ownerActorId }?.offered == true))
    return buildJsonObject {
        put("owner_id", ownerActorId!!)
        put("agent_id", review.agent)
        put("previous_id", review.head)
        put("revision_no", review.revision)
        put("action", action)
        put("reason", reason)
        put("spec", JsonNull)
    }
}

internal fun JsonObject.operation() = TypedRowOp(EVENTS, uuid("id"), "insert", "0", getValue("data").jsonObject, null)
