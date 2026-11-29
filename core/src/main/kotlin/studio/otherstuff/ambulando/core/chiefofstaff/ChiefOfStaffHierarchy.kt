package studio.otherstuff.ambulando.core.chiefofstaff

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.string
import java.time.OffsetDateTime

/** Browsing is a projection of saved identities. It never repairs or writes inferred classifications. */
class ChiefOfStaffHierarchy(val topics: List<ChiefOfStaffTopic>) {
    val byId = topics.associateBy { it.id }
    private val placements = topics.associate { it.id to placementProblem(it) }

    private fun placementProblem(topic: ChiefOfStaffTopic): String? {
        if (topic.role !in ROLES || topic.role == "review") return "Classification needs review"
        if (topic.role == "lasting_aim" && topic.broaderTopicId != null) return "Aim placement needs review"
        val visited = hashSetOf(topic.id)
        var current = topic
        while (true) {
            val parentId = current.broaderTopicId ?: break
            if (!visited.add(parentId)) return "Parent cycle needs review"
            val parent = byId[parentId] ?: return "Parent unavailable"
            if (parent.role == "lasting_aim") return "Product home needs review"
            if (parent.role !in ROLES || parent.role == "review") return "Parent classification needs review"
            current = parent
        }
        if (topic.role != "product" && topic.role != "lasting_aim" && topic.broaderTopicId == null) return "Subject home not yet placed"
        return null
    }

    fun problem(topic: ChiefOfStaffTopic): String? = placements[topic.id]

    fun path(topic: ChiefOfStaffTopic): String {
        val names = mutableListOf(topic.name)
        val seen = hashSetOf(topic.id)
        var id = topic.broaderTopicId
        while (id != null && seen.add(id)) {
            val parent = byId[id] ?: break
            names.add(parent.name)
            id = parent.broaderTopicId
        }
        return names.asReversed().joinToString(" → ")
    }

    fun matches(evidence: List<ChiefOfStaffEvidence>, query: String, kind: String?, platform: String?, archived: Boolean): List<ChiefOfStaffTopic> {
        val found = ChiefOfStaffOntologyLogic.searchTopics(topics, evidence, query, archived).map { it.id }.toSet()
        val q = query.trim()
        return topics.filter { t ->
            (archived || !t.archived) && (t.id in found || (q.isNotEmpty() && path(t).contains(q, ignoreCase = true))) &&
                (kind == null || normalizedRole(t) == kind) && (platform == null || if (platform == "") platforms(t).isEmpty() else platform in platforms(t))
        }
    }

    data class Row(val topic: ChiefOfStaffTopic?, val key: String, val depth: Int, val label: String, val expandable: Boolean = false)

    /** Iterative traversal is safe for very deep snapshots. Broken branches remain available in Review/search. */
    fun rows(matches: List<ChiefOfStaffTopic>, view: String, expanded: Set<String>, flat: Boolean, recent: Boolean): List<Row> {
        val ordered = if (recent) matches.sortedWith(compareByDescending<ChiefOfStaffTopic> { activityMillis(it) }.thenBy { it.name.lowercase() })
            else matches.sortedBy { it.name.lowercase() }
        if (flat) return ordered.map { Row(it, it.id, 0, it.name) }
        if (view == "review") return ordered.filter { problem(it) != null }.map { Row(it, it.id, 0, it.name) }
        if (view == "aims") return ordered.filter { it.role == "lasting_aim" }.map { Row(it, it.id, 0, it.name) }
        val valid = ordered.filter { problem(it) == null && it.role != "lasting_aim" }
        val children = valid.groupBy { it.broaderTopicId }
        val result = mutableListOf<Row>()
        val stack = ArrayDeque<Row>()
        children[null].orEmpty().asReversed().forEach { stack.addLast(Row(it, it.id, 0, it.name)) }
        val seen = hashSetOf<String>()
        while (stack.isNotEmpty()) {
            val row = stack.removeLast()
            val t = row.topic
            if (t == null) {
                result.add(row)
                if (row.key in expanded) children[row.key.removePrefix("activities:")].orEmpty().filter { it.role == "activity" }.asReversed().forEach {
                    stack.addLast(Row(it, it.id, row.depth + 1, it.name))
                }
                continue
            }
            if (!seen.add(t.id)) continue
            val next = children[t.id].orEmpty()
            result.add(row.copy(expandable = next.isNotEmpty()))
            if (t.id !in expanded) continue
            if (next.any { it.role == "activity" }) stack.addLast(Row(null, "activities:${t.id}", row.depth + 1, "Activities", true))
            next.filter { it.role != "activity" }.asReversed().forEach { stack.addLast(Row(it, it.id, row.depth + 1, it.name)) }
        }
        return result
    }

