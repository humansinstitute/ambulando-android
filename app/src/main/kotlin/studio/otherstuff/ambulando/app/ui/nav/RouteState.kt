package studio.otherstuff.ambulando.app.ui.nav

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * The open section and each section's stack of records, as saved per connection and workspace for
 * in-session workspace switches and Activity recreation. Ordinary cold startup deliberately skips these
 * stacks for the first workspace and opens Home. Only routes of the same workspace are restored.
 */
object RouteState {
    data class Snapshot(val section: String?, val stacks: Map<String, List<WorkRoute>>, val restoreHome: Boolean = false)

    fun encode(section: String, stacks: Map<String, List<WorkRoute>>): String = buildJsonObject {
        put("section", section)
        put("stacks", buildJsonObject { stacks.filterValues { it.isNotEmpty() }.forEach { (key, routes) -> put(key, JsonArray(routes.map(::encode))) } })
    }.toString()

    fun decode(text: String?, workspaceId: String): Snapshot? {
        val root = runCatching { Json.parseToJsonElement(text ?: return null).jsonObject }.getOrNull() ?: return null
        val section = (root["section"] as? JsonPrimitive)?.contentOrNull
        val stacks = (root["stacks"] as? JsonObject)?.mapValues { (key, routes) ->
            val top = (routes as? JsonArray)?.lastOrNull() as? JsonObject
            if (key == section && top?.get("w") == JsonPrimitive(workspaceId) && top["t"] == JsonPrimitive("reminders")) {
                return Snapshot("deck", emptyMap(), restoreHome = true)
            }
            (routes as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::route) }.filter { it.workspaceId == workspaceId }
        }.orEmpty()
        return Snapshot(section, stacks)
    }

    private fun encode(route: WorkRoute): JsonObject = buildJsonObject {
        put("w", route.workspaceId)
        when (route) {
            is WorkRoute.WorkspaceReport -> { put("t", "workspace-report") }
            is WorkRoute.DailyMetrics -> { put("t", "daily-tracker") }
            is WorkRoute.ScreeningRoom -> { put("t", "screening-room") }
            is WorkRoute.PersonalInbox -> { put("t", "personal-inbox") }
            is WorkRoute.Loops -> {
                put("t", "loops")
                route.routineId?.let { put("a", it) }
                route.link?.let {
                    put("scope", it.scope)
                    put("channel", it.channel)
                    put("version", it.version)
                    put("run", it.run)
                    put("action", route.action)
                }
            }
            is WorkRoute.Goals -> { put("t", "goals") }
            is WorkRoute.Goal -> { put("t", "goal"); put("a", route.fileId) }
            is WorkRoute.ChiefOfStaff -> { put("t", if (route.setup) "personal-chief" else "chief-of-staff") }
            is WorkRoute.Scope -> { put("t", "scope"); put("a", route.scopeId) }
            is WorkRoute.Task -> { put("t", "task"); put("a", route.taskId) }
            is WorkRoute.Doc -> { put("t", "doc"); put("a", route.docId) }
            is WorkRoute.File -> { put("t", "file"); put("a", route.fileId) }
            is WorkRoute.Thread -> { put("t", "thread"); put("a", route.threadId); route.channelId?.let { put("b", it) }; route.messageId?.let { put("message", it) } }
            is WorkRoute.Channel -> { put("t", "channel"); put("a", route.channelId); route.messageId?.let { put("m", it) } }
            is WorkRoute.Canvas -> { put("t", "canvas"); put("a", route.canvasId) }
            is WorkRoute.Board -> { put("t", "board"); put("a", route.canvasId); put("b", route.napletId) }
            is WorkRoute.ContextComponent -> { put("t", "context"); put("a", route.scopeId); put("b", route.componentId) }
            // Opening publisher HTML is an explicit act; it is not reopened by a restart.
            is WorkRoute.Search, is WorkRoute.HtmlArtefact -> { put("t", "none") }
        }
    }

    private fun route(o: JsonObject): WorkRoute? {
        fun s(key: String) = (o[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.takeIf { it.isNotEmpty() }
        val w = s("w") ?: return null
        val a = s("a"); val b = s("b")
        return when (s("t")) {
            "workspace-report" -> WorkRoute.WorkspaceReport(w)
            "daily-tracker" -> WorkRoute.DailyMetrics(w)
            "screening-room" -> WorkRoute.ScreeningRoom(w)
            "personal-inbox" -> WorkRoute.PersonalInbox(w)
            "loops" -> {
                val routine = a?.takeIf { studio.otherstuff.ambulando.core.transport.isUUID(it) }?.lowercase()
                if (s("run") == null) WorkRoute.Loops(w, routine) else {
                    val fields = listOf("scope", "channel", "version", "run").map { field ->
                        s(field)?.takeIf { studio.otherstuff.ambulando.core.transport.isUUID(it) } ?: return null
                    }
                    WorkRoute.Loops(w, routine, studio.otherstuff.ambulando.core.routines.RoutineLink(
                        fields[0], fields[1], routine ?: return null, fields[2], fields[3]), s("action"))
                }
            }
            "goals" -> WorkRoute.Goals(w)
            "goal" -> a?.let { WorkRoute.Goal(w, it) }
            "chief-of-staff" -> WorkRoute.ChiefOfStaff(w)
            "personal-chief" -> WorkRoute.ChiefOfStaff(w, setup = true)
            "scope" -> a?.let { WorkRoute.Scope(w, it) }
            "task" -> a?.let { WorkRoute.Task(w, it) }
            "doc" -> a?.let { WorkRoute.Doc(w, it) }
            "file" -> a?.let { WorkRoute.File(w, it) }
            "thread" -> a?.let { WorkRoute.Thread(w, b, it, s("message")) }
            "channel" -> a?.let { WorkRoute.Channel(w, it, s("m")) }
            "canvas" -> a?.let { WorkRoute.Canvas(w, it) }
            "board" -> if (a != null && b != null) WorkRoute.Board(w, a, b) else null
            "context" -> if (a != null && b != null) WorkRoute.ContextComponent(w, a, b) else null
            else -> null
        }
    }
}
