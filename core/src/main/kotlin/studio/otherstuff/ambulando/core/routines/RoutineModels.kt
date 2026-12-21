package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.ZoneId

object RoutineStepKind {
    const val AGENT = "agent"
    const val FUNCTION = "function"
    const val TRIGGER_ROUTINE = "trigger_routine"

    /** Action steps the engine runs from `config_json.action`; the Android builder preserves them read-only. */
    val ACTIONS = setOf("document", "html_artefact", "napplet", "file_data", TRIGGER_ROUTINE)

    /** Exactly the step kinds the Mac engine, Mac Core and CLI accept; anything else fails closed. */
    val SUPPORTED = setOf(AGENT, FUNCTION) + ACTIONS
}

object RoutineTriggerKind {
    const val MANUAL = "manual"
    const val SCHEDULE = "schedule"
    const val API = "api"
    const val NSTACK_EVENT = "nstack_event"
    const val ROUTINE = "routine"

    val SUPPORTED = setOf(MANUAL, SCHEDULE, API, NSTACK_EVENT, ROUTINE)
}

object RoutineMissedPolicy {
    const val CATCH_UP_ONCE = "catch_up_once"
    const val SKIP = "skip"
    const val CATCH_UP_ALL = "catch_up_all"

    val SUPPORTED = setOf(CATCH_UP_ONCE, SKIP, CATCH_UP_ALL)
}

data class RoutineSchedule(
    val hour: Int = 6,
    val minute: Int = 0,
    val timezone: String = defaultTimezone(),
    val weekdays: List<Int> = ALL_WEEKDAYS,
    val missed: String = RoutineMissedPolicy.CATCH_UP_ONCE,
    val runs: Int = 1,
    val unknownFields: Map<String, JsonElement> = emptyMap(),
) {
    fun toConfigJsonObject(): JsonObject {
        val out = linkedMapOf<String, JsonElement>()
        out.putAll(unknownFields)
        out["hour"] = JsonPrimitive(hour)
        out["minute"] = JsonPrimitive(minute)
        out["missed"] = JsonPrimitive(missed)
        out["runs"] = JsonPrimitive(runs)
        out["timezone"] = JsonPrimitive(timezone)
        out["weekdays"] = JsonArray(weekdays.map { JsonPrimitive(it) })
        return JsonObject(out)
    }

    fun formattedTime(): String {
        val h12 = if (hour % 12 == 0) 12 else hour % 12
        val suffix = if (hour < 12) "am" else "pm"
        return "%d:%02d %s".format(h12, minute, suffix)
    }

    fun formatted24Hour(): String = "%02d:%02d".format(hour, minute)

    fun summaryLabel(): String {
        val dayText = if (weekdays.sorted() == ALL_WEEKDAYS) {
            "Every day"
        } else {
            val names = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
            weekdays.sorted().mapNotNull { names.getOrNull(it - 1) }.joinToString(", ")
        }
        return "$dayText at ${formattedTime()} · $timezone"
    }

    companion object {
        val ALL_WEEKDAYS = listOf(1, 2, 3, 4, 5, 6, 7)

        fun defaultTimezone(): String = runCatching { ZoneId.systemDefault().id }.getOrDefault("UTC")
    }
}

data class RoutineTriggerDraft(
    val triggerKey: String,
    val kind: String,
    val configJson: String = "{}",
)

data class RoutineStepDraft(
    val key: String,
    val title: String,
    val kind: String = RoutineStepKind.AGENT,
    val agentNpub: String = "",
    val prompt: String = "",
    val dependencies: List<String> = emptyList(),
    val inputs: Map<String, String> = emptyMap(),
    val permissions: List<String> = emptyList(),
    val functionSource: String = "",
    /** Optional expected structured output contract saved by the agent via Ambulando CLI (`step.config_json.expected_data`). */
    val expectedData: RoutineExpectedDataSpec? = null,
    /** Any extra keys from `step.config_json` preserved verbatim on round-trip edits. */
    val unknownConfigFields: Map<String, JsonElement> = emptyMap(),
) {
    val isAgent: Boolean get() = kind == RoutineStepKind.AGENT
    val isFunction: Boolean get() = kind == RoutineStepKind.FUNCTION
    val isSupportedKind: Boolean get() = kind in RoutineStepKind.SUPPORTED
}

