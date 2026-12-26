package studio.otherstuff.ambulando.app.web

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import studio.otherstuff.ambulando.core.appdata.*
import studio.otherstuff.ambulando.core.transport.*
import java.util.UUID

/** Online commands. A missing grant, stale document or uncertain receipt never becomes a successful local save. */
internal class QuickDataStore(
    private val tables: TypedInboxTables,
    private val channel: String,
    private val file: String,
    private val actor: String,
) : QuickDataBridge.Store {
    private val values = "quick_data_values"
    private val responses = "quick_data_responses"

    private fun rows(collection: String?, key: String? = null, id: String? = null): List<JSONObject> {
        val filters = mutableMapOf("container_id" to channel, "artefact_id" to file)
        if (collection != null) filters["collection_name"] = collection
        if (key != null) filters["item_key"] = key
        if (id != null) filters["id"] = id
        val where = JsonArray(filters.map { (column, value) -> buildJsonObject {
            put("column", column); put("op", "eq"); put("value", value)
        } })
        val table = if (collection == null) values else responses
        return runBlocking { tables.verifyQuickDataProfile(); tables.rows(table, maxPages = 20, where = where, limit = 100) }.map { row ->
            require(filters.all { (column, expected) -> row[column] == JsonPrimitive(expected) })
            val raw = JSONObject(row.toString())
            val creator = raw.getString("created_by_actor_id")
            require(isUUID(creator) && isUUID(raw.getString("id")))
            val encoded = raw.getString("payload_json")
            require(encoded.toByteArray().size <= 32768)
            val payload = TowerJson.parseToJsonElement(encoded)
            if (collection != null) require(payload is JsonObject)
            JSONObject().apply {
                put("id", raw.getString("id"))
                put("version", raw.getLong("row_version").also { require(it in 1..9007199254740991L) })
                put("createdBy", creator)
                put("mine", creator == actor)
                put("key", collection ?: raw.getString("item_key"))
                put("data", org.json.JSONTokener(payload.toString()).nextValue())
            }
        }
    }

    override fun get(key: String) = rows(null, key).also { require(it.size <= 1) }.singleOrNull()
    override fun list(collection: String?) = JSONArray(rows(collection))
    override fun response(collection: String, id: String) = rows(collection, id = id).singleOrNull()

    private fun write(collection: String?, key: String?, id: String, version: Long, data: Any?) {
        val fields = buildJsonObject {
            if (version == 0L) {
                put("artefact_id", file)
                if (collection == null) put("item_key", requireNotNull(key)) else put("collection_name", collection)
            }
            if (data != null) {
                val encoded = JSONArray().put(data).toString().drop(1).dropLast(1)
                require(encoded.toByteArray().size <= 32768)
                put("payload_json", encoded)
            }
        }
        val kind = if (data == null) "delete" else if (version == 0L) "insert" else "update"
        val op = TypedRowOp(if (collection == null) values else responses, id, kind,
            version.toString(), fields, channel.takeIf { version == 0L })
        when (runBlocking { tables.verifyQuickDataProfile(); tables.write(op, UUID.randomUUID().toString()) }) {
            is TypedWrite.Conflict -> throw QuickDataBridge.Conflict()
            is TypedWrite.Failed -> error("Write unavailable")
            is TypedWrite.Committed -> Unit
        }
    }

    override fun set(key: String, data: Any, version: Long): JSONObject {
        val before = get(key)
        if ((before?.getLong("version") ?: 0L) != version) throw QuickDataBridge.Conflict()
        val id = before?.getString("id") ?: UUID.randomUUID().toString()
        write(null, key, id, version, data)
        return requireNotNull(get(key)).also { require(it.getString("id") == id && it.getLong("version") == version + 1) }
    }

    override fun add(collection: String, data: JSONObject): JSONObject {
        val id = UUID.randomUUID().toString()
        write(collection, null, id, 0, data)
        return requireNotNull(response(collection, id)).also { require(it.getBoolean("mine")) }
    }

    override fun changeOwn(collection: String, id: String, version: Long, patch: JSONObject?): JSONObject? {
        val before = requireNotNull(response(collection, id))
        require(before.getBoolean("mine"))
        if (before.getLong("version") != version) throw QuickDataBridge.Conflict()
        write(collection, null, id, version, patch)
        if (patch == null) return null
        return requireNotNull(response(collection, id)).also { require(it.getLong("version") == version + 1) }
    }
}
