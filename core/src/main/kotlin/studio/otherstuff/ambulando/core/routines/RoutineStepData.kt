package studio.otherstuff.ambulando.core.routines

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.string

/**
 * Confirmed cross-client contract constants for Routine agent step structured data:
 * - No new App Data manifest version (works on storage 6 & 7).
 * - Step config lives under `step.config_json.expected_data`.
 * - Durable step data endpoint: `POST /api/v5/workspaces/{ws}/apps/{app}/execution/step-data`.
 * - Agent CLI commands: `ambulando routines step-data set` / `get`.
 */
object RoutineStepDataContract {
    const val VERSION = 1
    const val CONFIG_EXPECTED_DATA = "expected_data"
    const val MODE_FIELDS = "fields"
    const val MODE_ADVANCED = "advanced"
    const val MAX_SCHEMA_DEPTH = 32
    const val MAX_STEP_DATA_BYTES = 512 * 1024

    val ALLOWED_JSON_SCHEMA_TYPES = setOf("object", "array", "string", "number", "integer", "boolean", "null")
    val ALLOWED_JSON_SCHEMA_KEYWORDS = setOf(
        "type",
        "required",
        "properties",
        "additionalProperties",
        "items",
        "minimum",
        "maximum",
        "minItems",
        "maxItems",
        "minLength",
        "maxLength",
        "enum",
    )

    const val CLI_SET_COMMAND = "ambulando routines step-data set --json-file <path> --json"

    fun cliGetCommand(stepKey: String): String = "ambulando routines step-data get --step $stepKey --json"
}

/**
 * Typed variable choices offered in the revision 2 Expected Data form.
 * Each maps deterministically to a JSON Schema subset property definition.
 */
enum class RoutineVariableType(val wireType: String, val label: String) {
    TEXT("text", "Text"),
    NUMBER("number", "Number"),
    PERCENTAGE("percentage", "Percentage"),
    LIST("list", "List"),
    ;

    fun jsonSchemaProperty(): JsonObject = when (this) {
        TEXT -> JsonObject(mapOf("type" to JsonPrimitive("string")))
        NUMBER -> JsonObject(mapOf("type" to JsonPrimitive("number")))
        PERCENTAGE -> JsonObject(
            linkedMapOf(
                "maximum" to JsonPrimitive(100),
                "minimum" to JsonPrimitive(0),
                "type" to JsonPrimitive("number"),
            ),
        )
        LIST -> JsonObject(
            linkedMapOf(
                "items" to JsonObject(mapOf("type" to JsonPrimitive("string"))),
                "type" to JsonPrimitive("array"),
            ),
        )
    }

    fun summaryLabel(): String = when (this) {
        TEXT -> "text"
        NUMBER -> "number"
        PERCENTAGE -> "percentage (0–100)"
        LIST -> "list"
    }

    companion object {
        fun fromWireType(raw: String?): RoutineVariableType? = when (raw) {
            "text" -> TEXT
            "number" -> NUMBER
            "percentage" -> PERCENTAGE
            "list" -> LIST
            else -> null
        }

        /** Recognizes an exact simple JSON Schema property produced by one of the four form types. */
        fun fromJsonSchemaProperty(schema: JsonObject): RoutineVariableType? {
            val type = schema.string("type") ?: return null
            val keys = schema.keys
            return when (type) {
                "string" -> if (keys == setOf("type")) TEXT else null
                "number" -> when (keys) {
                    setOf("type") -> NUMBER
                    setOf("type", "minimum", "maximum") -> {
                        val min = (schema["minimum"] as? JsonPrimitive)?.doubleOrNull
                        val max = (schema["maximum"] as? JsonPrimitive)?.doubleOrNull
                        if (min == 0.0 && max == 100.0) PERCENTAGE else null
                    }
                    else -> null
                }
                "array" -> {
                    if (keys != setOf("type", "items")) return null
                    val items = schema["items"] as? JsonObject ?: return null
                    if (items.keys == setOf("type") && items.string("type") == "string") LIST else null
                }
                else -> null
            }
        }
    }
}

