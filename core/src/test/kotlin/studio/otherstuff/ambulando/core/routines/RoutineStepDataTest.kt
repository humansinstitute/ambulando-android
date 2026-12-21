package studio.otherstuff.ambulando.core.routines

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import studio.otherstuff.ambulando.core.appdata.RoutinesSchema
import studio.otherstuff.ambulando.core.nostr.EventSigner
import studio.otherstuff.ambulando.core.nostr.NostrKeys
import studio.otherstuff.ambulando.core.store.LocalStore
import studio.otherstuff.ambulando.core.support.TestKeys
import studio.otherstuff.ambulando.core.transport.HttpRequest
import studio.otherstuff.ambulando.core.transport.HttpResponse
import studio.otherstuff.ambulando.core.transport.HttpTransport
import studio.otherstuff.ambulando.core.transport.TowerClient
import studio.otherstuff.ambulando.core.transport.TowerJson
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.string
import java.io.File
import java.nio.file.Files

class RoutineStepDataTest {
    private val agentA = "npub10xlxvlhemja6c4dqv22uapctqupfhlxm9h8z3k2e72q4k9hcz7vqpkge6d"
    private val agentB = "npub1ccz8l9zpa47k6vz9gphftsrumpw80rjt3nhnefat4symjhrsnmjs38mnyd"
    private val workspaceId = "0f000000-0000-4000-8000-000000000001"
    private val channelId = "00000000-0000-4000-8000-000000000001"
    private val deviceId = "00000000-0000-4000-8000-000000000002"
    private val routineId = "11111111-1111-4111-8111-111111111111"
    private val versionId = "22222222-2222-4222-8222-222222222222"
    private val occurrenceId = "99999999-9999-4999-8999-999999999999"

