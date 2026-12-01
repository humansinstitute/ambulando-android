package studio.otherstuff.ambulando.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import studio.otherstuff.ambulando.app.ui.shell.LocalEditorActive
import studio.otherstuff.ambulando.core.store.ChangeKey
import studio.otherstuff.ambulando.core.store.LiveQuery
import studio.otherstuff.ambulando.core.store.LocalStore

/**
 * A live store read for a section root that stays composed while another section is in front. It reads only while its
 * section is shown; hidden, it stops and keeps its rows, and shown again it resumes with them until the fresh read
 * replaces them. Rows are not kept over an access change (records removed or no longer visible) made while hidden, and
 * new `keys` (another workspace, connection or filter) start from `initial`.
 */
@Composable internal fun <T> rememberShownQuery(
    store: LocalStore, initial: T, vararg keys: Any?, matches: (ChangeKey) -> Boolean, load: suspend () -> T,
): T {
    val shown = LocalEditorActive.current
    val scope = rememberCoroutineScope()
    val query = remember(store, *keys) { LiveQuery(initial, scope) }
    val currentLoad by rememberUpdatedState(load)
    val currentMatches by rememberUpdatedState(matches)
    DisposableEffect(query, shown) {
        if (shown) query.start(store, keepingValue = true, matches = { currentMatches(it) }) { currentLoad() } else query.pause()
        onDispose { query.pause() }
    }
    return query.state.collectAsState().value.value
}
