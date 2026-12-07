package studio.otherstuff.ambulando.core.workspaces

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.management.AdministrationCommand
import studio.otherstuff.ambulando.core.transport.WorkspaceRecord
import studio.otherstuff.ambulando.core.transport.obj

class WorkspaceFeatureFlagsTest {
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun aFlagIsOffUnlessTheWorkspaceRecordsExactlyTrue() {
        assertFalse(WorkspaceFeatureFlags.isEnabled(null, WorkspaceFeatureFlags.CANVAS))
        assertFalse(WorkspaceFeatureFlags.isEnabled(json("{}"), WorkspaceFeatureFlags.CANVAS))
        assertFalse(WorkspaceFeatureFlags.isEnabled(json("""{"feature_flags":{"canvas":false}}"""), WorkspaceFeatureFlags.CANVAS))
        assertFalse(WorkspaceFeatureFlags.isEnabled(json("""{"feature_flags":{"canvas":"true"}}"""), WorkspaceFeatureFlags.CANVAS))
        assertFalse(WorkspaceFeatureFlags.isEnabled(json("""{"feature_flags":[true]}"""), WorkspaceFeatureFlags.CANVAS))
        assertFalse(WorkspaceFeatureFlags.isEnabled(json("""{"feature_flags":{"workrooms":true}}"""), WorkspaceFeatureFlags.CANVAS))
        assertTrue(WorkspaceFeatureFlags.isEnabled(json("""{"feature_flags":{"canvas":true}}"""), WorkspaceFeatureFlags.CANVAS))
    }

    @Test fun settingAFlagKeepsOtherMetadataAndFlags() {
        val before = json("""{"theme":"x","feature_flags":{"workrooms":true}}""")
        val on = WorkspaceFeatureFlags.with(before, WorkspaceFeatureFlags.CANVAS, true)
        assertEquals(JsonPrimitive("x"), on["theme"])
        assertTrue(WorkspaceFeatureFlags.isEnabled(on, "workrooms"))
        assertTrue(WorkspaceFeatureFlags.isEnabled(on, WorkspaceFeatureFlags.CANVAS))
        assertFalse(WorkspaceFeatureFlags.isEnabled(WorkspaceFeatureFlags.with(on, WorkspaceFeatureFlags.CANVAS, false), WorkspaceFeatureFlags.CANVAS))
        assertEquals(json("""{"feature_flags":{"canvas":false}}"""), WorkspaceFeatureFlags.with(null, WorkspaceFeatureFlags.CANVAS, false))
    }

    @Test fun theWorkspaceRecordReadsItsOwnMetadata() {
        fun record(raw: JsonObject) = WorkspaceRecord("w", "npub", "L", null, null, null, null, raw)
        assertFalse(record(json("{}")).featureEnabled(WorkspaceFeatureFlags.CANVAS))
        assertTrue(record(json("""{"metadata":{"feature_flags":{"canvas":true}}}""")).featureEnabled(WorkspaceFeatureFlags.CANVAS))
    }

    @Test fun theProfileWriteCarriesMetadataOnlyWhenGiven() {
        val workspace = "2e5caefd-dd65-45d2-b747-ee874e8e5fc9"
        val plain = AdministrationCommand.Profile("Studio", "", "").request(workspace).body!!
        assertFalse("metadata" in plain)
        val metadata = WorkspaceFeatureFlags.with(null, WorkspaceFeatureFlags.CANVAS, true)
        val body = AdministrationCommand.Profile("Studio", "", "", metadata = metadata).request(workspace).body!!
        assertEquals(metadata, body.obj("metadata"))
        assertEquals(JsonPrimitive("Studio"), body["name"])
    }
}