    @Test
    fun typedVariablesBuildConfirmedContractSpecAndRoundTripThroughCodecAndStore(): Unit = runBlocking {
        val variables = listOf(
            RoutineExpectedVariable("ideas", "Ideas", RoutineVariableType.LIST, RoutineVariableType.LIST.jsonSchemaProperty()),
            RoutineExpectedVariable("recommendation", "Recommendation", RoutineVariableType.TEXT, RoutineVariableType.TEXT.jsonSchemaProperty()),
            RoutineExpectedVariable("confidence", "Confidence", RoutineVariableType.PERCENTAGE, RoutineVariableType.PERCENTAGE.jsonSchemaProperty()),
            RoutineExpectedVariable("episode_count", "Episode count", RoutineVariableType.NUMBER, RoutineVariableType.NUMBER.jsonSchemaProperty()),
        )
        val built = RoutineStepData.buildSpecFromVariables(variables) as ExpectedDataSpecResult.Valid
        val spec = built.spec!!.copy(validate = true, maxRepairAttempts = 1)
        assertEquals(1, spec.version)
        assertEquals(RoutineStepDataContract.MODE_FIELDS, spec.mode)
        assertFalse(RoutineStepData.hasNestedSchema(spec.schema))
        assertTrue(RoutineStepData.hasPercentageField(spec))

        // Verify exact confirmed wire format inside step.config_json.expected_data: version = 1 and max_repair_attempts (NOT repair_attempts).
        val wire = spec.toJsonObject()
        assertEquals(JsonPrimitive(1), wire["version"])
        assertEquals("fields", wire.string("mode"))
        assertEquals(true, (wire["validate"] as JsonPrimitive).booleanOrNull)
        assertEquals(JsonPrimitive(1), wire["max_repair_attempts"])
        assertFalse("repair_attempts" in wire)
        assertEquals(4, wire["fields"]!!.jsonArray.size)
        val props = wire["schema"]!!.jsonObject["properties"]!!.jsonObject
        assertEquals(JsonPrimitive("string"), props["recommendation"]!!.jsonObject["type"])
        assertEquals(JsonPrimitive(0), props["confidence"]!!.jsonObject["minimum"])
        assertEquals(JsonPrimitive(100), props["confidence"]!!.jsonObject["maximum"])
        assertEquals(JsonPrimitive("array"), props["ideas"]!!.jsonObject["type"])

        // Legacy alias `repair_attempts` is accepted on read and normalized to `max_repair_attempts` on write.
        val legacyWire = JsonObject(wire - "max_repair_attempts" - "version" + ("repair_attempts" to JsonPrimitive(1)))
        val fromLegacy = RoutineExpectedDataSpec.fromJsonObject(legacyWire)!!
        assertEquals(1, fromLegacy.version)
        assertEquals(1, fromLegacy.maxRepairAttempts)
        assertEquals(JsonPrimitive(1), fromLegacy.toJsonObject()["max_repair_attempts"])
        assertEquals(JsonPrimitive(1), fromLegacy.toJsonObject()["version"])
        assertFalse("repair_attempts" in fromLegacy.toJsonObject())

        val step1 = RoutineStepDraft(
            key = "find_ideas",
            title = "Find ideas",
            kind = RoutineStepKind.AGENT,
            agentNpub = agentA,
            prompt = "Pitch two podcast episodes about Perth after dark.",
            expectedData = spec,
        )
        val baseDraft = RoutineDraft(
            channelId = channelId,
            name = "Podcast ideas",
            summary = "Extract and rank podcast ideas",
            deviceId = deviceId,
            steps = listOf(step1),
            schedule = null,
        )
        val withConsumer = RoutineValidator.bindSavedData(
            RoutineValidator.addAgentStep(baseDraft, agentB, upstreamStepKey = "find_ideas").let { d ->
                d.copy(steps = d.steps.map { s ->
                    if (s.key == "step_2") s.copy(title = "Draft outline", prompt = "Rank the ideas and outline the best one.") else s
                })
            },
            targetStepKey = "step_2",
            upstreamStepKey = "find_ideas",
            preferredVarName = "ideas_data",
        )

        val edition = RoutineCodec.encodeEditionPayload(withConsumer, routineId, versionId, 1)
        val digest = RoutineCodec.definitionSha256(edition)
        val decoded = RoutineCodec.decodeEditionPayload(edition, channelId, expectedDigest = digest)
        val decodedStep1 = decoded.steps.first { it.key == "find_ideas" }
        assertEquals(spec, decodedStep1.expectedData)
        assertTrue(decodedStep1.unknownConfigFields.isEmpty())
        assertEquals(edition, RoutineCodec.encodeEditionPayload(decoded, routineId, versionId, 1))

        val dbFile = File(Files.createTempDirectory("routine-step-data-store").toFile(), "p.sqlite").also { it.deleteOnExit() }
        val store = LocalStore(dbFile)
        try {
            RoutineStore.saveBuilderDraft(store, "conn", "ws-1", "npub1app", withConsumer)
            val restored = RoutineStore.loadBuilderDraft(store, "conn", "ws-1", "npub1app")
            assertNotNull(restored)
            assertEquals(spec, restored!!.steps.first().expectedData)
        } finally {
            store.close()
        }
    }

