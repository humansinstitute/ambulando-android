package studio.otherstuff.ambulando.core.chiefofstaff

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.nostr.Bech32

class ChiefOfStaffHierarchyTest {
    private val npub = Bech32.encode("npub", ByteArray(32) { 7 })
    private val ws = "11111111-1111-4111-8111-111111111111"
    private fun json(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun topic(id: String, role: String, parent: String? = null) = ChiefOfStaffTopic(id, id, role, role = role, broaderTopicId = parent)
    private fun snapshot(topics: String) = json("""{
        "schema":"ambulando.chief_of_staff.ontology","schema_version":1,"workspace_id":"$ws",
        "workspace_owner_npub":"$npub","app_npub":"$npub","agent_npub":"$npub","cohort_id":"test",
        "snapshot_revision":1,"assignment_revision_seen":1,"generated_at":"2026-11-29T00:00:00Z",
        "coverage":{},"topics":$topics,"evidence":[]
    }""")

    @Test fun oldAndFutureSnapshotsStayReadableWithoutInventedClassificationOrRecency() {
        val old = ChiefOfStaffOntology.parse(snapshot("""[{"id":"old","name":"Old fix","kind":"feature","aliases":[],"updated_at":"2026-11-29T01:00:00Z"}]""")).topics.single()
        assertEquals("review", old.role)
        assertNull(old.broaderTopicId)
        assertNull(old.meaningfulActivityAt)
        val raw = json("""{"id":"new","name":"New","kind":"other","aliases":[],"role":"future_role","broader_topic_id":"gone","facets":{"priority":"future_priority","platforms":["Android"]},"classification":{"authority":"future_authority","source_refs":[]},"future":{"nested":[1,true]},"meaningful_activity_at":"bad"}""")
        val future = ChiefOfStaffOntology.parse(snapshot(JsonArray(listOf(raw)).toString())).topics.single()
        assertEquals(raw, future.raw)
        assertEquals("future_role", future.role)
        assertEquals("Review", ChiefOfStaffHierarchy.roleLabel(future))
        assertEquals("Authority unknown", ChiefOfStaffHierarchy.authority(future.classification))
        assertNull(future.meaningfulActivityAt)
        assertNotNull(ChiefOfStaffHierarchy(listOf(future)).problem(future))
    }

    @Test fun hierarchyFoldsActivitiesKeepsAimsSeparateAndSearchesEvidenceWithContext() {
        val topics = listOf(topic("Product", "product"), topic("Canvas", "capability", "Product"), topic("warning fix", "activity", "Canvas"), topic("Less stress", "lasting_aim"))
        val h = ChiefOfStaffHierarchy(topics)
        assertEquals(listOf("Product"), h.rows(topics, "tree", emptySet(), false, false).map { it.key })
        assertEquals(listOf("Product", "Canvas", "activities:Canvas"), h.rows(topics, "tree", setOf("Product", "Canvas"), false, false).map { it.key })
        assertEquals(listOf("Product", "Canvas", "activities:Canvas", "warning fix"), h.rows(topics, "tree", setOf("Product", "Canvas", "activities:Canvas"), false, false).map { it.key })
        assertEquals(listOf("Less stress"), h.rows(topics, "aims", emptySet(), false, false).map { it.key })
        val evidence = listOf(ChiefOfStaffEvidence("e", "warning fix", "task", ws, explanation = "Fixes noisy alerts"))
        val hit = h.matches(evidence, "noisy alerts", null, null, false).single()
        assertEquals("Product → Canvas → warning fix", h.path(hit))
        assertEquals(3, h.matches(evidence, "Product", null, null, false).size)
    }

    @Test fun cyclesMissingParentsAndUnknownRolesRemainInReviewWithoutRecursion() {
        val topics = listOf(topic("a", "capability", "b"), topic("b", "capability", "a"), topic("orphan", "activity", "gone"), topic("unknown", "future"), topic("unplaced", "capability"))
        val h = ChiefOfStaffHierarchy(topics)
        assertEquals(5, h.rows(topics, "review", emptySet(), false, false).size)
        assertTrue(h.rows(topics, "tree", topics.map { it.id }.toSet(), false, false).isEmpty())
        assertTrue(h.path(topics.first()).length < 20)
    }

    @Test fun kindAndPlatformAreIndependentAndActivitySortNeverUsesRefreshTimeOrVolume() {
        val a = topic("a", "product").copy(kind = "tool", facets = json("""{"platforms":["Android"]}"""), updatedAt = "2099-01-01T00:00:00Z")
        val b = topic("b", "product").copy(kind = "tool", meaningfulActivityAt = "2020-01-01T00:00:00Z")
        val h = ChiefOfStaffHierarchy(listOf(a, b))
        assertEquals(listOf(a), h.matches(emptyList(), "", "product", "Android", false))
        assertTrue(h.matches(emptyList(), "", "different", "Android", false).isEmpty())
        assertEquals(listOf(b), h.matches(emptyList(), "", "product", "", false))
        assertEquals(listOf("b", "a"), h.rows(listOf(a, b), "tree", emptySet(), true, true).map { it.key })
        val legacy = topic("legacy", "capability").copy(kind = "feature", facets = a.facets)
        val legacyHierarchy = ChiefOfStaffHierarchy(listOf(legacy))
        assertEquals(listOf(legacy), legacyHierarchy.matches(emptyList(), "", "capability", "Android", false))
        assertEquals("feature", legacy.kind)
        assertEquals("Capability", ChiefOfStaffHierarchy.roleLabel(legacy))
        assertTrue(legacyHierarchy.matches(emptyList(), "", "activity", "Android", false).isEmpty())
    }

    @Test fun appendRoundTripRetainsUnknownCorrectionKindsNestedValuesAndRootFields() {
        val raw = json("""{"id":"c1","kind":"future_correction","created_by_npub":"$npub","created_at":"2026-11-29T00:00:00Z","topic_id":"t","future":{"nested":[1,null,"future"]},"archived":"future"}""")
        val root = json("""{"schema":"ambulando.chief_of_staff.corrections","schema_version":1,"workspace_id":"$ws","workspace_owner_npub":"$npub","app_npub":"$npub","cohort_id":"test","assignment_epoch":1,"updated_at":"2026-11-29T00:00:00Z","future_root":{"unknown":true},"corrections":[$raw]}""")
        val parsed = ChiefOfStaffCorrections.parse(root)
        val next = parsed.copy(corrections = parsed.corrections + ChiefOfStaffCorrection(kind = "rename", createdByNpub = npub, topicId = "t", name = "New name"))
        val wire = ChiefOfStaffEnvelope.decode(ChiefOfStaffEnvelope.encode(next.toJson()))
        assertEquals(raw, (wire["corrections"] as JsonArray).first())
        assertEquals(root["future_root"], wire["future_root"])
        assertEquals(2, (wire["corrections"] as JsonArray).size)
        val applied = ChiefOfStaffOntologyLogic.applyCorrections(listOf(topic("t", "capability")), emptyList(), parsed.corrections)
        assertEquals("t", applied.topics.single().name)
    }

    @Test fun supportedCorrectionsPreserveAdditiveClassificationAndRedirectHomesAndContributions() {
        val product = topic("p", "product")
        val old = topic("old", "capability", "p")
        val proof = json("""{"authority":"agent_proposed","source_refs":[{"source_type":"task","record_id":"$ws"}]}""")
        val target = topic("new", "capability", "p").copy(raw = json("""{"future":"keep","broader_provenance":$proof}"""))
        val activity = topic("change", "activity", "old").copy(raw = json("""{"broader_provenance":$proof}"""), relationships = listOf(json("""{"type":"contributes_to","target_topic_id":"old","authority":"agent_proposed","source_refs":${proof["source_refs"]},"future":true}""")))
        val corrections = listOf(ChiefOfStaffCorrection(kind = "merge_topics", createdByNpub = npub, sourceTopicId = "old", targetTopicId = "new"))
        val result = ChiefOfStaffOntologyLogic.applyCorrections(listOf(product, old, target, activity), listOf(ChiefOfStaffEvidence("target-source", "new", "task", ws), ChiefOfStaffEvidence("activity-source", "change", "task", ws)), corrections)
        assertEquals(target.raw, result.topics.first { it.id == "new" }.raw)
        val child = result.topics.first { it.id == "change" }
        assertEquals("new", child.broaderTopicId)
        assertEquals(JsonPrimitive("new"), child.relationships.single()["target_topic_id"])
        assertEquals(JsonPrimitive(true), child.relationships.single()["future"])
        val confirmed = ChiefOfStaffOntologyLogic.applyCorrections(listOf(activity), emptyList(), listOf(ChiefOfStaffCorrection(kind = "set_kind", createdByNpub = npub, topicId = "change", topicKind = "initiative"))).topics.single()
        assertEquals("initiative", confirmed.role)
        assertEquals("Human-confirmed", ChiefOfStaffHierarchy.authority(confirmed.classification))
        assertNull(confirmed.meaningfulActivityAt)
    }
    @Test fun rejectingSoleSupportImmediatelyPrunesInferredStructureButPreservesRawAndHumanKind() {
        val proof = json("""{"authority":"agent_proposed","source_refs":[{"source_type":"task","record_id":"$ws"}]}""")
        val raw = json("""{"organisation_rules_version":3,"broader_provenance":$proof,"facet_provenance":{"platforms":$proof,"priority":$proof},"meaningful_event":$proof,"future":{"keep":true}}""")
        val subject = topic("s", "capability", "p").copy(raw = raw, organisationRulesVersion = 3, classification = proof,
            relationships = listOf(json("""{"type":"contributes_to","target_topic_id":"aim","authority":"agent_proposed","source_refs":${proof["source_refs"]}}""")),
            facets = json("""{"platforms":["Android"],"priority":"high","lifecycle":"unknown"}"""), meaningfulActivityAt = "2026-11-28T00:00:00Z")
        val topics = listOf(topic("p", "product"), subject, topic("aim", "lasting_aim"))
        val evidence = listOf(ChiefOfStaffEvidence("e", "s", "task", ws))
        val before = ChiefOfStaffOntologyLogic.applyCorrections(topics, evidence, emptyList()).topics.first { it.id == "s" }
        assertEquals("p", before.broaderTopicId)
        val reject = ChiefOfStaffCorrection(kind = "reject_evidence", createdByNpub = npub, createdAt = "2026-11-29T00:00:00Z", topicId = "s", sourceType = "task", recordId = ws)
        val after = ChiefOfStaffOntologyLogic.applyCorrections(topics, evidence, listOf(reject)).topics.first { it.id == "s" }
        assertEquals("review", after.role)
        assertNull(after.organisationRulesVersion)
        assertNull(after.broaderTopicId)
        assertTrue(after.relationships.isEmpty())
        assertEquals(JsonPrimitive("unknown"), after.facets["priority"])
        assertTrue(ChiefOfStaffHierarchy.platforms(after).isEmpty())
        assertNull(after.meaningfulActivityAt)
        assertEquals(raw, subject.raw)
        assertEquals(raw["future"], after.raw["future"])
        assertEquals(JsonNull, after.raw["broader_provenance"])
        assertFalse(after.raw.containsKey("organisation_rules_version"))
        assertEquals("capability", after.kind)
        val human = ChiefOfStaffCorrection(kind = "set_kind", createdByNpub = npub, createdAt = "2026-11-29T00:00:01Z", topicId = "s", topicKind = "initiative")
        val confirmed = ChiefOfStaffOntologyLogic.applyCorrections(topics, evidence, listOf(reject, human)).topics.first { it.id == "s" }
        assertEquals("initiative", confirmed.role)
        assertEquals("Human-confirmed", ChiefOfStaffHierarchy.authority(confirmed.classification))
        assertNull(confirmed.broaderTopicId)
        assertTrue(confirmed.relationships.isEmpty())
        assertEquals(raw, subject.raw)
        assertEquals(raw["future"], confirmed.raw["future"])
        assertEquals(JsonNull, confirmed.raw["broader_provenance"])
        assertEquals(JsonArray(emptyList()), confirmed.classification["source_refs"])
    }

    @Test fun rejectingHomeProofLeavesSupportedClassificationAndIndependentFacetsIntact() {
        val otherId = "22222222-2222-4222-8222-222222222222"
        val roleProof = json("""{"authority":"agent_proposed","source_refs":[{"source_type":"task","record_id":"$ws"}]}""")
        val homeProof = json("""{"authority":"agent_proposed","source_refs":[{"source_type":"task","record_id":"$otherId"}]}""")
        val raw = json("""{"organisation_rules_version":3,"broader_provenance":$homeProof,"facet_provenance":{"platforms":$roleProof,"priority":$homeProof},"meaningful_event":$homeProof}""")
        val subject = topic("s", "capability", "p").copy(raw = raw, organisationRulesVersion = 3, classification = roleProof,
            facets = json("""{"platforms":["Android"],"priority":"high"}"""), meaningfulActivityAt = "2026-11-28T00:00:00Z")
        val evidence = listOf(ChiefOfStaffEvidence("role", "s", "task", ws), ChiefOfStaffEvidence("home", "s", "task", otherId))
        val reject = ChiefOfStaffCorrection(kind = "reject_evidence", createdByNpub = npub, topicId = "s", sourceType = "task", recordId = otherId)
        val result = ChiefOfStaffOntologyLogic.applyCorrections(listOf(topic("p", "product"), subject), evidence, listOf(reject)).topics.first { it.id == "s" }
        assertEquals("capability", result.role)
        assertNull(result.broaderTopicId)
        assertEquals(listOf("Android"), ChiefOfStaffHierarchy.platforms(result))
        assertEquals(JsonPrimitive("unknown"), result.facets["priority"])
        assertNull(result.meaningfulActivityAt)
        assertEquals(raw, subject.raw)
        assertEquals(raw["future"], result.raw["future"])
    }

    @Test fun roleSupportLossKeepsIndependentStructureAndPinReplaysTheImmutableProposal() {
        val otherId = "22222222-2222-4222-8222-222222222222"
        val roleProof = json("""{"authority":"agent_proposed","source_refs":[{"source_type":"task","record_id":"$ws"}]}""")
        val separateProof = json("""{"authority":"agent_proposed","source_refs":[{"source_type":"task","record_id":"$otherId"}]}""")
        val raw = json("""{"organisation_rules_version":3,"broader_provenance":$separateProof,"facet_provenance":{"platforms":$separateProof,"priority":$separateProof},"meaningful_event":$separateProof}""")
        val link = json("""{"type":"contributes_to","target_topic_id":"aim","authority":"agent_proposed","source_refs":${separateProof["source_refs"]}}""")
        val subject = topic("s", "capability", "p").copy(raw = raw, organisationRulesVersion = 3, classification = roleProof, relationships = listOf(link),
            facets = json("""{"platforms":["Android"],"priority":"high"}"""), meaningfulActivityAt = "2026-11-28T00:00:00Z")
        val topics = listOf(topic("p", "product"), subject, topic("aim", "lasting_aim"))
        val evidence = listOf(ChiefOfStaffEvidence("role", "s", "task", ws), ChiefOfStaffEvidence("separate", "s", "task", otherId))
        val reject = ChiefOfStaffCorrection(kind = "reject_evidence", createdByNpub = npub, createdAt = "2026-11-29T00:00:00Z", topicId = "s", sourceType = "task", recordId = ws)
        val result = ChiefOfStaffOntologyLogic.applyCorrections(topics, evidence, listOf(reject)).topics.first { it.id == "s" }
        assertEquals("review", result.role)
        assertNull(result.organisationRulesVersion)
        assertEquals("p", result.broaderTopicId)
        assertEquals(listOf(link), result.relationships)
        assertEquals(listOf("Android"), ChiefOfStaffHierarchy.platforms(result))
        assertEquals(JsonPrimitive("high"), result.facets["priority"])
        assertEquals(subject.meaningfulActivityAt, result.meaningfulActivityAt)
        assertEquals(raw, subject.raw)
        assertEquals(raw["future"], result.raw["future"])
        val pin = ChiefOfStaffCorrection(kind = "pin_evidence", createdByNpub = npub, createdAt = "2026-11-29T00:00:01Z", topicId = "s", sourceType = "task", recordId = ws)
        val restored = ChiefOfStaffOntologyLogic.applyCorrections(topics, evidence, listOf(reject, pin)).topics.first { it.id == "s" }
        assertEquals("capability", restored.role)
        assertEquals(3, restored.organisationRulesVersion)
        assertEquals(roleProof, restored.classification)
        assertEquals(raw, restored.raw)
        assertEquals("p", restored.broaderTopicId)
    }

    @Test fun snapshotHumanConfirmedPointerCannotImpersonateAnActualMatchingKindCorrection() {
        val proof = json("""{"authority":"human_confirmed","correction_id":"claimed","source_refs":[{"source_type":"task","record_id":"$ws"}]}""")
        val raw = json("""{"organisation_rules_version":3,"purpose":"Old inferred purpose","outcome":"Old outcome","boundaries":"Old scope","classification":$proof}""")
        val subject = ChiefOfStaffTopic("s", "Subject", "feature", role = "capability", raw = raw, classification = proof)
        val supported = pruneChiefOfStaffOrganisation(listOf(subject), listOf(ChiefOfStaffEvidence("e", "s", "task", ws)), setOf("s::claimed::initiative")).single()
        assertEquals("capability", supported.role)
        assertEquals("Proposed", ChiefOfStaffHierarchy.authority(supported.classification))
        assertFalse(supported.classification.containsKey("correction_id"))
        val revoked = ChiefOfStaffOntologyLogic.applyCorrections(listOf(subject), emptyList(), emptyList()).topics.single()
        assertEquals("review", revoked.role)
        assertEquals("", revoked.purpose)
        assertEquals("", revoked.outcome)
        assertEquals("", revoked.boundaries)
        assertNull(revoked.organisationRulesVersion)
        assertEquals(raw, subject.raw)
        assertFalse(revoked.raw.containsKey("organisation_rules_version"))
        assertEquals(JsonPrimitive(""), revoked.raw["purpose"])
    }

    @Test fun additiveReplaySeedRestoresAProposalAfterPublishedRejectionAndRefresh() {
        val proof = json("""{"authority":"agent_proposed","source_refs":[{"source_type":"task","record_id":"$ws"}]}""")
        val original = json("""{"id":"s","name":"Subject","kind":"feature","aliases":[],"role":"capability","classification":$proof,"organisation_rules_version":3,"purpose":"Useful purpose","future":{"keep":true}}""")
        val visible = json("""{"id":"s","name":"Subject","kind":"feature","aliases":[],"role":"review","classification":{"authority":"agent_proposed","source_refs":[]}}""")
        val source = json("""{"id":"e","topic_id":"s","source_type":"task","record_id":"$ws","status":"active","explanation":"Supporting specification"}""")
        val seed = json("""{"schema_version":1,"topics":[$original],"evidence":[$source],"future_seed":true}""")
        val wire = JsonObject(snapshot(JsonArray(listOf(visible)).toString()) + mapOf("correction_replay" to seed, "future_root" to JsonPrimitive("keep")))
        val parsed = ChiefOfStaffOntology.parse(ChiefOfStaffEnvelope.decode(ChiefOfStaffEnvelope.encode(wire)))
        assertEquals("review", parsed.topics.single().role)
        assertTrue(parsed.hasCorrectionReplay)
        assertEquals(wire, parsed.raw)
        val reject = ChiefOfStaffCorrection(kind = "reject_evidence", createdByNpub = npub, createdAt = "2026-11-29T00:00:00Z", topicId = "s", sourceType = "task", recordId = ws)
        assertEquals("review", parsed.applyCorrections(listOf(reject)).topics.single().role)
        val pin = ChiefOfStaffCorrection(kind = "pin_evidence", createdByNpub = npub, createdAt = "2026-11-29T00:00:01Z", topicId = "s", sourceType = "task", recordId = ws)
        val restored = parsed.applyCorrections(listOf(reject, pin))
        assertEquals("capability", restored.topics.single().role)
        assertEquals("Useful purpose", restored.topics.single().purpose)
        assertEquals(original, parsed.correctionReplayTopics!!.single().raw)
        assertTrue(restored.evidence.single().pinned)
        assertEquals(wire, parsed.raw)
        val revokedSeed = JsonObject(seed + ("evidence" to JsonArray(emptyList())))
        val revoked = ChiefOfStaffOntology.parse(JsonObject(wire + ("correction_replay" to revokedSeed)))
        assertEquals("review", revoked.applyCorrections(listOf(reject, pin)).topics.single().role)
        assertTrue(revoked.applyCorrections(listOf(pin)).evidence.isEmpty())
    }

    @Test fun oldAndUnknownReplayVersionsUseVisibleFallbackAndKnownMalformedSeedFailsClosed() {
        val visible = """[{"id":"s","name":"Subject","kind":"feature","aliases":[],"role":"review"}]"""
        val old = ChiefOfStaffOntology.parse(snapshot(visible))
        assertFalse(old.hasCorrectionReplay)
        assertEquals("review", old.applyCorrections(emptyList()).topics.single().role)
        val futureSeed = json("""{"schema_version":2,"unknown":{"retain":true}}""")
        val futureWire = JsonObject(snapshot(visible) + ("correction_replay" to futureSeed))
        val future = ChiefOfStaffOntology.parse(futureWire)
        assertFalse(future.hasCorrectionReplay)
        assertEquals(futureWire, future.raw)
        val malformed = JsonObject(snapshot(visible) + ("correction_replay" to json("""{"schema_version":1,"topics":[]}""")))
        assertTrue(runCatching { ChiefOfStaffOntology.parse(malformed) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun sparseReplayOverlaysRawRowsWithoutLosingUntouchedVisibleTopicsOrEvidence() {
        val otherId = "22222222-2222-4222-8222-222222222222"
        val unchanged = json("""{"id":"p","name":"Product","kind":"product","aliases":[],"role":"product","future_untouched":true}""")
        val visibleSubject = json("""{"id":"s","name":"Subject","kind":"feature","aliases":[],"role":"review"}""")
        val rawSubject = json("""{"id":"s","name":"Subject","kind":"feature","aliases":[],"role":"capability","future_raw":"keep"}""")
        val unchangedEvidence = json("""{"id":"ep","topic_id":"p","source_type":"doc","record_id":"$otherId","status":"active","explanation":"Untouched"}""")
        val visibleEvidence = json("""{"id":"es","topic_id":"s","source_type":"task","record_id":"$ws","status":"active","explanation":"Raw support","pinned":true}""")
        val rawEvidence = JsonObject(visibleEvidence + ("pinned" to JsonPrimitive(false)))
        val seed = json("""{"schema_version":1,"topics":[$rawSubject],"evidence":[$rawEvidence]}""")
        val wire = JsonObject(snapshot(JsonArray(listOf(unchanged, visibleSubject)).toString()) + mapOf(
            "evidence" to JsonArray(listOf(unchangedEvidence, visibleEvidence)), "correction_replay" to seed))
        val parsed = ChiefOfStaffOntology.parse(wire)
        assertEquals(setOf("p", "s"), parsed.correctionReplayTopics!!.map { it.id }.toSet())
        assertEquals("capability", parsed.correctionReplayTopics!!.first { it.id == "s" }.role)
        assertEquals(unchanged, parsed.correctionReplayTopics!!.first { it.id == "p" }.raw)
        assertEquals(2, parsed.correctionReplayEvidence!!.size)
        assertFalse(parsed.correctionReplayEvidence!!.first { it.topicId == "s" }.pinned)
        assertTrue(parsed.evidence.first { it.topicId == "s" }.pinned)
        assertEquals(wire, parsed.raw)
        fun rejects(replay: JsonObject): Boolean = runCatching {
            ChiefOfStaffOntology.parse(JsonObject(wire + ("correction_replay" to replay)))
        }.exceptionOrNull() is IllegalArgumentException
        assertTrue(rejects(JsonObject(seed + ("topics" to JsonArray(listOf(rawSubject, rawSubject))))))
        assertTrue(rejects(JsonObject(seed + ("evidence" to JsonArray(listOf(rawEvidence, rawEvidence))))))
        val dangling = JsonObject(rawEvidence + ("topic_id" to JsonPrimitive("missing")))
        assertTrue(rejects(JsonObject(seed + ("evidence" to JsonArray(listOf(dangling))))))
        assertTrue(rejects(json("""{"schema_version":"1","topics":[],"evidence":[]}""")))
    }

}
