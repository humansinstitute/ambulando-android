package studio.otherstuff.ambulando.app

import studio.otherstuff.ambulando.core.transport.FileRecord

enum class FileSort(val wire: String, val label: String) {
    UPDATED("updated", "Updated"), NAME("name", "Name"), SIZE("size", "Size"), KIND("kind", "Kind");

    companion object { fun from(wire: String?): FileSort = entries.firstOrNull { it.wire == wire } ?: UPDATED }
}

enum class FileGroup(val wire: String, val label: String) {
    CHANNEL("channel", "Channel"), KIND("kind", "Kind"), NONE("none", "None");

    companion object { fun from(wire: String?): FileGroup = entries.firstOrNull { it.wire == wire } ?: CHANNEL }
}

data class FileSection(val key: String, val header: String?, val files: List<FileRecord>)

/** Search, sort and grouping of the Files list. A view choice on this device; never sent to Tower. */
object FileListing {
    /** A plain word for what a file is, from its content type (and, failing that, its extension). */
    fun kind(file: FileRecord): String {
        val type = file.contentType?.lowercase()?.substringBefore(';')?.trim().orEmpty()
        val ext = file.displayName.substringAfterLast('.', "").lowercase()
        return when {
            studio.otherstuff.ambulando.core.workspaces.NSitePackage.declared(file.displayName, file.contentType) -> "NSite package"
            type.startsWith("image/") -> "Image"
            type.startsWith("video/") -> "Video"
            type.startsWith("audio/") -> "Audio"
            type.contains("pdf") || ext == "pdf" -> "PDF"
            type.contains("csv") || type.contains("spreadsheet") || type.contains("excel") || ext == "csv" -> "Spreadsheet"
            type.contains("zip") || type.contains("tar") || type.contains("gzip") || ext in setOf("zip", "tar", "gz") -> "Archive"
            type == "application/json" || type.contains("markdown") || type.startsWith("text/") || ext in setOf("txt", "md", "json", "log") -> "Text"
            type.contains("word") || type.contains("presentation") || type.contains("opendocument") -> "Document"
            else -> "File"
        }
    }

    fun matches(file: FileRecord, query: String, channelName: String?): Boolean {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return true
        val haystack = listOfNotNull(file.displayName, kind(file), channelName).joinToString("\n")
        return words.all { haystack.contains(it, ignoreCase = true) }
    }

    fun sorted(files: List<FileRecord>, sort: FileSort): List<FileRecord> = when (sort) {
        FileSort.UPDATED -> files.sortedWith(compareByDescending<FileRecord> { it.updatedAt }.thenBy { it.displayName.lowercase() })
        FileSort.NAME -> files.sortedWith(compareBy<FileRecord> { it.displayName.lowercase() }.thenByDescending { it.updatedAt })
        FileSort.SIZE -> files.sortedWith(compareByDescending<FileRecord> { it.sizeBytes ?: -1L }.thenBy { it.displayName.lowercase() })
        FileSort.KIND -> files.sortedWith(compareBy<FileRecord> { kind(it) }.thenBy { it.displayName.lowercase() })
    }

    fun sections(files: List<FileRecord>, sort: FileSort, group: FileGroup, channelName: (String) -> String): List<FileSection> {
        val ordered = sorted(files, sort)
        if (ordered.isEmpty()) return emptyList()
        return when (group) {
            FileGroup.NONE -> listOf(FileSection("all", null, ordered))
            FileGroup.CHANNEL -> ordered.groupBy { it.channelId }.entries.sortedBy { channelName(it.key).lowercase() }
                .map { (id, list) -> FileSection("channel:$id", "#" + channelName(id), list) }
            FileGroup.KIND -> ordered.groupBy { kind(it) }.entries.sortedBy { it.key }.map { (k, list) -> FileSection("kind:$k", k, list) }
        }
    }
}