    @Test
    fun advancedNestedJsonSchemaSurvivesFormViewSwitchesLosslessly() {
        val rawAdvanced = """
            {
              "type": "object",
              "additionalProperties": false,
              "properties": {
                "ideas": {
                  "type": "array",
                  "minItems": 1,
                  "items": {
                    "type": "object",
                    "properties": {
                      "title": { "type": "string", "minLength": 1 },
                      "description": { "type": "string" },
                      "timestamp": { "type": "string" }
                    },
                    "required": ["title", "description"]
                  }
                },
                "meta": {
                  "type": "object",
                  "properties": {
                    "source": { "type": "string" },
                    "score": { "type": "number", "minimum": 0, "maximum": 100 }
                  },
                  "required": ["source"]
                },
                "recommendation": { "type": "string" },
                "confidence": { "type": "number", "minimum": 0, "maximum": 100 }
              },
              "required": ["ideas", "meta", "recommendation", "confidence"]
            }
        """.trimIndent()
        val parsed = RoutineStepData.parseAdvancedSchemaJson(rawAdvanced) as ExpectedDataSpecResult.Valid
        val spec = parsed.spec!!
        assertEquals(RoutineStepDataContract.MODE_ADVANCED, spec.mode)
        assertTrue(RoutineStepData.hasNestedSchema(spec.schema))

        val rows = RoutineStepData.extractVariables(spec)
        assertEquals(4, rows.size)
        val ideasRow = rows.first { it.key == "ideas" }
        assertTrue(ideasRow.isComplex)
        assertEquals("list of objects", ideasRow.typeSummary())
        val metaRow = rows.first { it.key == "meta" }
        assertTrue(metaRow.isComplex)
        assertEquals("nested object", metaRow.typeSummary())
        assertEquals(RoutineVariableType.TEXT, rows.first { it.key == "recommendation" }.type)
        assertEquals(RoutineVariableType.PERCENTAGE, rows.first { it.key == "confidence" }.type)

        // Switch to Form view, edit a simple variable and add a new simple variable.
        val editedRows = rows.map {
            if (it.key == "confidence") it.copy(type = RoutineVariableType.NUMBER, propertySchema = RoutineVariableType.NUMBER.jsonSchemaProperty()) else it
        } + RoutineExpectedVariable("episode_count", "Episode count", RoutineVariableType.NUMBER, RoutineVariableType.NUMBER.jsonSchemaProperty())

        val rebuilt = RoutineStepData.buildSpecFromVariables(editedRows, spec) as ExpectedDataSpecResult.Valid
        val nextSpec = rebuilt.spec!!
        assertEquals(RoutineStepDataContract.MODE_ADVANCED, nextSpec.mode)
        val origProps = spec.schema["properties"]!!.jsonObject
        val nextProps = nextSpec.schema["properties"]!!.jsonObject
        // Nested property schemas and root additionalProperties survive byte-for-byte.
        assertEquals(origProps["ideas"], nextProps["ideas"])
        assertEquals(origProps["meta"], nextProps["meta"])
        assertEquals(JsonPrimitive(false), nextSpec.schema["additionalProperties"])
        assertEquals(RoutineVariableType.NUMBER.jsonSchemaProperty(), nextProps["confidence"])
        assertEquals(RoutineVariableType.NUMBER.jsonSchemaProperty(), nextProps["episode_count"])
    }

    @Test
    fun invalidJsonSchemaSubsetAndAppleOnDeviceFailClosed() {
        assertTrue(RoutineStepData.parseAdvancedSchemaJson("[]") is ExpectedDataSpecResult.Invalid)
        assertTrue(RoutineStepData.parseAdvancedSchemaJson("{}") is ExpectedDataSpecResult.Invalid)
        assertTrue(RoutineStepData.parseAdvancedSchemaJson("{bad") is ExpectedDataSpecResult.Invalid)
        assertTrue(
            RoutineStepData.parseAdvancedSchemaJson("""{"type":"object","properties":{"a":{"type":"string","pattern":"^x"}}}""")
                is ExpectedDataSpecResult.Invalid,
        )

        val spec = (RoutineStepData.buildSpecFromVariables(
            listOf(RoutineExpectedVariable("ideas", "Ideas", RoutineVariableType.LIST, RoutineVariableType.LIST.jsonSchemaProperty())),
        ) as ExpectedDataSpecResult.Valid).spec!!
        val appleDraft = RoutineDraft(
            channelId = channelId,
            name = "Apple step",
            summary = "Invalid provider",
            deviceId = deviceId,
            schedule = null,
            steps = listOf(
                RoutineStepDraft(
                    key = "extract",
                    title = "Extract",
                    agentNpub = agentA,
                    prompt = "Extract",
                    expectedData = spec,
                    unknownConfigFields = mapOf("provider" to JsonPrimitive("apple_on_device")),
                ),
            ),
        )
        val result = RoutineValidator.validate(appleDraft) as RoutinePlanResult.Invalid
        assertTrue(result.issues.any { it.code == "expected_data_unsupported_provider" })
    }

