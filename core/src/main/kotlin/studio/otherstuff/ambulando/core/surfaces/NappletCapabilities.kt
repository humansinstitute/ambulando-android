package studio.otherstuff.ambulando.core.surfaces

import kotlinx.serialization.json.*

/**
 * Host runtime 4 capability declarations (docs/napplet-media-bridge.md). Generic: no application slug, schema or
 * filename is known to the host. A declaration only narrows what the frame may ask for; NStack checks every read.
 */
data class ChannelFilesDeclaration(
    /** Null means every channel the viewer can already read in the installation's workspace. */
    val channels: Set<String>?,
    val suffix: String,
    val mime: String,
    val operations: Set<String>,
)

data class FileMediaDeclaration(
    val list: String,
    val file: String,
    val version: String,
    val mimes: Set<String>,
    val operations: Set<String>,
)

data class NappletCapabilities(val files: ChannelFilesDeclaration?, val media: FileMediaDeclaration?) {
    class Unsupported(val capability: String) : Exception("Unsupported napplet capability $capability")

    /** Operation names this host accepts in a capability envelope, by capability. */
    fun operations(capability: String): Set<String> = when (capability) {
        CHANNEL_FILES -> files?.operations.orEmpty()
        FILE_MEDIA -> media?.operations.orEmpty()
        else -> emptySet()
    }

    /** Plain-language access summary for the approval screen. */
    fun descriptions(): List<String> = listOfNotNull(
        files?.let { f ->
            val where = if (f.channels == null) "channels you can already open in this workspace" else "${f.channels.size} selected channel${if (f.channels.size == 1) "" else "s"}"
            "Find and read JSON Files named *${f.suffix} in $where. Each File is checked with NStack before its name is shown."
        },
        media?.let { m ->
            val types = m.mimes.sorted().joinToString(", ")
            val verb = if ("present" in m.operations) "list and play" else "list"
            "$verb revisions of media Files ($types) referenced by those Files in the same channel. Playback opens in an Ambulando player; the app never receives the media bytes."
        },
    )

    companion object {
        const val HOST_VERSION = 4L
        const val CHANNEL_FILES = "channel_files"
        const val FILE_MEDIA = "file_media"
        private val suffixPattern = Regex("\\.[a-z0-9._-]{1,63}")
        private val mediaMime = Regex("(video|audio)/[a-z0-9][a-z0-9.+-]{0,63}")

        /** Throws [Unsupported] naming the first capability this host does not implement exactly. */
        fun parse(manifest: JsonObject): NappletCapabilities {
            val caps = manifest.getValue("capabilities").jsonObject
            var files: ChannelFilesDeclaration? = null
            var media: FileMediaDeclaration? = null
            for ((name, value) in caps.entries.sortedBy { it.key }) {
                val c = value.jsonObject
                val version = (c["version"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                val resources = c.getValue("resources").jsonArray.map { it.jsonPrimitive.content }
                val operations = c.getValue("operations").jsonArray.map { it.jsonPrimitive.content }.toSet()
                when {
                    name == CHANNEL_FILES && version == 1L -> files = runCatching { channelFiles(resources, operations) }.getOrElse { throw Unsupported(name) }
                    name == FILE_MEDIA && version == 1L -> media = runCatching { fileMedia(resources, operations) }.getOrElse { throw Unsupported(name) }
                    else -> throw Unsupported(name)
                }
            }
            if (media != null && (files == null || "read" !in files.operations)) throw Unsupported(FILE_MEDIA)
            return NappletCapabilities(files, media)
        }

        private fun channelFiles(resources: List<String>, operations: Set<String>): ChannelFilesDeclaration {
            require(operations.isNotEmpty() && operations.all { it in setOf("discover", "read") } && ("read" !in operations || "discover" in operations))
            val suffixes = resources.filter { it.startsWith("suffix:") }.map { it.removePrefix("suffix:") }
            val mimes = resources.filter { it.startsWith("mime:") }
            val accessible = resources.count { it == "channels:accessible" }
            val channels = resources.filter { it.startsWith("channel:") }.map { it.removePrefix("channel:") }
            require(suffixes.size == 1 && suffixPattern.matches(suffixes.single()))
            require(mimes == listOf("mime:application/json"))
            require(channels.all { GenericNapplet.uuid.matches(it) })
            require(accessible == 1 && channels.isEmpty() || accessible == 0 && channels.size in 1..32)
            require(suffixes.size + mimes.size + accessible + channels.size == resources.size)
            return ChannelFilesDeclaration(if (accessible == 1) null else channels.toSet(), suffixes.single(), "application/json", operations)
        }

        private fun fileMedia(resources: List<String>, operations: Set<String>): FileMediaDeclaration {
            require(operations.isNotEmpty() && operations.all { it in setOf("resolve", "present") } && ("present" !in operations || "resolve" in operations))
            fun one(prefix: String): String {
                val values = resources.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
                require(values.size == 1 && NappletRuntimeProtocol.name.matches(values.single())); return values.single()
            }
            require(resources.count { it == "source:channel_files" } == 1)
            val list = one("list:"); val file = one("file:"); val version = one("version:")
            val mimes = resources.filter { it.startsWith("mime:") }.map { it.removePrefix("mime:") }
            require(mimes.size in 1..8 && mimes.all { mediaMime.matches(it) })
            require(4 + mimes.size == resources.size)
            return FileMediaDeclaration(list, file, version, mimes.toSet(), operations)
        }
    }
}
