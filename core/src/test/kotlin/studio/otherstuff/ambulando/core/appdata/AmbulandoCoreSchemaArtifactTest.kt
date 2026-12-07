package studio.otherstuff.ambulando.core.appdata

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import studio.otherstuff.ambulando.core.transport.obj
import studio.otherstuff.ambulando.core.transport.string
import studio.otherstuff.ambulando.core.transport.TowerJson

/** App-owned schema and controlled native candidate metadata; no release claim. */
class AmbulandoCoreSchemaArtifactTest {
    private fun artifact(): JsonObject = requireNotNull(javaClass.classLoader?.getResourceAsStream("app-schema/ambulando-core-v1.json")) {
        "Fresh Ambulando schema must ship in the core resources"
    }.bufferedReader().use { TowerJson.parseToJsonElement(it.readText()).jsonObject }
    private fun manifest() = artifact().getValue("manifest").jsonObject
    private fun tables() = manifest().getValue("tables").jsonObject
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun table(name: String) = tables().getValue(name).jsonObject
    private fun columns(name: String) = table(name).getValue("columns").jsonObject

    @Test fun authoredPoliciesDoNotGrantForeignWritesToOrdinaryContributors() {
        assertEquals("resource.manage",manifest().obj("verbs")!!.string("ambulando.manage"))
        for(name in listOf("message_mentions","message_attachments","reactions","task_comments","doc_comments","file_comments","audio_notes")) {
            val policy=table(name).obj("policy")!!
            assertEquals(name,"ambulando.write",policy.string("update_own"))
            assertEquals(name,"ambulando.manage",policy.string("update_any"))
            assertEquals(name,"ambulando.manage",policy.string("delete_any"))
        }
        assertNull(table("messages").obj("policy")!!.string("update_any"))
        for(name in listOf("scopes","channels","channel_participants","autopilot_connections","workspace_agents","agent_activities"))
            assertEquals(name,"ambulando.manage",table(name).obj("policy")!!.string("insert"))
        for(name in listOf("docs","files","tasks")) assertEquals("ambulando.write",table(name).obj("policy")!!.string("update_any"))
        for(name in listOf("app-member-resource-create.v1","app-resource-manage-policy.v1"))
            assertTrue(artifact().getValue("required_contracts").jsonArray.any {it.jsonObject.string("id")==name})
    }

    @Test fun producersCannotRewriteRecipientRulesOrAuthoredCommentBodies() {
        val rules=table("notification_rules").obj("policy")!!
        assertEquals("owner_or_grant",rules.string("mode"))
        assertEquals("can_read",rules.obj("grants")!!.string("read_column"))
        assertNull(rules.obj("grants")!!.string("write_column"))
        assertEquals("can_write",table("notification_items").obj("policy")!!.obj("grants")!!.string("write_column"))
        for(name in listOf("file_comment_resolutions","doc_comment_resolutions")) {
            assertEquals(setOf("id","comment_id","status"),columns(name).keys)
            assertEquals("ambulando.write",table(name).obj("policy")!!.string("update_any"))
            assertTrue(table(name).getValue("foreign_keys").jsonArray.single().jsonObject["same_creator"]==null)
        }
        assertTrue(columns("task_assignments").getValue("assignee_actor_id").jsonObject["immutable"]==null)
        assertTrue(columns("task_assignments").getValue("task_id").jsonObject.getValue("immutable").jsonPrimitive.boolean)
    }

    @Test fun artifactHasAnExactPortableDigestAndCannotMasqueradeAsAnExistingRelease() {
        val source = artifact()
        assertEquals("org.ambulando.schema.v1", source.text("contract"))
        assertEquals("fresh_app", source.text("deployment_mode"))
        assertEquals("ambulando", source.text("app_slug"))
        val manifest = source.getValue("manifest").jsonObject
        assertEquals("ambulando", manifest.text("app_slug"))
        assertEquals(1, manifest.getValue("version").jsonPrimitive.int)
        assertEquals(source.text("manifest_sha256"), AppSchemaManifestDigest.of(manifest.toString()))
        val readiness = source.getValue("readiness").jsonObject
        assertTrue(readiness.getValue("client_routing_enabled").jsonPrimitive.boolean)
        assertFalse(readiness.getValue("inherited_legacy_grants").jsonPrimitive.boolean)
        assertEquals("unchanged", readiness.text("existing_installations"))
        assertEquals("native_candidate", readiness.text("status"))
    }