    @Test
    fun promptPreviewUsesAmbulandoCliWordingAndNeverMentionsNstackCli() {
        val spec = (RoutineStepData.buildSpecFromVariables(
            listOf(
                RoutineExpectedVariable("ideas", "Ideas", RoutineVariableType.LIST, RoutineVariableType.LIST.jsonSchemaProperty()),
                RoutineExpectedVariable("recommendation", "Recommendation", RoutineVariableType.TEXT, RoutineVariableType.TEXT.jsonSchemaProperty()),
                RoutineExpectedVariable("confidence", "Confidence", RoutineVariableType.PERCENTAGE, RoutineVariableType.PERCENTAGE.jsonSchemaProperty()),
                RoutineExpectedVariable("episode_count", "Episode count", RoutineVariableType.NUMBER, RoutineVariableType.NUMBER.jsonSchemaProperty()),
            ),
        ) as ExpectedDataSpecResult.Valid).spec!!.copy(validate = true, maxRepairAttempts = 1)
        val draft = RoutineDraft(
            channelId = channelId,
            name = "Podcast ideas",
            summary = "Two-agent podcast flow",
            deviceId = deviceId,
            steps = listOf(
                RoutineStepDraft(
                    key = "find_ideas",
                    title = "Find ideas",
                    agentNpub = agentA,
                    prompt = "Pitch two podcast episodes.",
                    expectedData = spec,
                ),
                RoutineStepDraft(
                    key = "draft_outline",
                    title = "Draft outline",
                    agentNpub = agentB,
                    prompt = "Outline the best idea.",
                    dependencies = listOf("find_ideas"),
                    inputs = mapOf("ideas_data" to "find_ideas.data"),
                ),
            ),
            schedule = null,
        )

        val previews = RoutineValidator.buildPreview(draft, mapOf(agentA to "Rick", agentB to "Producer"))
        val p1 = previews.first { it.step.key == "find_ideas" }.promptConvention!!
        assertEquals("podcast-ideas", p1.routineLabel)
        assertEquals("find_ideas", p1.stepKey)
        val writeInstr = p1.writeInstruction!!
        assertTrue(writeInstr.contains("Ambulando CLI"))
        assertFalse(writeInstr.contains("NStack CLI", ignoreCase = true))
        assertTrue(writeInstr.contains("0 to 100"))
        assertTrue(p1.cliSetCommand!!.startsWith("ambulando routines step-data set"))
        assertEquals(4, p1.expectedSummaryLines.size)
        assertTrue(p1.generatedJson!!.contains("\"properties\""))

        val p2 = previews.first { it.step.key == "draft_outline" }.promptConvention!!
        assertNull(p2.writeInstruction)
        assertEquals(1, p2.upstreamDataReads.size)
        assertEquals("ambulando routines step-data get --step find_ideas --json", p2.upstreamDataReads.single().cliCommand)
        val inputPreview = previews.first { it.step.key == "draft_outline" }.resolvedInputs.single()
        assertTrue(inputPreview.friendlyLabel.contains("Saved data"))
    }

    @Test
    fun optionalValidationChecksJsonSchemaSubsetConstraints() {
        val spec = (RoutineStepData.parseAdvancedSchemaJson(
            """{
              "type": "object",
              "additionalProperties": false,
              "properties": {
                "ideas": {
                  "type": "array",
                  "minItems": 1,
                  "items": {
                    "type": "object",
                    "properties": {
                      "title": {"type": "string", "minLength": 2},
                      "score": {"type": "number", "minimum": 0, "maximum": 100}
                    },
                    "required": ["title", "score"]
                  }
                },
                "recommendation": {"type": "string"},
                "episode_count": {"type": "integer", "minimum": 1}
              },
              "required": ["ideas", "recommendation", "episode_count"]
            }""",
        ) as ExpectedDataSpecResult.Valid).spec!!

        val validPayload = TowerJson.parseToJsonElement(
            """{"ideas":[{"title":"Last Train","score":85}],"recommendation":"Last Train","episode_count":2}""",
        )
        assertTrue(RoutineStepData.validateSavedData(spec, validPayload).isEmpty())

        val invalidPayload = TowerJson.parseToJsonElement(
            """{"ideas":[{"title":"X","score":150}],"episode_count":0,"extra":"nope"}""",
        )
        val errors = RoutineStepData.validateSavedData(spec, invalidPayload)
        assertTrue(errors.any { it.path == "ideas[0].title" && it.code == "min_length" })
        assertTrue(errors.any { it.path == "ideas[0].score" && it.code == "maximum" })
        assertTrue(errors.any { it.path == "recommendation" && it.code == "required" })
        assertTrue(errors.any { it.path == "episode_count" && it.code == "minimum" })
        assertTrue(errors.any { it.path == "extra" && it.code == "additional_property" })
    }