    companion object {
        val ROLES = setOf("lasting_aim", "product", "capability", "initiative", "activity", "reference", "review")
        fun roleForKind(kind: String): String {
            val normalized = kind.lowercase().replace(' ', '_')
            return if (normalized == "goal") "lasting_aim" else normalized.takeIf { it in ROLES } ?: "review"
        }
        fun normalizedRole(t: ChiefOfStaffTopic): String = t.role.takeIf { it in ROLES } ?: "review"
        fun roleLabel(t: ChiefOfStaffTopic): String = roleLabel(normalizedRole(t))
        fun roleLabel(role: String): String = when (role) {
            "lasting_aim" -> "Lasting aim"
            "product" -> "Product"
            "capability" -> "Capability"
            "initiative" -> "Initiative"
            "activity" -> "Activity"
            "reference" -> "Reference"
            else -> "Review"
        }
        fun strings(o: JsonObject, key: String): List<String> = (o[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        fun platforms(t: ChiefOfStaffTopic): List<String> = strings(t.facets, "platforms")
        fun authority(o: JsonObject): String = when (o.string("authority")) {
            "human_stated" -> "Human-stated"
            "human_confirmed" -> "Human-confirmed"
            "agent_proposed" -> "Proposed"
            else -> "Authority unknown"
        }
        fun activityMillis(t: ChiefOfStaffTopic): Long = t.meaningfulActivityAt?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() } ?: Long.MIN_VALUE
    }
}

/** Mirror the engine's evidence-bound projection without modifying the saved source or correction document. */
internal fun pruneChiefOfStaffOrganisation(
    topics: List<ChiefOfStaffTopic>,
    evidence: List<ChiefOfStaffEvidence>,
    confirmedRoleCorrections: Set<String>,
): List<ChiefOfStaffTopic> {
    val ids = topics.map { it.id }.toSet()
    val evidenceByTopic = evidence.groupBy { it.topicId }
    return topics.map { topic ->
        val support = evidenceByTopic[topic.id].orEmpty().map { "${it.sourceType}:${it.recordId}" }.toSet()
        fun supported(provenance: JsonObject?): Boolean {
            val refs = provenance?.get("source_refs") as? JsonArray ?: return false
            return refs.isNotEmpty() && refs.all { element ->
                val ref = element as? JsonObject
                val type = ref?.string("source_type")
                val recordId = studio.otherstuff.ambulando.core.transport.lowerUUID(ref?.string("record_id"))
                type != null && recordId != null && "$type:$recordId" in support
            }
        }
        val correctionId = topic.classification.string("correction_id")
        val explicitRole = topic.classification.string("authority") == "human_confirmed" &&
            "${topic.id}::$correctionId::${topic.role}" in confirmedRoleCorrections
        val survivingRefs = (topic.classification["source_refs"] as? JsonArray).orEmpty().filter { element ->
            val ref = element as? JsonObject
            val type = ref?.string("source_type")
            val id = studio.otherstuff.ambulando.core.transport.lowerUUID(ref?.string("record_id"))
            type != null && id != null && "$type:$id" in support
        }
        val roleUnsupported = topic.organisationRulesVersion != null && !explicitRole && !supported(topic.classification)
        var classification = topic.classification
        if (classification.string("authority") == "human_confirmed" && !explicitRole) {
            classification = JsonObject((classification + ("authority" to JsonPrimitive("agent_proposed"))) - "correction_id")
        }
        if (explicitRole) {
            classification = JsonObject(classification + ("source_refs" to JsonArray(survivingRefs)))
        } else if (roleUnsupported) {
            classification = kotlinx.serialization.json.buildJsonObject {
                put("authority", JsonPrimitive("agent_proposed"))
                put("source_refs", JsonArray(survivingRefs))
                put("rationale", JsonPrimitive("Classification support changed; awaiting evidence review."))
            }
        }
        val facets = topic.facets.toMutableMap()
        val provenance = topic.raw.obj("facet_provenance")
        val remainingFacetProvenance = provenance?.toMutableMap()
        for (facet in listOf("platforms", "lifecycle", "priority")) {
            val proof = provenance?.obj(facet)
            if (proof != null && !supported(proof)) {
                facets[facet] = if (facet == "platforms") JsonArray(emptyList()) else JsonPrimitive("unknown")
                remainingFacetProvenance?.remove(facet)
            }
        }
        val event = topic.raw.obj("meaningful_event")
        val eventUnsupported = event != null && !supported(event)
        val parent = topic.broaderTopicId?.takeIf { it in ids && supported(topic.raw.obj("broader_provenance")) }
        val relationships = topic.relationships.filter { it.string("target_topic_id") in ids && supported(it) }
        val projectedRaw = topic.raw.toMutableMap()
        if (roleUnsupported) {
            projectedRaw["role"] = JsonPrimitive("review")
            projectedRaw.remove("organisation_rules_version")
            for (field in listOf("purpose", "outcome", "boundaries")) {
                if (projectedRaw.containsKey(field)) projectedRaw[field] = JsonPrimitive("")
            }
        }
        if (classification != topic.classification) projectedRaw["classification"] = classification
        if (projectedRaw.containsKey("broader_topic_id")) projectedRaw["broader_topic_id"] = parent?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull
        if (topic.broaderTopicId != null && parent == null) projectedRaw["broader_provenance"] = kotlinx.serialization.json.JsonNull
        if (projectedRaw.containsKey("relationships") || relationships != topic.relationships) projectedRaw["relationships"] = JsonArray(relationships)
        if (facets != topic.facets) projectedRaw["facets"] = JsonObject(facets)
        if (remainingFacetProvenance != null && remainingFacetProvenance != provenance) projectedRaw["facet_provenance"] = JsonObject(remainingFacetProvenance)
        if (eventUnsupported) {
            projectedRaw["meaningful_event"] = kotlinx.serialization.json.JsonNull
            projectedRaw["meaningful_activity_at"] = kotlinx.serialization.json.JsonNull
        }
        topic.copy(
            role = if (roleUnsupported) "review" else topic.role,
            classification = classification,
            purpose = if (roleUnsupported) "" else topic.purpose,
            outcome = if (roleUnsupported) "" else topic.outcome,
            boundaries = if (roleUnsupported) "" else topic.boundaries,
            organisationRulesVersion = if (roleUnsupported) null else topic.organisationRulesVersion,
            raw = JsonObject(projectedRaw),
            broaderTopicId = parent,
            relationships = relationships,
            facets = JsonObject(facets),
            meaningfulActivityAt = if (eventUnsupported) null else topic.meaningfulActivityAt,
        )
    }
}
