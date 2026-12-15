package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

class InboxCommandsTest {
    @Test fun frozenSharedCommandVectors() {
        val bytes = javaClass.getResourceAsStream("/appdata/inbox-commands.v1.json")!!.readBytes()
        assertEquals("f4046bd99e442f0f3c65f4c2edbe036f8c58bace2918e2b29251505bd8d2c9e5", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        val vectors = Json.parseToJsonElement(bytes.decodeToString()).jsonObject["vectors"]!!.jsonArray
        for (entry in vectors) {
            val v = entry.jsonObject
            assertEquals(v["name"]!!.jsonPrimitive.content, v["expected"], InboxCommands.plan(v["input"]!!.jsonObject))
        }
    }
    @Test fun frozenSharedJoinVectors() {
        val bytes = javaClass.getResourceAsStream("/appdata/inbox-joins.v1.json")!!.readBytes()
        assertEquals("88d818051a13561b8d7599d4d2f847f5b80d4168f6ff468b204919431b2e3c64", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        val fixture = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        for (entry in fixture["vectors"]!!.jsonArray) {
            val v = entry.jsonObject
            val actual = InboxCommands.join(v["source"] as? JsonObject, v["state"] as? JsonObject, fixture["scopeId"]!!.jsonPrimitive.content, fixture["now"]!!.jsonPrimitive.long)
            val expected = v["expected"]
            assertEquals(v["name"]!!.jsonPrimitive.content, expected, if (expected == JsonNull) JsonNull else JsonObject(actual!!.filterKeys { it in expected!!.jsonObject.keys }))
        }
    }

    @Test fun safeJsonNumbersNormalizeLikeTheSharedJavascriptPlanner() {
        assertEquals("12", InboxCommands.counter(JsonPrimitive(12.0)))
        assertEquals("1000", InboxCommands.counter(Json.parseToJsonElement("1e3")))
        assertEquals("0", InboxCommands.counter(Json.parseToJsonElement("-0")))
        for (bad in listOf(JsonPrimitive("1e3"), JsonPrimitive(9007199254740993L), JsonPrimitive(1.5))) {
            try { InboxCommands.counter(bad); org.junit.Assert.fail("not an exact counter") }
            catch (e: AppDataFormatError) { assertEquals("bad_counter", e.code) }
        }
    }
    @Test fun canonicalMaterializationRejectsUnsafeNumericBigints() {
        val base = buildJsonObject {
            put("id", "00000000-0000-4000-8000-000000000001"); put("workspace_id", "00000000-0000-4000-8000-000000000002")
            put("resource_type", "task"); put("resource_id", "00000000-0000-4000-8000-000000000003")
            put("row_version", "9007199254740995"); put("viewed_activity_version", "9007199254740993")
        }
        val exact = AppDataCodecs.viewStateFromRow(AppDataRow(base))
        assertEquals(9007199254740995L, exact.rowVersion); assertEquals(9007199254740993L, exact.viewedActivityVersion)
        try { AppDataCodecs.viewStateFromRow(AppDataRow(JsonObject(base + ("inbox_version" to JsonPrimitive("2147483648"))))); org.junit.Assert.fail("int32 token overflow") }
        catch (e: AppDataFormatError) { assertEquals("inbox_version_overflow", e.code) }
        for (key in listOf("row_version", "viewed_activity_version")) {
            val bad = JsonObject(base + (key to JsonPrimitive(9007199254740993L)))
            try { AppDataCodecs.viewStateFromRow(AppDataRow(bad)); org.junit.Assert.fail("unsafe numeric bigint must not materialize") }
            catch (e: AppDataFormatError) { assertEquals("bad_counter", e.code) }
        }
    }


    @Test fun threadDoneUpdatesBothPositionsInOnePatchAndProtectsLaterUnread() {
        val id = java.util.UUID.randomUUID().toString()
        for (marker in listOf(4, 5)) {
            val plan = InboxCommands.plan(buildJsonObject {
                put("resourceType", "thread"); put("resourceId", id); put("scopeId", id); put("channelId", id)
                put("intent", "dismiss"); put("readThroughDismissal", true)
                put("activityVersion", "4"); put("observedInboxVersion", 2)
                putJsonObject("existing") {
                    put("resource_type", "thread"); put("resource_id", id); put("row_version", 9)
                    put("inbox_version", 2); put("inbox_unread_activity_version", marker)
                    put("viewed_activity_version", 1)
                }
            })
            val data = plan.getValue("data").jsonObject
            assertEquals(JsonPrimitive("4"), data["viewed_activity_version"])
            assertEquals(JsonPrimitive("4"), data["inbox_dismissed_activity_version"])
            assertEquals(JsonPrimitive(3), data["inbox_version"])
            assertEquals(if (marker == 4) JsonNull else null, data["inbox_unread_activity_version"])
        }
    }
}