    @Test
    fun savedVariablesFormatPercentagesAndExpandableCollectionsForRuns() {
        val spec = (RoutineStepData.buildSpecFromVariables(
            listOf(
                RoutineExpectedVariable("ideas", "Ideas", RoutineVariableType.LIST, RoutineVariableType.LIST.jsonSchemaProperty()),
                RoutineExpectedVariable("recommendation", "Recommendation", RoutineVariableType.TEXT, RoutineVariableType.TEXT.jsonSchemaProperty()),
                RoutineExpectedVariable("confidence", "Confidence", RoutineVariableType.PERCENTAGE, RoutineVariableType.PERCENTAGE.jsonSchemaProperty()),
                RoutineExpectedVariable("episode_count", "Episode count", RoutineVariableType.NUMBER, RoutineVariableType.NUMBER.jsonSchemaProperty()),
            ),
        ) as ExpectedDataSpecResult.Valid).spec!!
        val savedJson = """{"ideas":["Last Train","Night Bakers"],"recommendation":"Last Train","confidence":85,"episode_count":2,"meta":{"city":"Perth"}}"""

        val vars = RoutineStepData.parseSavedVariables(savedJson, spec)!!
        assertEquals(5, vars.size)
        assertEquals("2 items", vars.first { it.key == "ideas" }.summaryText)
        assertTrue(vars.first { it.key == "ideas" }.isExpandable)
        assertEquals("85%", vars.first { it.key == "confidence" }.summaryText)
        assertEquals("Episode count", vars.first { it.key == "episode_count" }.label)
        assertEquals("1 field", vars.first { it.key == "meta" }.summaryText)
        assertTrue(vars.first { it.key == "meta" }.isExpandable)
    }

