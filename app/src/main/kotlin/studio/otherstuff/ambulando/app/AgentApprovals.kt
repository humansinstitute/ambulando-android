package studio.otherstuff.ambulando.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import kotlinx.coroutines.CancellationException
import studio.otherstuff.ambulando.core.agentconfig.*

internal fun LazyListScope.approvalItems(state: AgentConfigSnapshot, sync: AgentConfigSync) {
    proposalItems(state.reviews(), state.decisions, sync.key, sync::dismissFailure, sync::decide)
}

internal fun LazyListScope.proposalItems(
    reviews: List<ProposalReview>,
    decisions: List<JsonObject>,
    boundary: String,
    dismiss: suspend (String) -> Unit,
    decide: suspend (ProposalReview, String, String) -> Unit,
) {
    for (review in reviews) item(key = "approval:$boundary:${review.head}") {
        val scope = rememberCoroutineScope()
        var open by remember(review) { mutableStateOf(false) }
        var reason by remember(review) { mutableStateOf("") }
        var error by remember(review) { mutableStateOf(false) }
        val pending = decisions.firstOrNull { it["agent"]?.jsonPrimitive?.content == review.agent }
        val status = when (review.action) {
            "propose" -> "Review proposal"
            "approve" -> "Approved · waiting for target"
            "claim" -> "Target claimed · awaiting result"
            "failed" -> "Failed · check the target before retrying"
            else -> review.action.replace('_', ' ')
        }
        TextButton(onClick = { open = true }) {
            Text("${review.spec["name"]?.jsonPrimitive?.content} · revision ${review.revision} · $status")
        }
        if (open) AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(status) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Revision ${review.revision} · ${review.head}")
                    Text("Agent ${review.agent}")
                    Text("Proposed by ${review.proposer}")
                    for ((field, value) in review.spec) {
                        Text(field.replace('_', ' '), style = MaterialTheme.typography.labelLarge)
                        Text((value as? JsonPrimitive)?.content ?: value.toString())
                    }
                    if (review.reason.isNotEmpty()) Text(review.reason)
                    if (pending != null) {
                        Text(pending["error"]?.jsonPrimitive?.content ?: "Queued · awaiting server confirmation")
                        if ("error" in pending) TextButton(onClick = { scope.launch { dismiss(review.agent) } }) {
                            Text("Dismiss failed decision")
                        }
                    } else if (review.actions.isNotEmpty()) {
                        OutlinedTextField(reason, { if (it.length <= 500) reason = it }, label = { Text("Reason (required for changes)") })
                        for (action in review.actions) TextButton(
                            enabled = action != "request_changes" || reason.isNotBlank(),
                            onClick = {
                                scope.launch {
                                    try {
                                        decide(review, action, reason)
                                        open = false
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { error = true }
                                }
                            }
                        ) { Text(action.replace('_', ' ').replaceFirstChar { it.uppercase() }) }
                        if (error) Text("Check the current proposal, Chief of Staff and target offer.")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } }
        )
    }
}