    @Test fun nativeDomainFamiliesHaveExplicitTablesRatherThanAPartialReleaseLabel() {
        val required = setOf("scopes", "channels", "channel_participants", "threads", "thread_adoptions", "messages", "message_mentions", "message_attachments", "message_signatures", "reactions",
            "tasks", "task_comments", "task_assignments", "task_watchers", "task_relationships", "task_relationship_members", "docs", "doc_comments", "doc_versions", "doc_recovery_versions",
            "files", "file_folders", "file_comments", "file_versions", "file_assets", "audio_notes", "daily_notes", "daily_note_versions", "canvases", "canvas_elements", "canvas_naplets",
            "context_components", "context_references", "autopilot_connections", "workspace_agents", "agent_capabilities", "agent_activities", "agent_activity_commentary", "agent_invocations",
            "personal_wapps", "personal_pins", "resource_view_states", "scope_orders", "private_preferences", "personal_agent_settings", "feed_subscriptions", "feed_item_states", "notification_preferences")
        assertTrue(tables().keys.containsAll(required))
        val coverage = artifact().getValue("domain_coverage").jsonArray.map { it.jsonObject.text("family") }.toSet()
        assertTrue(coverage.containsAll(setOf("scope", "channel", "thread", "message", "task", "task_comment", "task_assignment", "doc", "doc_comment", "file", "file_folder", "audio_note", "daily_note",
            "personal_wapp", "resource_view_state", "autopilot_connection", "workspace_agent", "feed_subscription", "feed_item_state", "context_component", "context_reference", "personal_pin", "scope_order")))
        assertFalse(tables().containsKey("reminders")) // Native save-for-later remains an ordinary private-channel task.
        assertTrue(columns("tasks").keys.containsAll(setOf("reminder_source_message_id", "reminder_source_channel_id", "reminder_source_thread_id", "reminder_source_row_version")))
    }

