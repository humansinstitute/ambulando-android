package studio.otherstuff.ambulando.app

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import studio.otherstuff.ambulando.core.transport.DocRecord
import studio.otherstuff.ambulando.core.transport.FileRecord

/** How the Docs list is ordered. A view choice on this device; never sent to Tower. */
enum class DocSort(val wire: String, val label: String) {
    UPDATED("updated", "Updated"), TITLE("title", "Title");

    companion object { fun from(wire: String?): DocSort = entries.firstOrNull { it.wire == wire } ?: UPDATED }
}

/** How the Docs list is grouped: not at all, by channel, or by how recently it changed. */
enum class DocGroup(val wire: String, val label: String) {
    NONE("none", "None"), CHANNEL("channel", "Channel"), UPDATED("updated", "Updated");

    companion object { fun from(wire: String?): DocGroup = entries.firstOrNull { it.wire == wire } ?: NONE }
}

/** A document or an artefact file (whiteboard, HTML, flow) as one list entry. */
sealed interface ArtefactEntry {
    val id: String
    val title: String
    val channelId: String
    val updatedAt: String

    data class Document(val doc: DocRecord) : ArtefactEntry {
        override val id get() = doc.id
        override val title get() = doc.title
        override val channelId get() = doc.channelId
        override val updatedAt get() = doc.updatedAt
    }

    data class Artefact(val file: FileRecord) : ArtefactEntry {
        override val id get() = "artefact:" + file.id
        override val title get() = file.displayName
        override val channelId get() = file.channelId
        override val updatedAt get() = file.updatedAt
    }
}

data class ArtefactSection(val key: String, val header: String?, val entries: List<ArtefactEntry>)

/** Sorting and grouping of the Docs list, pure so each choice is unit tested. */
object ArtefactListing {
    private val buckets = listOf("Today", "This week", "Earlier")

    /** "Today", "This week" (the last seven days) or "Earlier", in the viewer's zone. An unreadable time is "Earlier". */
    fun bucket(updatedAt: String, now: Instant, zone: ZoneId): String {
        val then = runCatching { Instant.parse(updatedAt) }.getOrNull() ?: runCatching { java.time.OffsetDateTime.parse(updatedAt).toInstant() }.getOrNull() ?: return "Earlier"
        val today = now.atZone(zone).toLocalDate()
        val day = then.atZone(zone).toLocalDate()
        return when {
            !day.isBefore(today) -> "Today"
            ChronoUnit.DAYS.between(day, today) < 7 -> "This week"
            else -> "Earlier"
        }
    }

    fun sorted(entries: List<ArtefactEntry>, sort: DocSort): List<ArtefactEntry> = when (sort) {
        DocSort.UPDATED -> entries.sortedWith(compareByDescending<ArtefactEntry> { it.updatedAt }.thenBy { it.title.lowercase() })
        DocSort.TITLE -> entries.sortedWith(compareBy<ArtefactEntry> { it.title.lowercase() }.thenByDescending { it.updatedAt })
    }

    fun sections(entries: List<ArtefactEntry>, sort: DocSort, group: DocGroup, channelName: (String) -> String, now: Instant, zone: ZoneId): List<ArtefactSection> {
        val ordered = sorted(entries, sort)
        if (ordered.isEmpty()) return emptyList()
        return when (group) {
            DocGroup.NONE -> listOf(ArtefactSection("all", null, ordered))
            DocGroup.CHANNEL -> ordered.groupBy { it.channelId }.entries.sortedBy { channelName(it.key).lowercase() }
                .map { (id, list) -> ArtefactSection("channel:$id", "#" + channelName(id), list) }
            DocGroup.UPDATED -> ordered.groupBy { bucket(it.updatedAt, now, zone) }.let { by ->
                buckets.mapNotNull { name -> by[name]?.let { ArtefactSection("bucket:$name", name, it) } }
            }
        }
    }
}
