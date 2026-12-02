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

}
