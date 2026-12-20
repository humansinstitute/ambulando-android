package studio.otherstuff.ambulando.app.ui.deck

import studio.otherstuff.ambulando.core.context.WorkContext
import studio.otherstuff.ambulando.core.transport.ViewStateRecord

/**
 * What Deck asks the app model to do. Reads stay in the store; every write and refresh goes through here so the
 * integrator implements it on the sync engine and durable write queue.
 */
interface DeckIntents : PinIntents {
    suspend fun applySelection(action: DeckAction, rows: List<studio.otherstuff.ambulando.core.deck.DeckActivity.Item>, snapshot: DeckInboxSnapshot): Set<String> = rows.map { it.id }.toSet()
    /** Explicitly adopts one saved legacy message; server routing is authoritative. */
    suspend fun openConversation(messageId: String) { error("Conversation conversion unavailable") }
    /** Normal revision-checked soft delete, offered with confirmation by the row. */
    suspend fun deleteConversation(messageId: String, observedRowVersion: Long?) { error("Message deletion unavailable") }

    /** Opens the viewer's personal Goals from Home. */
    fun openGoals() {}

    /** Opens the full Kanban board in Tasks at the current Workspace or Channel location. */
    fun openTasksBoard() {}

    /** Relative move, guarded by the row versions the user observed. */
    suspend fun movePin(target: studio.otherstuff.ambulando.core.surfaces.PinRecord, before: studio.otherstuff.ambulando.core.surfaces.PinRecord?): Result<Unit> = Result.failure(IllegalStateException("Pin ordering unavailable"))

    /**
     * Refreshes what the Inbox shows for `context` (iOS `openInbox` + `openTasks` / `openDocs` / `openFiles` for the
     * context's scope). Called when the card starts for a new context and after an unlock.
     */
    fun refreshInbox(context: WorkContext)

    /**
     * Marks records read (iOS `AppModel.markRead`): local viewed positions first, then `view.mark` writes of up to 500
     * resources each. Mark read on a row passes one record; "Mark all … as read" passes every unread one of that kind.
     */
    fun markRead(resources: List<ViewStateRecord>)

    /** Freeze the full synced baseline at the tap, independently of content pagination and filters. */
    fun markAllRead(snapshot: DeckInboxSnapshot) {}

    /**
     * The viewer's personal Done / Mark unread / Undo on a Home or Deck card (Tower capability `pg_resource_inbox_state`).
     * Applied on this device at once, then sent as a compare-and-set write; it never changes the record, anyone else's
     * inbox, chat or channel badges, Activity or notifications.
     */
    fun changeInbox(state: ViewStateRecord, change: studio.otherstuff.ambulando.core.store.InboxChange) {}

    /** Mark done on an unread review task (iOS Deck `markDone`): queues a `task.state` write with `done`. */
    fun markDone(taskId: String)

    /**
     * Opens a channel or conversation above Deck, retaining its context and Back destination. Used by New thread,
     * Recent channels and pinned channels.
     */
    fun openInChat(channelId: String, threadId: String? = null)

    /** Refreshes the canvas list (iOS `openCanvases`). */
    fun refreshCanvases(force: Boolean = false)

    /**
     * Creates a canvas visible to the workspace (iOS `CanvasEditor.createCanvas`, `POST /canvases`), a confirmed request.
     * Returns the new canvas id, or a failure whose message the card shows.
     */
    suspend fun createCanvas(title: String): Result<String>

    /** Refreshes the personal WApps and the My Agents launchers (iOS `openToolbox` + `refreshPersonalAgentLaunchers`). */
    fun refreshLaunchers(force: Boolean = false)

    /** Opens an HTTPS launcher (WApp or personal agent) as an in-app browser tab (`BrowserModel.launch`). */
    fun launchApp(url: String)

    /** Shows the Toolbox section (Manage apps / Choose apps). */
    fun showToolbox()
}