/** One typed field entry in `expected_data.fields`. */
data class RoutineExpectedField(
    val key: String,
    val label: String? = null,
    val type: RoutineVariableType,
    val required: Boolean = true,
) {
    fun toJsonObject(): JsonObject {
        val map = linkedMapOf<String, JsonElement>()
        map["key"] = JsonPrimitive(key)
        label?.takeIf { it.isNotBlank() }?.let { map["label"] = JsonPrimitive(it) }
        map["required"] = JsonPrimitive(required)
        map["type"] = JsonPrimitive(type.wireType)
        return JsonObject(map)
    }
}

/**
 * Confirmed wire specification stored at `step.config_json.expected_data`:
 * `{ version: 1, mode: "fields"|"advanced", fields?: [...], schema?: <JSON Schema subset>, validate?: boolean, max_repair_attempts?: 0|1 }`.
 */
data class RoutineExpectedDataSpec(
    val version: Int = RoutineStepDataContract.VERSION,
    val mode: String = RoutineStepDataContract.MODE_FIELDS,
    val fields: List<RoutineExpectedField> = emptyList(),
    val schema: JsonObject,
    val validate: Boolean = false,
    val maxRepairAttempts: Int = if (validate) 1 else 0,
    val unknownFields: Map<String, JsonElement> = emptyMap(),
) {
    val isAdvanced: Boolean get() = mode == RoutineStepDataContract.MODE_ADVANCED

    fun toJsonObject(): JsonObject {
        val map = linkedMapOf<String, JsonElement>()
        map.putAll(unknownFields)
        if (fields.isNotEmpty()) {
            map["fields"] = JsonArray(fields.map { it.toJsonObject() })
        }
        map["max_repair_attempts"] = JsonPrimitive(maxRepairAttempts.coerceIn(0, 1))
        map["mode"] = JsonPrimitive(mode)
        map["schema"] = schema
        map["validate"] = JsonPrimitive(validate)
        map["version"] = JsonPrimitive(version)
        return JsonObject(map)
    }

    companion object {
        private val KNOWN_KEYS = setOf("version", "mode", "fields", "schema", "validate", "max_repair_attempts", "repair_attempts")

        fun fromJsonObject(obj: JsonObject): RoutineExpectedDataSpec? {
            val rawVersion = obj["version"]
            val version = if (rawVersion == null) {
                RoutineStepDataContract.VERSION
            } else {
                (rawVersion as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return null
            }
            if (version != RoutineStepDataContract.VERSION) return null
            val modeRaw = obj.string("mode")
            val fieldsArr = obj["fields"] as? JsonArray
            val parsedFields = fieldsArr?.mapNotNull { el ->
                val f = el as? JsonObject ?: return@mapNotNull null
                val key = f.string("key")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val type = RoutineVariableType.fromWireType(f.string("type")) ?: return@mapNotNull null
                val label = f.string("label")?.takeIf { it.isNotBlank() }
                val required = (f["required"] as? JsonPrimitive)?.booleanOrNull ?: true
                RoutineExpectedField(key = key, label = label, type = type, required = required)
            }.orEmpty()
            val rawSchema = obj["schema"] as? JsonObject
            val effectiveSchema = rawSchema ?: if (parsedFields.isNotEmpty()) {
                RoutineStepData.schemaFromFields(parsedFields)
            } else {
                return null
            }
            val mode = when (modeRaw) {
                RoutineStepDataContract.MODE_FIELDS, RoutineStepDataContract.MODE_ADVANCED -> modeRaw
                null -> if (parsedFields.isNotEmpty() && !RoutineStepData.hasNestedSchema(effectiveSchema)) {
                    RoutineStepDataContract.MODE_FIELDS
                } else {
                    RoutineStepDataContract.MODE_ADVANCED
                }
                else -> return null
            }
            val validate = (obj["validate"] as? JsonPrimitive)?.booleanOrNull ?: false
            val maxRepairAttempts = (obj["max_repair_attempts"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, 1)
                ?: (obj["repair_attempts"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, 1)
                ?: if (validate) 1 else 0
            val unknown = obj.entries.filter { it.key !in KNOWN_KEYS }.associateTo(LinkedHashMap()) { it.key to it.value }
            return RoutineExpectedDataSpec(
                version = version,
                mode = mode,
                fields = parsedFields,
                schema = effectiveSchema,
                validate = validate,
                maxRepairAttempts = maxRepairAttempts,
                unknownFields = unknown,
            )
        }
    }
}

/**
 * Editable variable row extracted from a [RoutineExpectedDataSpec].
 * When [type] is null, [propertySchema] holds a nested JSON Schema (such as an object or list of objects)
 * that is preserved verbatim across Form/Advanced view switches.
 */
data class RoutineExpectedVariable(
    val key: String,
    val label: String,
    val type: RoutineVariableType?,
    val propertySchema: JsonObject,
    val required: Boolean = true,
) {
    val isComplex: Boolean get() = type == null

    fun typeSummary(): String = type?.summaryLabel() ?: when (propertySchema.string("type")) {
        "array" -> {
            val itemType = (propertySchema["items"] as? JsonObject)?.string("type")
            if (itemType == "object") "list of objects" else "nested list"
        }
        "object" -> "nested object"
        "integer" -> "integer"
        "boolean" -> "boolean"
        "number" -> "constrained number"
        "string" -> if ("enum" in propertySchema) "choice" else "constrained text"
        else -> "json schema"
    }
}

data class RoutineUpstreamDataRead(
    val stepKey: String,
    val stepTitle: String,
    val varName: String,
    val cliCommand: String,
)

data class RoutinePromptConventionPreview(
    val routineLabel: String,
    val runLabel: String,
    val stepKey: String,
    val writeInstruction: String?,
    val cliSetCommand: String?,
    val expectedSummaryLines: List<String>,
    val generatedJson: String?,
    val upstreamDataReads: List<RoutineUpstreamDataRead>,
    val replyInstruction: String,
)

data class RoutineSavedVariable(
    val key: String,
    val label: String,
    val expectedType: RoutineVariableType?,
    val value: JsonElement,
    val summaryText: String,
    val isExpandable: Boolean,
)

data class RoutineStepDataSummary(
    val revision: Long,
    val attemptId: String?,
    val attemptNo: Int,
    val dataSha256: String?,
    val sizeBytes: Long?,
    val storedInNstack: Boolean,
)

data class RoutineStepValidationError(
    val path: String,
    val code: String,
    val message: String,
) {
    fun displayText(): String = when {
        path.isNotBlank() && message.isNotBlank() -> "$path: $message"
        message.isNotBlank() -> message
        path.isNotBlank() && code.isNotBlank() -> "$path ($code)"
        else -> code
    }
}

data class RoutineFetchedStepData(
    val stepKey: String,
    val dataJson: String,
    val revision: Long?,
    val attemptId: String?,
    val attemptNo: Int?,
    val dataSha256: String?,
    val sizeBytes: Long?,
)

sealed interface ExpectedDataSpecResult {
    data class Valid(val spec: RoutineExpectedDataSpec?) : ExpectedDataSpecResult
    data class Invalid(val message: String) : ExpectedDataSpecResult
}

object RoutineStepData {
    private val prettyJson = Json {
        prettyPrint = true
        prettyPrintIndent = "  "
    }

    fun normalizeKey(name: String): String =
        name.trim()
            .lowercase()
            .replace(Regex("\\s+"), "_")
            .replace(Regex("[^a-z0-9_]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')

    fun humanizeKey(key: String): String {
        val cleaned = key.replace('_', ' ').replace('-', ' ').trim()
        if (cleaned.isEmpty()) return key
        return cleaned.replaceFirstChar { it.uppercase() }
    }

    fun schemaFromFields(
        fields: List<RoutineExpectedField>,
        baseRootKeywords: Map<String, JsonElement> = emptyMap(),
    ): JsonObject {
        val properties = linkedMapOf<String, JsonElement>()
        val required = mutableListOf<JsonElement>()
        for (field in fields) {
            properties[field.key] = field.type.jsonSchemaProperty()
            if (field.required) required += JsonPrimitive(field.key)
        }
        val root = linkedMapOf<String, JsonElement>()
        baseRootKeywords.forEach { (k, v) ->
            if (k !in setOf("type", "properties", "required")) root[k] = v
        }
        root["properties"] = JsonObject(properties)
        if (required.isNotEmpty()) root["required"] = JsonArray(required)
        root["type"] = JsonPrimitive("object")
        return JsonObject(root)
    }

    fun extractVariables(spec: RoutineExpectedDataSpec?): List<RoutineExpectedVariable> {
        if (spec == null) return emptyList()
        val labelByKey = spec.fields.associate { it.key to it.label }
        val props = spec.schema["properties"] as? JsonObject ?: return emptyList()
        val requiredSet = (spec.schema["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?.toSet()
            ?: emptySet()
        return props.entries.mapNotNull { (key, value) ->
            val propObj = value as? JsonObject ?: return@mapNotNull null
            RoutineExpectedVariable(
                key = key,
                label = labelByKey[key]?.takeIf { it.isNotBlank() } ?: humanizeKey(key),
                type = RoutineVariableType.fromJsonSchemaProperty(propObj),
                propertySchema = propObj,
                required = key in requiredSet,
            )
        }
    }

    fun hasNestedSchema(schema: JsonObject?): Boolean {
        if (schema == null) return false
        val rootExtras = schema.keys - setOf("type", "properties", "required")
        if (rootExtras.isNotEmpty()) return true
        val props = schema["properties"] as? JsonObject ?: return true
        return props.values.any { el ->
            val obj = el as? JsonObject ?: return@any true
            RoutineVariableType.fromJsonSchemaProperty(obj) == null
        }
    }

    fun hasPercentageField(spec: RoutineExpectedDataSpec?): Boolean {
        if (spec == null) return false
        if (spec.fields.any { it.type == RoutineVariableType.PERCENTAGE }) return true
        fun walk(el: JsonElement): Boolean = when (el) {
            is JsonObject -> {
                if (RoutineVariableType.fromJsonSchemaProperty(el) == RoutineVariableType.PERCENTAGE) true
                else el.values.any(::walk)
            }
            is JsonArray -> el.any(::walk)
            is JsonPrimitive -> false
        }
        return walk(spec.schema)
    }

    /**
     * Rebuilds [RoutineExpectedDataSpec] from Form rows while preserving any nested/complex property schemas
     * and root JSON Schema keywords verbatim across view switches.
     */
    fun buildSpecFromVariables(
        variables: List<RoutineExpectedVariable>,
        previous: RoutineExpectedDataSpec? = null,
    ): ExpectedDataSpecResult {
        if (variables.isEmpty()) return ExpectedDataSpecResult.Valid(null)
        val properties = linkedMapOf<String, JsonElement>()
        val required = mutableListOf<JsonElement>()
        val simpleFields = mutableListOf<RoutineExpectedField>()
        var hasComplex = false

        for (variable in variables) {
            val normalized = if (variable.isComplex) variable.key.trim() else normalizeKey(variable.label.ifBlank { variable.key })
            if (normalized.isEmpty()) {
                return ExpectedDataSpecResult.Invalid("Give each variable a unique name.")
            }
            if (normalized in properties) {
                return ExpectedDataSpecResult.Invalid("Give each variable a unique name.")
            }
            val propSchema = variable.type?.jsonSchemaProperty() ?: variable.propertySchema
            properties[normalized] = propSchema
            if (variable.required) required += JsonPrimitive(normalized)
            if (variable.type != null) {
                simpleFields += RoutineExpectedField(
                    key = normalized,
                    label = variable.label.trim().takeIf { it.isNotBlank() },
                    type = variable.type,
                    required = variable.required,
                )
            } else {
                hasComplex = true
            }
        }

        val root = linkedMapOf<String, JsonElement>()
        previous?.schema?.entries?.forEach { (k, v) ->
            if (k !in setOf("type", "properties", "required")) root[k] = v
        }
        val hasRootExtras = root.isNotEmpty()
        root["properties"] = JsonObject(properties)
        if (required.isNotEmpty()) root["required"] = JsonArray(required)
        root["type"] = JsonPrimitive("object")
        val schema = JsonObject(root)

        val mode = if (hasComplex || hasRootExtras) {
            RoutineStepDataContract.MODE_ADVANCED
        } else {
            RoutineStepDataContract.MODE_FIELDS
        }
        val validate = previous?.validate ?: false
        val maxRepairAttempts = previous?.maxRepairAttempts ?: if (validate) 1 else 0
        return ExpectedDataSpecResult.Valid(
            RoutineExpectedDataSpec(
                version = RoutineStepDataContract.VERSION,
                mode = mode,
                fields = simpleFields,
                schema = schema,
                validate = validate,
                maxRepairAttempts = maxRepairAttempts,
                unknownFields = previous?.unknownFields.orEmpty(),
            ),
        )
    }

    /**
     * Parses Advanced mode JSON Schema into a validated [RoutineExpectedDataSpec] (`mode: "advanced"`),
     * preserving nested objects, lists of objects, and supported JSON Schema constraints losslessly.
     */
    fun parseAdvancedSchemaJson(
        raw: String,
        previous: RoutineExpectedDataSpec? = null,
    ): ExpectedDataSpecResult {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return ExpectedDataSpecResult.Valid(null)
        }
        val parsed = runCatching { TowerJson.parseToJsonElement(trimmed) }.getOrNull()
            ?: return ExpectedDataSpecResult.Invalid("Enter a valid JSON Schema object. Preview keeps the last valid structure.")
        val obj = parsed as? JsonObject
            ?: return ExpectedDataSpecResult.Invalid("Expected data schema must be a JSON object.")
        val errors = validateJsonSchemaSubset(obj, isRoot = true)
        if (errors.isNotEmpty()) {
            return ExpectedDataSpecResult.Invalid(errors.first())
        }
        val existingLabels = previous?.fields.orEmpty().associate { it.key to it.label }
        val props = obj["properties"] as? JsonObject
        val requiredSet = (obj["required"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            ?.toSet()
            ?: emptySet()
        val matchingSimpleFields = props?.entries.orEmpty().mapNotNull { (key, value) ->
            val propObj = value as? JsonObject ?: return@mapNotNull null
            val simpleType = RoutineVariableType.fromJsonSchemaProperty(propObj) ?: return@mapNotNull null
            RoutineExpectedField(
                key = key,
                label = existingLabels[key]?.takeIf { it.isNotBlank() } ?: humanizeKey(key),
                type = simpleType,
                required = key in requiredSet,
            )
        }
        val validate = previous?.validate ?: false
        val maxRepairAttempts = previous?.maxRepairAttempts ?: if (validate) 1 else 0
        return ExpectedDataSpecResult.Valid(
            RoutineExpectedDataSpec(
                version = RoutineStepDataContract.VERSION,
                mode = RoutineStepDataContract.MODE_ADVANCED,
                fields = matchingSimpleFields,
                schema = obj,
                validate = validate,
                maxRepairAttempts = maxRepairAttempts,
                unknownFields = previous?.unknownFields.orEmpty(),
            ),
        )
    }

    /**
     * Validates a schema against the confirmed JSON Schema subset:
     * types: object/array/string/number/integer/boolean/null
     * keywords: type/required/properties/additionalProperties/items/minimum/maximum/minItems/maxItems/minLength/maxLength/enum
     */
    fun validateJsonSchemaSubset(schema: JsonObject, isRoot: Boolean = true): List<String> {
        val errors = mutableListOf<String>()
        fun walk(node: JsonObject, path: String, depth: Int) {
            if (depth > RoutineStepDataContract.MAX_SCHEMA_DEPTH) {
                errors += "Schema at '$path' exceeds maximum depth (${RoutineStepDataContract.MAX_SCHEMA_DEPTH})."
                return
            }
            val unknown = node.keys - RoutineStepDataContract.ALLOWED_JSON_SCHEMA_KEYWORDS
            if (unknown.isNotEmpty()) {
                errors += "Unsupported JSON Schema keyword(s) at '${path.ifEmpty { "root" }}': ${unknown.sorted().joinToString(", ")}."
            }
            val typeEl = node["type"]
            val typeStr = (typeEl as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (typeEl != null && (typeStr == null || typeStr !in RoutineStepDataContract.ALLOWED_JSON_SCHEMA_TYPES)) {
                errors += "Unsupported schema type at '${path.ifEmpty { "root" }}'."
            }
            if (depth == 0 && isRoot) {
                if (typeStr != "object") {
                    errors += "Top-level expected data schema must have \"type\": \"object\"."
                }
                val props = node["properties"] as? JsonObject
                if (props == null || props.isEmpty()) {
                    errors += "Top-level expected data schema must define at least one property under \"properties\"."
                }
            }
            node["properties"]?.let { rawProps ->
                val propsObj = rawProps as? JsonObject
                if (propsObj == null) {
                    errors += "\"properties\" at '${path.ifEmpty { "root" }}' must be a JSON object."
                } else {
                    for ((k, v) in propsObj) {
                        if (k.isBlank() || '\u0000' in k || k.length > 128) {
                            errors += "Invalid property name '$k'."
                        } else if (v !is JsonObject) {
                            errors += "Property '$k' schema must be a JSON object."
                        } else {
                            walk(v, if (path.isEmpty()) k else "$path.$k", depth + 1)
                        }
                    }
                }
            }
            node["required"]?.let { rawReq ->
                val reqArr = rawReq as? JsonArray
                if (reqArr == null || reqArr.any { (it as? JsonPrimitive)?.isString != true }) {
                    errors += "\"required\" at '${path.ifEmpty { "root" }}' must be an array of property names."
                }
            }
            node["additionalProperties"]?.let { rawAdd ->
                val ok = (rawAdd as? JsonPrimitive)?.booleanOrNull != null || rawAdd is JsonObject
                if (!ok) {
                    errors += "\"additionalProperties\" at '${path.ifEmpty { "root" }}' must be a boolean or schema object."
                } else if (rawAdd is JsonObject) {
                    walk(rawAdd, if (path.isEmpty()) "*" else "$path.*", depth + 1)
                }
            }
            node["items"]?.let { rawItems ->
                val itemsObj = rawItems as? JsonObject
                if (itemsObj == null) {
                    errors += "\"items\" at '${path.ifEmpty { "root" }}' must be a JSON Schema object."
                } else {
                    walk(itemsObj, if (path.isEmpty()) "[]" else "$path[]", depth + 1)
                }
            }
            listOf("minimum", "maximum").forEach { kw ->
                node[kw]?.let { rawNum ->
                    val num = (rawNum as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
                    if (num == null || !num.isFinite()) {
                        errors += "\"$kw\" at '${path.ifEmpty { "root" }}' must be a finite number."
                    }
                }
            }
            val minNum = (node["minimum"] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
            val maxNum = (node["maximum"] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
            if (minNum != null && maxNum != null && minNum > maxNum) {
                errors += "\"minimum\" cannot exceed \"maximum\" at '${path.ifEmpty { "root" }}'."
            }
            listOf("minItems", "maxItems", "minLength", "maxLength").forEach { kw ->
                node[kw]?.let { rawInt ->
                    val v = (rawInt as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
                    if (v == null || v < 0L) {
                        errors += "\"$kw\" at '${path.ifEmpty { "root" }}' must be a non-negative integer."
                    }
                }
            }
            node["enum"]?.let { rawEnum ->
                val arr = rawEnum as? JsonArray
                if (arr == null || arr.isEmpty()) {
                    errors += "\"enum\" at '${path.ifEmpty { "root" }}' must be a non-empty array."
                }
            }
        }
        walk(schema, "", 0)
        return errors
    }

    fun validateSpec(spec: RoutineExpectedDataSpec): List<String> {
        val errors = mutableListOf<String>()
        if (spec.version != RoutineStepDataContract.VERSION) {
            errors += "Unsupported expected data version '${spec.version}'."
        }
        if (spec.mode !in setOf(RoutineStepDataContract.MODE_FIELDS, RoutineStepDataContract.MODE_ADVANCED)) {
            errors += "Unsupported expected data mode '${spec.mode}'."
        }
        if (spec.maxRepairAttempts !in 0..1) {
            errors += "max_repair_attempts must be 0 or 1."
        }
        if (spec.mode == RoutineStepDataContract.MODE_FIELDS && spec.fields.isEmpty()) {
            errors += "Expected data must define at least one variable."
        }
        val seenKeys = hashSetOf<String>()
        for (field in spec.fields) {
            if (field.key.isBlank() || !seenKeys.add(field.key)) {
                errors += "Duplicate or blank variable key '${field.key}'."
            }
        }
        errors += validateJsonSchemaSubset(spec.schema, isRoot = true)
        return errors
    }

    fun prettyPrint(element: JsonElement): String =
        prettyJson.encodeToString(JsonElement.serializer(), element)

    fun prettyPrintJsonString(raw: String): String? =
        runCatching { prettyPrint(TowerJson.parseToJsonElement(raw)) }.getOrNull()

    /**
     * Builds the read-only convention preview shown in the Step editor using Ambulando CLI wording.
     */
    fun buildPromptConventionPreview(
        draft: RoutineDraft,
        step: RoutineStepDraft,
        stepByKey: Map<String, RoutineStepDraft> = draft.steps.associateBy { it.key },
    ): RoutinePromptConventionPreview {
        val routineSlug = draft.name.takeIf { it.isNotBlank() }?.let { name ->
            name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { name.trim() }
        } ?: draft.base?.routineId?.take(8) ?: "current-routine"
        val spec = step.expectedData
        val variables = extractVariables(spec)
        val hasPercentage = hasPercentageField(spec)
        val writeInstruction = spec?.let {
            buildString {
                append("Use the Ambulando CLI to save the requested values to this step’s result.data. Use the listed types.")
                if (hasPercentage) append(" Give percentages as numbers from 0 to 100.")
            }
        }
        val upstreamReads = step.inputs.entries.mapNotNull { (varName, ref) ->
            val parts = ref.split('.')
            if (parts.size == 2 && parts[1] == "data" && parts[0] != "input") {
                val upKey = parts[0]
                RoutineUpstreamDataRead(
                    stepKey = upKey,
                    stepTitle = stepByKey[upKey]?.title?.ifBlank { upKey } ?: upKey,
                    varName = varName,
                    cliCommand = RoutineStepDataContract.cliGetCommand(upKey),
                )
            } else {
                null
            }
        }
        return RoutinePromptConventionPreview(
            routineLabel = routineSlug,
            runLabel = "assigned at runtime",
            stepKey = step.key,
            writeInstruction = writeInstruction,
            cliSetCommand = spec?.let { RoutineStepDataContract.CLI_SET_COMMAND },
            expectedSummaryLines = variables.map { "${it.label} (${it.key}) — ${it.typeSummary()}" },
            generatedJson = spec?.let { prettyPrint(it.schema) },
            upstreamDataReads = upstreamReads,
            replyInstruction = if (spec != null) {
                "Confirm the write succeeded, then reply normally."
            } else {
                "Respond normally when your work is complete."
            },
        )
    }

    /**
     * Validates an actual saved step-data JSON payload against the confirmed JSON Schema subset.
     */
    fun validateSavedData(spec: RoutineExpectedDataSpec, actual: JsonElement?): List<RoutineStepValidationError> {
        if (actual == null) {
            return listOf(RoutineStepValidationError("", "missing_data", "Saved data is missing."))
        }
        val errors = mutableListOf<RoutineStepValidationError>()
        validateNodeAgainstSchema(spec.schema, actual, "", errors)
        return errors
    }

    private fun validateNodeAgainstSchema(
        schema: JsonObject,
        actual: JsonElement,
        path: String,
        errors: MutableList<RoutineStepValidationError>,
    ) {
        val type = schema.string("type")
        if (type != null) {
            val typeOk = when (type) {
                "object" -> actual is JsonObject
                "array" -> actual is JsonArray
                "string" -> actual is JsonPrimitive && actual.isString
                "number" -> actual is JsonPrimitive && !actual.isString && actual.doubleOrNull?.isFinite() == true
                "integer" -> actual is JsonPrimitive && !actual.isString && actual.longOrNull != null
                "boolean" -> actual is JsonPrimitive && !actual.isString && actual.booleanOrNull != null
                "null" -> actual is JsonNull
                else -> false
            }
            if (!typeOk) {
                errors += RoutineStepValidationError(path, "type_mismatch", "Expected $type.")
                return
            }
        }

        (schema["enum"] as? JsonArray)?.let { allowed ->
            if (actual !in allowed) {
                errors += RoutineStepValidationError(path, "enum_mismatch", "Value is not one of the allowed options.")
            }
        }

        when (actual) {
            is JsonPrimitive -> {
                if (actual.isString) {
                    val len = actual.content.length.toLong()
                    (schema["minLength"] as? JsonPrimitive)?.longOrNull?.let { min ->
                        if (len < min) errors += RoutineStepValidationError(path, "min_length", "Must be at least $min characters.")
                    }
                    (schema["maxLength"] as? JsonPrimitive)?.longOrNull?.let { max ->
                        if (len > max) errors += RoutineStepValidationError(path, "max_length", "Must be at most $max characters.")
                    }
                } else {
                    val num = actual.doubleOrNull
                    if (num != null && num.isFinite()) {
                        (schema["minimum"] as? JsonPrimitive)?.doubleOrNull?.let { min ->
                            if (num < min) errors += RoutineStepValidationError(path, "minimum", "Must be at least $min.")
                        }
                        (schema["maximum"] as? JsonPrimitive)?.doubleOrNull?.let { max ->
                            if (num > max) errors += RoutineStepValidationError(path, "maximum", "Must be at most $max.")
                        }
                    }
                }
            }
            is JsonArray -> {
                (schema["minItems"] as? JsonPrimitive)?.longOrNull?.let { min ->
                    if (actual.size < min) errors += RoutineStepValidationError(path, "min_items", "Must contain at least $min item(s).")
                }
                (schema["maxItems"] as? JsonPrimitive)?.longOrNull?.let { max ->
                    if (actual.size > max) errors += RoutineStepValidationError(path, "max_items", "Must contain at most $max item(s).")
                }
                val itemSchema = schema["items"] as? JsonObject
                if (itemSchema != null) {
                    actual.forEachIndexed { idx, item ->
                        val itemPath = if (path.isEmpty()) "[$idx]" else "$path[$idx]"
                        validateNodeAgainstSchema(itemSchema, item, itemPath, errors)
                    }
                }
            }
            is JsonObject -> {
                val props = schema["properties"] as? JsonObject ?: JsonObject(emptyMap())
                val required = (schema["required"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
                    .orEmpty()
                for (reqKey in required) {
                    val childPath = if (path.isEmpty()) reqKey else "$path.$reqKey"
                    val v = actual[reqKey]
                    if (v == null || v is JsonNull) {
                        val propType = (props[reqKey] as? JsonObject)?.string("type")
                        if (propType != "null") {
                            errors += RoutineStepValidationError(childPath, "required", "Missing required variable '$reqKey'.")
                        }
                    }
                }
                for ((k, v) in actual) {
                    val childPath = if (path.isEmpty()) k else "$path.$k"
                    val propSchema = props[k] as? JsonObject
                    if (propSchema != null) {
                        validateNodeAgainstSchema(propSchema, v, childPath, errors)
                    } else {
                        val add = schema["additionalProperties"]
                        when {
                            (add as? JsonPrimitive)?.booleanOrNull == false ->
                                errors += RoutineStepValidationError(childPath, "additional_property", "Unexpected variable '$k'.")
                            add is JsonObject ->
                                validateNodeAgainstSchema(add, v, childPath, errors)
                        }
                    }
                }
            }
        }
    }

    /**
     * Parses saved step `dataJson` into expandable display variables for Runs,
     * applying display labels and percentage formatting from [expectedSpec] when available.
     */
    fun parseSavedVariables(dataJson: String?, expectedSpec: RoutineExpectedDataSpec? = null): List<RoutineSavedVariable>? {
        if (dataJson.isNullOrBlank()) return null
        val obj = runCatching { TowerJson.parseToJsonElement(dataJson) as? JsonObject }.getOrNull() ?: return null
        val expectedVars = extractVariables(expectedSpec).associateBy { it.key }
        return obj.entries.map { (key, value) ->
            val expected = expectedVars[key]
            val expectedType = expected?.type
            RoutineSavedVariable(
                key = key,
                label = expected?.label ?: humanizeKey(key),
                expectedType = expectedType,
                value = value,
                summaryText = formatValueSummary(value, expectedType),
                isExpandable = value is JsonArray || value is JsonObject,
            )
        }
    }

    fun formatValueSummary(value: JsonElement, expectedType: RoutineVariableType? = null): String = when (value) {
        is JsonNull -> "null"
        is JsonArray -> "${value.size} item${if (value.size == 1) "" else "s"}"
        is JsonObject -> "${value.size} field${if (value.size == 1) "" else "s"}"
        is JsonPrimitive -> {
            if (value.isString) {
                value.content
            } else if (expectedType == RoutineVariableType.PERCENTAGE) {
                val num = value.doubleOrNull
                if (num != null && num.isFinite()) {
                    val formatted = if (num == num.toLong().toDouble()) num.toLong().toString() else value.content
                    "$formatted%"
                } else {
                    value.content
                }
            } else {
                value.content
            }
        }
    }
}
