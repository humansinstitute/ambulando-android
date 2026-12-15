package studio.otherstuff.ambulando.core.management

/** Stable within a rank, including the caller's default order for an empty search. */
fun <T> Iterable<T>.rankedIdentities(query: String, fields: (T) -> List<String>): List<T> {
    val term = query.trim().lowercase()
    if (term.isEmpty()) return toList()
    val buckets = List(3) { mutableListOf<T>() }
    for (item in this) {
        val rank = fields(item).minOfOrNull {
            val value = it.lowercase()
            when {
                value == term -> 0
                value.startsWith(term) -> 1
                term in value -> 2
                else -> 3
            }
        } ?: continue
        if (rank < 3) buckets[rank].add(item)
    }
    return buckets.flatten()
}

val AdministrationRow.aliases get() = listOfNotNull(fields["handle"], fields["username"], fields["nip05"], fields["npub"])
val AdministrationRow.grantKey get() = fields["principal_type"] + ":" + fields["principal_id"]
val AdministrationRow.editableGrant get() =
    fields["access_level"] in setOf("view", "contribute") &&
        fields["principal_type"] in setOf("actor", "group") && !fields["principal_id"].isNullOrBlank() &&
        channelPermissions.none { it.endsWith(".manage") || "*" in it }

data class AccessSubject(val id: String, val group: Boolean, val npub: String? = null)
data class MembershipChange(val parent: String, val member: AccessSubject, val remove: Boolean)
data class GrantPath(val grant: AdministrationRow, val via: List<String>)

/** Only explicit edges are evidence. Keep one shortest witness per first edge and source,
 * including independent parents, without enumerating exponentially many paths in a DAG. */
fun visiblePaths(subject: AccessSubject, groups: List<AdministrationRow>, grants: List<AdministrationRow>,
                 change: MembershipChange? = null): Set<GrantPath> {
    val result = linkedSetOf<GrantPath>()
    val parents = mutableMapOf<String, MutableSet<String>>()
    val roots = linkedSetOf<String>()
    if (subject.group) roots.add(subject.id)
    for (g in groups) {
        for (child in g.childGroupIds) parents.getOrPut(child) { linkedSetOf() }.add(g.id)
        if (!subject.group && g.children.any { it.id == subject.id || (subject.npub != null && it.fields["npub"] == subject.npub) })
            roots.add(g.id)
    }
    if (change != null) {
        val edges = if (change.member.group) parents.getOrPut(change.member.id) { linkedSetOf() }
            else if (change.member == subject) roots else null
        if (change.remove) edges?.remove(change.parent) else edges?.add(change.parent)
    }
    val byKey = grants.groupBy { it.grantKey }
    if (!subject.group) byKey["actor:" + subject.id]?.forEach { result.add(GrantPath(it, emptyList())) }
    for (root in roots) {
        val seen = mutableSetOf<String>()
        val queue = ArrayDeque(listOf(listOf(root)))
        while (queue.isNotEmpty()) {
            val path = queue.removeFirst()
            val id = path.last()
            if (!seen.add(id)) continue
            byKey["group:$id"]?.forEach { result.add(GrantPath(it, path)) }
            for (parent in parents[id].orEmpty()) if (parent !in seen) queue.add(path + parent)
        }
    }
    return result
}