data class RoutineDraftBase(
    val routineId: String,
    val versionId: String,
    val versionNo: Int,
    val routineRowVersion: Long? = null,
    val originalChannel: String? = null,
)

data class RoutineDraft(
    val base: RoutineDraftBase? = null,
    val channelId: String = "",
    val name: String = "",
    val summary: String = "",
    val deviceId: String = "",
    val inputs: List<String> = emptyList(),
    val outputs: Map<String, String> = emptyMap(),
    val steps: List<RoutineStepDraft> = emptyList(),
    val schedule: RoutineSchedule? = RoutineSchedule(),
    /** Non-manual, non-schedule triggers (e.g. `api`, `nstack_event`, `routine`) preserved verbatim. */
    val extraTriggers: List<RoutineTriggerDraft> = emptyList(),
    /** Unknown keys of the manual trigger's `config_json`, preserved verbatim. */
    val manualTriggerConfig: Map<String, JsonElement> = emptyMap(),
    /** Run limit and missed policy kept when no schedule trigger is present (otherwise the schedule's values win). */
    val maxConcurrentRuns: Int = 1,
    val missedSchedule: String = RoutineMissedPolicy.CATCH_UP_ONCE,
) {
    val effectiveRuns: Int get() = schedule?.runs ?: maxConcurrentRuns
    val effectiveMissed: String get() = schedule?.missed ?: missedSchedule

    val preservedAdvancedFieldCount: Int
        get() = steps.sumOf { it.unknownConfigFields.size } +
            (schedule?.unknownFields?.size ?: 0) +
            extraTriggers.size +
            manualTriggerConfig.size +
            inputs.size +
            outputs.size
}

data class RoutineValidationIssue(
    val code: String,
    val message: String,
    val stepKey: String? = null,
)

data class RoutineFlowWave(
    val index: Int,
    val steps: List<RoutineStepDraft>,
)

data class RoutineResolvedInput(
    val varName: String,
    val reference: String,
    val sourceStepKey: String?,
    val sourceStepTitle: String?,
    val sourceAgentLabel: String?,
    val field: String,
    val friendlyLabel: String,
)

data class RoutineStepPreview(
    val step: RoutineStepDraft,
    val displayNumber: String,
    val waveIndex: Int,
    val isParallel: Boolean,
    val isJoin: Boolean,
    val agentLabel: String,
    val resolvedInputs: List<RoutineResolvedInput>,
    val effectivePromptPreview: String,
    val sampleReply: String,
    val promptConvention: RoutinePromptConventionPreview? = null,
)

data class ValidatedRoutinePlan(
    val draft: RoutineDraft,
    val topologicalOrder: List<RoutineStepDraft>,
    val waves: List<RoutineFlowWave>,
    val permissions: List<String>,
    val hasBranches: Boolean,
    val hasJoins: Boolean,
)

sealed interface RoutinePlanResult {
    data class Valid(val plan: ValidatedRoutinePlan) : RoutinePlanResult
    data class Invalid(val issues: List<RoutineValidationIssue>) : RoutinePlanResult
}

/** The native Routine reference shared by Mac, Android and the agent CLI: `@[Name](mention:routine:<routine-uuid>)`. */
object RoutineReference {
    private val pattern = Regex("^@\\[[^\\]]+\\]\\(mention:routine:([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\\)$")

    fun token(name: String, routineId: String): String =
        studio.otherstuff.ambulando.core.chat.Mention(studio.otherstuff.ambulando.core.chat.MentionType.ROUTINE, routineId, name).token

    /** The lowercase routine id of an exact reference token, or null for anything else. */
    fun parse(token: String): String? = pattern.matchEntire(token.trim())?.groupValues?.get(1)
}
