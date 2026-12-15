package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*

/** App-owned command planner, mirrored from sol/src/app-data/inbox-commands.js. No I/O. */
object InboxCommands {
    private fun fail(code: String): Nothing = throw AppDataFormatError(code)
    fun counter(value: JsonElement?): String {
        val p = value as? JsonPrimitive ?: fail("bad_counter")
        if (!p.isString) {
            val number = p.doubleOrNull ?: fail("bad_counter")
            if (!number.isFinite() || number < 0 || number > 9007199254740991.0) fail("bad_counter")
            val integer = number.toLong()
            if (integer.toDouble() != number) fail("bad_counter")
            return integer.toString() // JS String(number) normalizes safe integral numbers, including -0/exponents.
        }
        val s = p.content
        if (!Regex("^(0|[1-9][0-9]*)$").matches(s)) fail("bad_counter")
        if (s.toLongOrNull() == null) fail("counter_overflow")
        return s
    }
    private fun token(value: JsonElement?): String = counter(value).also {
        if (it.toLong() > Int.MAX_VALUE) fail("inbox_version_overflow")
    }
    private fun nullable(value: JsonElement?): String? = if (value == null || value == JsonNull) null else counter(value)
    fun table(type: String): String {
        if (type !in setOf("thread", "task", "document", "file")) fail("bad_view_type")
        return if (type == "file") "file_resource_view_states" else "resource_view_states"
    }
    fun plan(input: JsonObject): JsonObject {
        fun text(name: String) = (input[name] as? JsonPrimitive)?.content ?: ""
        val existing = input["existing"] as? JsonObject
        val type = text("resourceType")
        val table = table(type)
        val resource = text("resourceId")
        val key = existing?.get("id")?.takeUnless { it == JsonNull }?.jsonPrimitive?.content
            ?: AppDataKeys.derivedRowId(AppDataFamily.RESOURCE_VIEW_STATE, type, resource)
        listOf(resource, text("scopeId"), text("channelId"), key).forEach { AppDataKeys.requireUuid(it, "inbox") }
        val activity = counter(input["activityVersion"])
        val observed = token(input["observedInboxVersion"])
        val intent = text("intent")
        if (intent !in setOf("dismiss", "restore", "unread", "view")) fail("bad_inbox_intent")
        if (existing != null && (existing["deleted_at"]?.let { it != JsonNull && it.jsonPrimitive.content.isNotEmpty() } == true ||
            existing["resource_type"]?.jsonPrimitive?.content != type || existing["resource_id"]?.jsonPrimitive?.content != resource)) fail("inbox_identity_mismatch")
        val current = token(existing?.get("inbox_version")?.takeUnless { it == JsonNull } ?: JsonPrimitive(0))
        if (observed != current) return buildJsonObject {
            put("op", "conflict"); put("reason", "inbox_version_conflict"); put("inboxVersion", current)
        }
        val viewed = counter(existing?.get("viewed_activity_version")?.takeUnless { it == JsonNull } ?: JsonPrimitive(0))
        val dismissed = nullable(existing?.get("inbox_dismissed_activity_version"))
        val unread = nullable(existing?.get("inbox_unread_activity_version"))
        fun decimal(s: String?): JsonElement = s?.let(::JsonPrimitive) ?: JsonNull
        val before = linkedMapOf("viewed_activity_version" to decimal(viewed), "inbox_dismissed_activity_version" to decimal(dismissed), "inbox_unread_activity_version" to decimal(unread))
        val next = before.toMutableMap()
        fun max(a: String, b: String) = if (a.toLong() > b.toLong()) a else b
        // Compose both changes before computing the one row patch and inbox token.
        if (intent == "view" || (intent == "dismiss" && type == "thread" && input["readThroughDismissal"] == JsonPrimitive(true))) {
            next["viewed_activity_version"] = decimal(max(viewed, activity))
            if (unread != null && activity.toLong() >= unread.toLong()) next["inbox_unread_activity_version"] = JsonNull
        }
        when (intent) {
            "dismiss" -> next["inbox_dismissed_activity_version"] = decimal(dismissed?.let { max(it, activity) } ?: activity)
            "restore" -> next["inbox_dismissed_activity_version"] = JsonNull
            "unread" -> { next["inbox_unread_activity_version"] = decimal(activity); next["inbox_dismissed_activity_version"] = JsonNull }
        }
        val data = next.filter { (k, v) -> before[k] != v }.toMutableMap()
        if (data.isEmpty()) return buildJsonObject { put("op", "noop"); put("reason", "inbox_unchanged") }
        val changed = data.keys.any { it != "viewed_activity_version" }
        val nextToken = if (changed) token(JsonPrimitive((current.toLong() + 1).toString())) else current
        if (changed) data["inbox_version"] = JsonPrimitive(nextToken.toInt())
        val version = if (existing == null) "0" else counter(existing["row_version"]).also { if (it == "0") fail("expected_version_required") }
        return buildJsonObject {
            put("op", if (existing == null) "insert" else "update"); put("table", table); put("key", key)
            input["mutationId"]?.let { put("mutationId", it) }; put("expectedRowVersion", version)
            put("data", if (existing != null) JsonObject(data) else buildJsonObject {
                put("resource_type", type); put("resource_id", resource); put("scope_id", text("scopeId")); put("channel_id", text("channelId"))
                next.forEach { (k, v) -> put(k, v) }; put("inbox_version", nextToken.toInt())
            })
        }
    }
    /** Join only independently authorized source projections, never state-provided resource access. */
    fun join(source: JsonObject?, state: JsonObject?, scopeId: String?, now: Long, windowMs: Long = 5 * 86400000L): JsonObject? {
        fun JsonObject.text(k: String) = (get(k) as? JsonPrimitive)?.takeUnless { it == JsonNull }?.content
        if (source == null || source["authorized"] != JsonPrimitive(true) || source.text("deleted_at") != null ||
            source.text("archived_at") != null || source.text("record_state") in setOf("deleted", "archived")) return null
        if (scopeId != null && source.text("scope_id") != scopeId) return null
        val time = runCatching { java.time.Instant.parse(source.text("activity_at")).toEpochMilli() }.getOrNull() ?: return null
        if (time < now - windowMs || time > now) return null
        if (state != null && (state["resource_type"] != source["resource_type"] || state["resource_id"] != source["resource_id"])) fail("inbox_identity_mismatch")
        val activity = counter(source["activity_version"])
        val attention = counter(source["attention_activity_version"]?.takeUnless { it == JsonNull } ?: source["activity_version"])
        val viewed = counter(state?.get("viewed_activity_version")?.takeUnless { it == JsonNull } ?: JsonPrimitive(0))
        val dismissal = nullable(state?.get("inbox_dismissed_activity_version"))
        return JsonObject(source + mapOf(
            "inbox_dismissed" to JsonPrimitive(dismissal != null && dismissal.toLong() >= activity.toLong()),
            "inbox_unread" to JsonPrimitive(attention.toLong() > viewed.toLong() || nullable(state?.get("inbox_unread_activity_version")) != null),
            "inbox_version" to JsonPrimitive(token(state?.get("inbox_version")?.takeUnless { it == JsonNull } ?: JsonPrimitive(0)).toInt()),
        ))
    }

}
