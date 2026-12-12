package studio.otherstuff.ambulando.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import studio.otherstuff.ambulando.app.ui.theme.Amb
import studio.otherstuff.ambulando.app.ui.theme.TextButton
import studio.otherstuff.ambulando.core.managedai.AiUsage
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// Keep sub-cent charges visible without rounding the ledger to cents.
internal fun usd(pico: String): String {
    val amount = pico.toBigDecimal().movePointLeft(12).stripTrailingZeros()
    return "USD " + amount.setScale(maxOf(2, amount.scale())).toPlainString()
}

private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC)
private val sections = listOf("Spend", "Agents", "Models", "History")

@Composable
internal fun BillingScreen(npub: String, close: () -> Unit, load: suspend (String?) -> AiUsage) {
    BackHandler(onBack = close)
    key(npub) {
        var report by remember { mutableStateOf<AiUsage?>(null) }
        var loading by remember { mutableStateOf(true) }
        var failed by remember { mutableStateOf(false) }
        var cursor by remember { mutableStateOf<String?>(null) }
        var request by remember { mutableIntStateOf(0) }
        var section by remember { mutableIntStateOf(0) }
        var monthly by remember { mutableStateOf(false) }
        fun fetch(before: String?) {
            if (loading) return
            cursor = before
            failed = false
            loading = true
            request++
        }
        LaunchedEffect(request) {
            try {
                val page = load(cursor)
                check(page.owner == AiUsage.Owner("person", npub))
                val previous = report
                // Older pages repeat live totals. Keep the first snapshot until an explicit refresh.
                report = if (previous == null || cursor == null) page else
                    previous.copy(history = previous.history + page.history, nextBefore = page.nextBefore)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed = true
            } finally {
                loading = false
            }
        }

        Column(Modifier.fillMaxSize().background(Amb.colors.canvas).safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = close) { Text("Back") }
                Text("AI Usage & Billing", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { fetch(null) }, enabled = !loading) { Text("Refresh") }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (failed) {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                        cursor != null -> "Older entries unavailable."
                        report != null -> "Refresh failed. Showing previous figures."
                        else -> "Usage unavailable."
                    }, Modifier.weight(1f))
                    TextButton(onClick = { fetch(cursor) }) { Text("Retry") }
                }
            }
            val data = report ?: return@Column
            TabRow(selectedTabIndex = section) {
                sections.forEachIndexed { index, title ->
                    Tab(selected = index == section, onClick = { section = index }, text = { Text(title) })
                }
            }
            key(section) {
                LazyColumn(Modifier.fillMaxSize().testTag("billing.list"), contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (section == 0) item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Available credit")
                                Text(usd(data.available), style = MaterialTheme.typography.headlineSmall)
                                HorizontalDivider()
                                Balance("Held", data.held)
                                Balance("Monthly credit", data.monthly)
                                Balance("Purchased credit", data.purchased)
                                Balance("Trial credit", data.trial)
                                Balance("Adopted credit", data.adopted)
                                Balance("Debt", data.debt)
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        Text("Settled spend · UTC", style = MaterialTheme.typography.titleMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(!monthly, { monthly = false }, { Text("Daily") })
                            FilterChip(monthly, { monthly = true }, { Text("Monthly") })
                        }
                    }
                    if (section == 3) {
                        if (data.history.isEmpty()) item { Text("No charges or adjustments yet.") }
                        items(data.history, key = { it.id }) { entry ->
                            Column {
                                Text(timestamp.format(Instant.parse(entry.at)), style = MaterialTheme.typography.labelMedium)
                                Balance(entry.kind.replace('_', ' '), entry.delta)
                                entry.agent?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                entry.model?.let { Text(it) }
                                if (entry.kind == "charge" || entry.tokens != null) Tokens(entry.tokens)
                                HorizontalDivider(Modifier.padding(top = 8.dp))
                            }
                        }
                        data.nextBefore?.let { next ->
                            item { TextButton(onClick = { fetch(next) }, enabled = !loading) { Text("Load older") } }
                        }
                    } else {
                        val rows = when (section) {
                            1 -> data.agents
                            2 -> data.models
                            else -> if (monthly) data.monthlySpend.asReversed() else data.daily.asReversed()
                        }
                        if (section != 0) item { Text("All-time settled spend", style = MaterialTheme.typography.titleMedium) }
                        if (rows.isEmpty()) item { Text("No settled usage yet.") }
                        val peak = rows.maxOfOrNull { it.spend.toDouble() } ?: 0.0
                        items(rows) { row ->
                            Column {
                                Balance(row.key.ifBlank { "Unavailable" }, row.spend)
                                Tokens(row.tokens)
                                val fraction = if (peak > 0) (row.spend.toDouble() / peak).toFloat().coerceIn(0f, 1f) else 0f
                                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun Balance(label: String, amount: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f))
        Text(usd(amount), style = MaterialTheme.typography.titleSmall)
    }
}

@Composable private fun Tokens(tokens: Long?) {
    Text(tokens?.let { "$it tokens" } ?: "Tokens unavailable", style = MaterialTheme.typography.bodySmall)
}
