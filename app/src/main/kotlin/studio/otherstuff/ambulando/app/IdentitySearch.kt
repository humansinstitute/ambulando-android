package studio.otherstuff.ambulando.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import studio.otherstuff.ambulando.core.management.*
import studio.otherstuff.ambulando.core.transport.MemberRecord

internal fun MemberRecord.option(id: String = npub) = PickOption(id, label,
    (if (isAgent) "Agent" else "Person") + " · " + shortKey(npub), keywords = npub)

internal fun AdministrationRow.option(group: Boolean, key: String = id): PickOption {
    val kind = when {
        group -> "Group"
        fields["kind"] == "agent" -> "Agent"
        fields["kind"] == "human" -> "Person"
        else -> "Member"
    }
    return PickOption(key, title, "$kind · " + (aliases.firstOrNull()?.let(::shortKey) ?: id.takeLast(10)),
        keywords = aliases.joinToString(" "))
}

@Composable
internal fun IdentitySearch(label: String, options: List<PickOption>, close: () -> Unit,
                            empty: String = "No eligible entries", pick: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val shown = remember(options, query) {
        options.distinctBy { it.id }.sortedBy { it.title.lowercase() }.rankedIdentities(query) {
            listOf(it.title, it.id, it.detail) + it.keywords.split(' ')
        }
    }
    val focus = remember { FocusRequester() }
    val list = rememberLazyListState()
    var cursor by remember(query, shown) { mutableIntStateOf(0) }
    LaunchedEffect(cursor, shown) { if (shown.isNotEmpty()) list.scrollToItem(cursor) }
    AlertDialog(onDismissRequest = close, title = { Text(label) }, text = {
        Column {
            LaunchedEffect(focus) { focus.requestFocus() }
            OutlinedTextField(query, { query = it }, label = { Text("Search") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("admin.pick.search").focusRequester(focus).onPreviewKeyEvent {
                    if (it.type != KeyEventType.KeyDown) false else when (it.key) {
                        Key.DirectionDown -> { cursor = minOf(cursor + 1, shown.lastIndex.coerceAtLeast(0)); true }
                        Key.DirectionUp -> { cursor = maxOf(0, cursor - 1); true }
                        Key.Escape -> { close(); true }
                        Key.Enter -> { shown.getOrNull(cursor)?.takeIf { row -> row.state == null }?.let { row -> pick(row.id) }; true }
                        else -> false
                    }
                })
            Text(when {
                options.isEmpty() -> empty
                shown.isEmpty() -> "No match"
                else -> "${shown.size} results"
            }, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            LazyColumn(Modifier.heightIn(max = 320.dp), state = list) {
                itemsIndexed(shown, key = { _, row -> row.id }) { index, row ->
                    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("admin.pick.option.${row.id}")
                        .background(if (cursor == index) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface)
                        .semantics {
                            contentDescription = listOfNotNull(row.title, row.detail, row.state).joinToString(", ")
                            selected = cursor == index
                        }
                        .clickable(enabled = row.state == null) { pick(row.id) }.padding(6.dp)) {
                        Text(row.title)
                        Text(listOfNotNull(row.detail, row.state).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("Close") } })
}

@Composable
internal fun AccessLevel(level: String, select: (String) -> Unit) {
    for ((key, text) in listOf("view" to "View · Read", "contribute" to "Contribute · Read and add content",
        "manage" to "Manage · Change settings and share access")) {
        FilterChip(selected = level == key, onClick = { select(key) }, label = { Text(text) },
            modifier = Modifier.testTag("admin.choice.access.$key"))
    }
    if (level == "manage") Text("Managers can give other people and groups access.", color = MaterialTheme.colorScheme.error)
}