    @Test fun resourceContainmentAndUploadHeadsHaveExplicitAuthorityAndLifecycle() {
        for (name in listOf("scopes", "channels")) assertTrue(table(name).getValue("resource_key").jsonPrimitive.boolean)
        for (name in listOf("channels", "threads", "messages", "tasks", "docs", "files")) {
            assertFalse(columns(name).containsKey("scope_id")); assertFalse(columns(name).containsKey("channel_id"))
        }
        for (name in listOf("docs", "files")) {
            assertTrue(columns(name).getValue("storage_object_id").jsonObject.getValue("nullable").jsonPrimitive.boolean)
            assertEquals(listOf("uploading", "ready"), columns(name).getValue("content_state").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
        }
        assertEquals(listOf("user_visible"), columns("agent_activities").getValue("visibility").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun canonicalHeadsRequireBackendHistoryAndBodiesUseRealObjectPointers() {
        assertTrue(table("docs").getValue("edit_session_required").jsonPrimitive.boolean)
        assertFalse(table("files")["edit_session_required"]?.jsonPrimitive?.boolean ?: false)
        assertTrue(artifact().getValue("required_capabilities").jsonArray.any { it.jsonPrimitive.content == "app-edit-sessions.v1" })
        assertTrue(artifact().getValue("required_contracts").jsonArray.any { it.jsonObject.text("id") == "app-edit-sessions.v1" })
        assertEquals("actor",table("private_message_uploads").text("key_scope"))
        assertEquals("owner_only",table("private_message_uploads").getValue("policy").jsonObject.text("mode"))
        for (field in listOf("channel_id","client_mutation_id","content_type","sha256_hex","size_bytes","file_name"))
            assertTrue(columns("private_message_uploads").getValue(field).jsonObject.getValue("immutable").jsonPrimitive.boolean)
        assertTrue(columns("private_message_uploads").getValue("storage_object_id").jsonObject.getValue("nullable").jsonPrimitive.boolean)
        assertEquals("actor",table("private_document_uploads").text("key_scope"))
        assertEquals("owner_only",table("private_document_uploads").getValue("policy").jsonObject.text("mode"))
        assertTrue(columns("private_document_uploads").getValue("storage_object_id").jsonObject.getValue("nullable").jsonPrimitive.boolean)
        assertTrue(columns("doc_recovery_versions").getValue("private_upload_id").jsonObject.getValue("immutable").jsonPrimitive.boolean)
        for(capability in listOf("app-owner-storage.v1","app-object-publication.v1")) assertTrue(artifact().getValue("required_contracts").jsonArray.any { it.jsonObject.text("id") == capability })
        for (name in listOf("tasks", "docs", "files", "messages")) {
            assertEquals("MR", table(name).text("profile"))
            assertTrue(table(name).getValue("revision_history").jsonPrimitive.boolean)
        }
        for (name in listOf("docs", "doc_versions", "files", "file_versions", "file_assets", "message_attachments", "audio_notes")) {
            assertEquals("uuid", columns(name).getValue("storage_object_id").jsonObject.text("type"))
            assertEquals("bigint", columns(name).getValue("size_bytes").jsonObject.text("type"))
            assertEquals("text", columns(name).getValue("sha256_hex").jsonObject.text("type"))
        }
        for (name in listOf("doc_versions", "file_versions", "file_assets", "message_signatures", "daily_note_versions")) assertEquals("IH", table(name).text("profile"))
        assertEquals("uuid", columns("file_assets").getValue("file_version_id").jsonObject.text("type"))
        assertEquals("uuid", columns("doc_comments").getValue("doc_id").jsonObject.text("type"))
    }

    @Test fun personalRowsAreActorPrivateAndSecurityAuthorityIsNotAppData() {
        for (name in listOf("personal_pins", "resource_view_states", "scope_orders", "private_preferences", "personal_agent_settings", "daily_notes", "feed_subscriptions", "notification_preferences")) {
            assertEquals("actor", table(name).text("key_scope"))
            assertEquals("owner_only", table(name).getValue("policy").jsonObject.text("mode"))
        }
        assertTrue(tables().keys.none { it.startsWith("flightdeck_pg_") || it in setOf("actors", "workspace_memberships", "permission_grants", "groups", "resource_grants") })
        val verbs = manifest().getValue("verbs").jsonObject
        assertEquals("resource.read", verbs.getValue("ambulando.read").jsonPrimitive.content)
        assertEquals("resource.write", verbs.getValue("ambulando.write").jsonPrimitive.content)
        val contracts = artifact().getValue("required_contracts").jsonArray.map { it.jsonObject.text("id") }.toSet()
        assertTrue(contracts.containsAll(setOf("app-installation.v1", "app-resources.v1", "app-resource-hierarchy.v1", "app-row-history.v1", "app-resource-storage.v1")))
    }

    @Test fun freshMessagesRequireANamespaceBoundProofAndAnImmutableThread() {
        val fields = columns("messages")
        assertEquals(16000, fields.getValue("body").jsonObject.getValue("max_len").jsonPrimitive.int)
        assertEquals(32768, fields.getValue("instruction_event_json").jsonObject.getValue("max_len").jsonPrimitive.int)
        val thread = fields.getValue("thread_id").jsonObject
        assertEquals("uuid", thread.text("type"))
        assertTrue(thread.getValue("immutable").jsonPrimitive.boolean)
        assertFalse(thread["nullable"]?.jsonPrimitive?.boolean ?: false)
        val proof = table("messages").getValue("signed_envelopes").jsonArray.single().jsonObject
        assertEquals(33358, proof.getValue("kind").jsonPrimitive.int)
        assertEquals("body", proof.text("content_column"))
        assertEquals("instruction_event_json", proof.text("event_column"))
        val tags = proof.getValue("tags").jsonObject
        for (context in listOf("workspace_id", "app_npub", "record_id")) assertEquals(context, tags.getValue(context).jsonObject.text("context"))
        assertEquals("resource_id", tags.getValue("channel_id").jsonObject.text("context"))
        assertEquals("thread_id", tags.getValue("thread_id").jsonObject.text("column"))
        assertEquals("flightdeck_pg_message_instruction", tags.getValue("protocol").jsonObject.text("literal"))
        assertTrue(artifact().getValue("required_contracts").jsonArray.any { it.jsonObject.text("id") == "app-signed-envelopes.v1" })
    }

    @Test fun knownFactsAreTypedAndUnknownMetadataCannotBecomeAWholeRowBlob() {
        val reserved = setOf("workspace_id", "container_id", "row_version", "created_at", "updated_at", "created_by_actor_id", "updated_by_actor_id", "deleted_at")
        for ((name, value) in tables()) {
            val fields = value.jsonObject.getValue("columns").jsonObject
            assertTrue("$name declares no reserved engine fields", fields.keys.intersect(reserved).isEmpty())
            assertTrue("$name declares no canonical JSON aggregate", fields.keys.intersect(setOf("raw", "row_json", "payload_json", "data")).isEmpty())
            fields["metadata_json"]?.jsonObject?.let { metadata ->
                assertEquals("text", metadata.text("type"))
                assertEquals(32768, metadata.getValue("max_len").jsonPrimitive.int)
            }
            for ((_, field) in fields) if (field.jsonObject.text("type") == "json") {
                val schema = field.jsonObject.getValue("schema").jsonObject
                assertEquals("object", schema.text("type"))
                assertFalse(schema.getValue("additionalProperties").jsonPrimitive.boolean)
                assertTrue(schema.getValue("properties").jsonObject.isNotEmpty())
            }
        }
        val signatures = columns("message_signatures")
        assertTrue(signatures.keys.containsAll(setOf("event_id", "signer_pubkey", "signature_hex", "event_kind", "signed_at_seconds", "body_sha256", "signed_workspace_id", "signed_channel_id", "signed_thread_id")))
        val blockers = artifact().getValue("blocked_workflows").jsonArray.map { it.jsonObject.text("id") }.toSet()
        assertTrue(blockers.containsAll(setOf("manager_activation", "connected_agent_runtime", "push_delivery", "daily_note_delegation", "managed_napplet_runtime")))
    }

    @Test fun personalInboxTablesEnforceProducerVsUserPolicySplitAndOneChoiceFence() {
        for (name in listOf("inbox_bindings", "capture_items", "capture_selections", "capture_handoffs")) {
            val policy = table(name).obj("policy")!!
            assertEquals(name, "container", policy.string("mode"))
            assertEquals(name, "ambulando.read", policy.string("read"))
            assertEquals(name, "ambulando.manage", policy.string("insert"))
        }
        assertEquals("IH", table("capture_selections").text("profile"))
        assertNull(table("capture_selections").obj("policy")!!.string("update_own"))
        assertNull(table("capture_selections").obj("policy")!!.string("update_any"))
        val selectionUniques = table("capture_selections").getValue("unique").jsonArray.map { it.jsonArray.map { c -> c.jsonPrimitive.content } }
        assertTrue(selectionUniques.contains(listOf("capture_item_id", "processing_generation")))
        assertTrue(selectionUniques.contains(listOf("operation_id")))

        assertEquals("MR", table("capture_preparations").text("profile"))
        assertEquals("ambulando.write", table("capture_preparations").obj("policy")!!.string("insert"))
        assertEquals("ambulando.write", table("capture_preparations").obj("policy")!!.string("update_own"))
        assertNull(table("capture_preparations").obj("policy")!!.string("update_any"))

        for (name in listOf("capture_proposals", "proposal_options")) {
            assertEquals(name, "IH", table(name).text("profile"))
            assertEquals(name, "ambulando.write", table(name).obj("policy")!!.string("insert"))
            assertNull(table(name).obj("policy")!!.string("update_own"))
            assertNull(table(name).obj("policy")!!.string("update_any"))
        }
        val optionFk = table("proposal_options").getValue("foreign_keys").jsonArray.single().jsonObject
        assertEquals("capture_proposals", optionFk.string("table"))
        assertTrue(optionFk.getValue("same_creator").jsonPrimitive.boolean)
    }
}
