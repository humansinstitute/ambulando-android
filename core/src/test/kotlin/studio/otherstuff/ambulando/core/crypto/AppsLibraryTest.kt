package studio.otherstuff.ambulando.core.crypto

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AppsLibraryTest {
    private val base = AppEntry(AppDefinition("web","https://example.org/","Example",thumbnail_url="https://example.org/i.png"))
    @Test fun missingStateOrDefinitionFieldsNeverProduceAnActiveApp() {
        val fixture = Json.parseToJsonElement(javaClass.getResource("/unified-apps/fixtures.json")!!.readText())
        val entries = fixture.jsonObject.getValue("snapshot").jsonObject.getValue("entries").jsonArray
        for (value in entries) {
            val row = value.jsonObject
            val entry = Json.decodeFromJsonElement<AppEntry>(row)
            entry.validate()
            assertEquals(row,Json.encodeToJsonElement(entry))
            for (field in row.keys) {
                assertThrows(kotlinx.serialization.SerializationException::class.java) {
                    Json.decodeFromJsonElement<AppEntry>(JsonObject(row - field))
                }
            }
            val definition = row.getValue("definition").jsonObject
            for (field in definition.keys) {
                assertThrows(kotlinx.serialization.SerializationException::class.java) {
                    Json.decodeFromJsonElement<AppDefinition>(JsonObject(definition - field))
                }
            }
        }
    }
    @Test fun clearAndArchiveSurviveRepeatMigration() {
        val archived = base.copy(state="archived", overrides=buildJsonObject { put("thumbnail_url",JsonNull) })
        val first = migrateApps(emptyList(),listOf(archived, archived))
        assertEquals(listOf(archived),first.entries)
        assertNull(first.entries.single().thumbnail)
        assertEquals(first,migrateApps(first.entries,listOf(archived)))
        assertEquals(base.definition.thumbnail_url,base.thumbnail)
    }
    @Test fun divergenceRequiresReviewAndTombstonesWin() {
        val other = base.copy(order=7)
        assertEquals(2,migrateApps(emptyList(),listOf(base,other)).review.size)
        val removed = base.copy(state="removed")
        assertEquals(listOf(removed),migrateApps(listOf(removed),listOf(base)).entries)
    }
    @Test fun invalidDestinationsCannotOverrideNativeLaunch() {
        assertThrows(IllegalArgumentException::class.java) {
            base.copy(definition=AppDefinition("builtin","goals","Goals"),
                overrides=buildJsonObject { put("destination","https://example.org/") }).validate()
        }
    }

    @Test fun privateInstallationAndDivergentCustomisationsRequireReview() {
        val id="00000000-0000-4000-8000-000000000001"
        val site=AppEntry(AppDefinition("file","$id/$id","Private site"))
        val fresh=reviewLegacyApps(emptyList(),emptyList(),listOf(site),emptySet())
        assertTrue(fresh.entries.isEmpty())
        assertEquals(listOf(site),fresh.review)
        val custom=site.copy(overrides=buildJsonObject { put("name","My app"); put("thumbnail_url",JsonNull) },order=9)
        val review=reviewLegacyApps(listOf(custom),listOf(site),emptyList(),emptySet())
        assertEquals(listOf(custom),review.entries)
        assertEquals(listOf(site),review.review)
        val decisions=setOf(site.legacyFingerprint())
        assertTrue(reviewLegacyApps(listOf(custom),listOf(site),emptyList(),decisions).review.isEmpty())
        assertEquals(1,reviewLegacyApps(listOf(custom),listOf(site.copy(order=1)),emptyList(),decisions).review.size)
        assertTrue(reviewLegacyApps(listOf(site.copy(state="removed")),emptyList(),listOf(site),emptySet()).review.isEmpty())
    }
}