    @Test
    fun ledgerStepParsesConfirmedStepDataSummaryOmittedFlagValidationErrorsAndRepairFlag() {
        val app = "npub1app"
        val attemptId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val resultObj = JsonObject(
            mapOf(
                "state" to JsonPrimitive("succeeded"),
                "steps" to JsonObject(
                    mapOf(
                        "find_ideas" to JsonObject(
                            mapOf(
                                "data_omitted" to JsonPrimitive(true),
                                "repair_attempted" to JsonPrimitive(true),
                                "result" to JsonPrimitive("I'd record Last Train first."),
                                "state" to JsonPrimitive("succeeded"),
                                "step_data" to JsonObject(
                                    mapOf(
                                        "attempt_id" to JsonPrimitive(attemptId),
                                        "attempt_no" to JsonPrimitive(2),
                                        "data_sha256" to JsonPrimitive("a".repeat(64)),
                                        "revision" to JsonPrimitive(3),
                                        "size_bytes" to JsonPrimitive(72000),
                                        "stored_in_nstack" to JsonPrimitive(true),
                                    ),
                                ),
                                "validation_errors" to JsonArray(
                                    listOf(
                                        JsonObject(
                                            mapOf(
                                                "code" to JsonPrimitive("required"),
                                                "message" to JsonPrimitive("Missing confidence"),
                                                "path" to JsonPrimitive("confidence"),
                                            ),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val admission = JsonObject(
            mapOf(
                "app_npub" to JsonPrimitive(app),
                "channel_id" to JsonPrimitive(channelId),
                "decision_id" to JsonPrimitive("d4000000-0000-4000-8000-000000000004"),
                "kind" to JsonPrimitive("manual"),
                "occurrence_id" to JsonPrimitive(occurrenceId),
                "recorded_at" to JsonPrimitive("2026-12-21T05:00:00Z"),
                "subject_id" to JsonPrimitive(routineId),
                "version_id" to JsonPrimitive(versionId),
                "workspace_id" to JsonPrimitive(workspaceId),
            ),
        )
        val intent = JsonObject(
            mapOf(
                "action" to JsonPrimitive("complete"),
                "channel_id" to JsonPrimitive(channelId),
                "decision_id" to JsonPrimitive("d4000000-0000-4000-8000-000000000004"),
                "occurrence_id" to JsonPrimitive(occurrenceId),
                "result_sha256" to JsonPrimitive(RoutineCanonicalJson.sha256(resultObj)),
                "subject_id" to JsonPrimitive(routineId),
                "version_id" to JsonPrimitive(versionId),
            ),
        )
        val item = JsonObject(
            mapOf(
                "admission" to admission,
                "completion" to JsonPrimitive("88888888-8888-4888-8888-888888888888"),
                "intent" to intent,
                "result" to resultObj,
            ),
        )
        val parsed = parseLedgerHistoryItem(workspaceId, app, channelId, item)
        val step = parsed.steps.single()
        assertEquals(2, step.attempt)
        assertTrue(step.dataOmitted)
        assertTrue(step.repairAttempted)
        val meta = step.stepData!!
        assertEquals(3L, meta.revision)
        assertEquals(attemptId, meta.attemptId)
        assertEquals(72000L, meta.sizeBytes)
        assertTrue(meta.storedInNstack)
        assertEquals("confidence: Missing confidence", step.validationErrors.single().displayText())
    }

    @Test
    fun clientFetchStepDataPostsToConfirmedEndpointAndVerifiesDigest(): Unit = runBlocking {
        val signerNpub = TestKeys.syntheticNpub(0x33)
        val secret = TestKeys.SECRET_HEX.chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray()
        val signer = EventSigner { NostrKeys.sign(it, secret) }
        val payloadData = JsonObject(mapOf("ideas" to JsonArray(listOf(JsonPrimitive("Last Train")))))
        val expectedSha = RoutineCanonicalJson.sha256(payloadData)
        var capturedStepDataPath: String? = null
        var capturedBody: JsonObject? = null
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = request.url.substringAfter("https://tower.example")
                return when {
                    path.endsWith("/encryption/state") -> HttpResponse(
                        200,
                        """{"workspace_id":"$workspaceId","mode":"standard"}""".encodeToByteArray(),
                        emptyMap(),
                    )
                    path.endsWith("/capabilities") -> HttpResponse(
                        200,
                        JsonObject(
                            mapOf(
                                "contract" to JsonPrimitive("app-data-v5"),
                                "app_slug" to JsonPrimitive("ambulando"),
                                "ready" to JsonPrimitive(true),
                                "manifest_version" to JsonPrimitive(RoutinesSchema.VERSION.toString()),
                                "manifest_sha256" to JsonPrimitive(RoutinesSchema.SHA256),
                                "storage_manifest_version" to JsonPrimitive(RoutinesSchema.VERSION.toString()),
                                "storage_manifest_sha256" to JsonPrimitive(RoutinesSchema.SHA256),
                                "read_profile" to JsonObject(
                                    mapOf(
                                        "version" to JsonPrimitive(RoutinesSchema.VERSION.toString()),
                                        "verified" to JsonPrimitive(true),
                                    ),
                                ),
                                "tables" to JsonArray(
                                    RoutineLibrary.TABLE_NAMES.map { name ->
                                        JsonObject(
                                            mapOf(
                                                "name" to JsonPrimitive(name),
                                                "binding" to JsonObject(
                                                    mapOf(
                                                        "state" to JsonPrimitive("active"),
                                                        "verified" to JsonPrimitive(true),
                                                    ),
                                                ),
                                            ),
                                        )
                                    },
                                ),
                            ),
                        ).toString().encodeToByteArray(),
                        emptyMap(),
                    )
                    path.endsWith("/execution/step-data") -> {
                        capturedStepDataPath = path
                        capturedBody = TowerJson.parseToJsonElement(request.body!!.decodeToString()).jsonObject
                        val resp = JsonObject(
                            mapOf(
                                "step_data" to JsonObject(
                                    mapOf(
                                        "attempt_no" to JsonPrimitive(1),
                                        "channel_id" to JsonPrimitive(channelId),
                                        "data" to payloadData,
                                        "data_sha256" to JsonPrimitive(expectedSha),
                                        "occurrence_id" to JsonPrimitive(occurrenceId),
                                        "revision" to JsonPrimitive(2),
                                        "size_bytes" to JsonPrimitive(26),
                                        "step_key" to JsonPrimitive("find_ideas"),
                                        "subject_id" to JsonPrimitive(routineId),
                                    ),
                                ),
                            ),
                        )
                        HttpResponse(200, resp.toString().encodeToByteArray(), emptyMap())
                    }
                    else -> HttpResponse(404, "{}".encodeToByteArray(), emptyMap())
                }
            }
        }
        val client = RoutineClient(
            client = TowerClient(TowerOrigin("https://tower.example"), transport, signer),
            workspaceId = workspaceId,
            appNpub = agentA,
            signerNpub = signerNpub,
        )

        val fetched = client.fetchStepData(
            channelId = channelId,
            routineId = routineId,
            occurrenceId = occurrenceId,
            stepKey = "find_ideas",
            expectedSha256 = expectedSha,
        )
        assertTrue(capturedStepDataPath!!.endsWith("/execution/step-data"))
        val bodyObj = capturedBody!!
        assertEquals("read", bodyObj.string("action"))
        assertEquals("find_ideas", bodyObj.string("step_key"))
        assertEquals(2L, fetched.revision)
        assertEquals(expectedSha, fetched.dataSha256)
        assertEquals("""{"ideas":["Last Train"]}""", fetched.dataJson)

        // Wrong expected SHA-256 must fail closed.
        assertThrows(RoutineClientException::class.java) {
            runBlocking {
                client.fetchStepData(
                    channelId = channelId,
                    routineId = routineId,
                    occurrenceId = occurrenceId,
                    stepKey = "find_ideas",
                    expectedSha256 = "0".repeat(64),
                )
            }
        }
    }

    @Test
    fun clientFetchStepDataReadsLargeDurableNstackPayloadOver64KiBWithoutAttemptId(): Unit = runBlocking {
        val signerNpub = TestKeys.syntheticNpub(0x34)
        val secret = TestKeys.SECRET_HEX.chunked(2).map { h -> h.toInt(16).toByte() }.toByteArray()
        val signer = EventSigner { NostrKeys.sign(it, secret) }
        // Build a ~120 KiB durable step-data payload (well above the 64 KiB completion summary cap).
        val largeIdeas = JsonArray((1..120).map { idx ->
            JsonObject(
                mapOf(
                    "title" to JsonPrimitive("Perth After Dark Episode $idx"),
                    "notes" to JsonPrimitive("Story detail ".repeat(75) + "#$idx"),
                ),
            )
        })
        val largePayload = JsonObject(
            mapOf(
                "confidence" to JsonPrimitive(92),
                "episode_count" to JsonPrimitive(120),
                "ideas" to largeIdeas,
                "recommendation" to JsonPrimitive("Perth After Dark Episode 1"),
            ),
        )
        val canonical = RoutineCanonicalJson.encode(largePayload)
        val payloadBytes = canonical.encodeToByteArray().size
        assertTrue("Expected >64 KiB payload, got $payloadBytes", payloadBytes > 65_536)
        assertTrue("Expected <=512 KiB payload, got $payloadBytes", payloadBytes <= RoutineStepDataContract.MAX_STEP_DATA_BYTES)
        val expectedSha = RoutineCanonicalJson.sha256(largePayload)
        var capturedBody: JsonObject? = null
        var returnFound = true
        val transport = object : HttpTransport {
            override suspend fun send(request: HttpRequest): HttpResponse {
                val path = request.url.substringAfter("https://tower.example")
                return when {
                    path.endsWith("/encryption/state") -> HttpResponse(
                        200,
                        """{"workspace_id":"$workspaceId","mode":"standard"}""".encodeToByteArray(),
                        emptyMap(),
                    )
                    path.endsWith("/capabilities") -> HttpResponse(
                        200,
                        JsonObject(
                            mapOf(
                                "contract" to JsonPrimitive("app-data-v5"),
                                "app_slug" to JsonPrimitive("ambulando"),
                                "ready" to JsonPrimitive(true),
                                "manifest_version" to JsonPrimitive(RoutinesSchema.VERSION.toString()),
                                "manifest_sha256" to JsonPrimitive(RoutinesSchema.SHA256),
                                "storage_manifest_version" to JsonPrimitive(RoutinesSchema.VERSION.toString()),
                                "storage_manifest_sha256" to JsonPrimitive(RoutinesSchema.SHA256),
                                "read_profile" to JsonObject(
                                    mapOf(
                                        "version" to JsonPrimitive(RoutinesSchema.VERSION.toString()),
                                        "verified" to JsonPrimitive(true),
                                    ),
                                ),
                                "tables" to JsonArray(
                                    RoutineLibrary.TABLE_NAMES.map { name ->
                                        JsonObject(
                                            mapOf(
                                                "name" to JsonPrimitive(name),
                                                "binding" to JsonObject(
                                                    mapOf(
                                                        "state" to JsonPrimitive("active"),
                                                        "verified" to JsonPrimitive(true),
                                                    ),
                                                ),
                                            ),
                                        )
                                    },
                                ),
                            ),
                        ).toString().encodeToByteArray(),
                        emptyMap(),
                    )
                    path.endsWith("/execution/step-data") -> {
                        capturedBody = TowerJson.parseToJsonElement(request.body!!.decodeToString()).jsonObject
                        // Real NStack top-level response shape from execution-step-data.ts.
                        val resp = if (returnFound) {
                            JsonObject(
                                mapOf(
                                    "occurrence_id" to JsonPrimitive(occurrenceId),
                                    "step_key" to JsonPrimitive("find_ideas"),
                                    "found" to JsonPrimitive(true),
                                    "revision" to JsonPrimitive(4),
                                    "attempt_id" to JsonPrimitive("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"),
                                    "attempt_no" to JsonPrimitive(2),
                                    "attempt_state" to JsonPrimitive("succeeded"),
                                    "writer_npub" to JsonPrimitive(agentA),
                                    "data" to largePayload,
                                    "data_sha256" to JsonPrimitive(expectedSha),
                                    "size_bytes" to JsonPrimitive(payloadBytes),
                                    "recorded_at" to JsonPrimitive("2026-12-21T05:30:00Z"),
                                    "attempts" to JsonArray(emptyList()),
                                ),
                            )
                        } else {
                            JsonObject(
                                mapOf(
                                    "occurrence_id" to JsonPrimitive(occurrenceId),
                                    "step_key" to JsonPrimitive("find_ideas"),
                                    "found" to JsonPrimitive(false),
                                    "revision" to JsonPrimitive(0),
                                    "data" to kotlinx.serialization.json.JsonNull,
                                    "data_sha256" to kotlinx.serialization.json.JsonNull,
                                    "size_bytes" to JsonPrimitive(0),
                                ),
                            )
                        }
                        HttpResponse(200, resp.toString().encodeToByteArray(), emptyMap())
                    }
                    else -> HttpResponse(404, "{}".encodeToByteArray(), emptyMap())
                }
            }
        }
        val client = RoutineClient(
            client = TowerClient(TowerOrigin("https://tower.example"), transport, signer),
            workspaceId = workspaceId,
            appNpub = agentA,
            signerNpub = signerNpub,
        )

        val fetched = client.fetchStepData(
            channelId = channelId,
            routineId = routineId,
            occurrenceId = occurrenceId,
            stepKey = "find_ideas",
            expectedSha256 = expectedSha,
        )
        // Human readback MUST omit attempt_id so NStack does not enforce active-agent attempt binding.
        assertFalse("attempt_id" in capturedBody!!)
        assertEquals(4L, fetched.revision)
        assertEquals(2, fetched.attemptNo)
        assertEquals("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", fetched.attemptId)
        assertEquals(expectedSha, fetched.dataSha256)
        assertEquals(payloadBytes.toLong(), fetched.sizeBytes)
        assertEquals(canonical, fetched.dataJson)

        // found=false must fail closed.
        returnFound = false
        val missing = assertThrows(RoutineClientException::class.java) {
            runBlocking {
                client.fetchStepData(
                    channelId = channelId,
                    routineId = routineId,
                    occurrenceId = occurrenceId,
                    stepKey = "find_ideas",
                )
            }
        }
        assertEquals("step_data_unavailable", missing.code)
    }
}
