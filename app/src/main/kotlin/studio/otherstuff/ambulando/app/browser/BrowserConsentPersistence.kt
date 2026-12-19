package studio.otherstuff.ambulando.app.browser

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.util.UUID
import studio.otherstuff.ambulando.core.browser.NIP07Grant
import studio.otherstuff.ambulando.core.browser.NIP07Grants
import studio.otherstuff.ambulando.core.browser.siteHash

/** Tiny local capability store. Synchronous commit orders grant/revoke writes before returning to the broker. */
class BrowserConsentPersistence(
    context: Context,
    accountNpub: String,
    private val commit: (SharedPreferences.Editor) -> Boolean = { it.commit() },
) {
    private val preferences = context.getSharedPreferences("browser-operation-consent", Context.MODE_PRIVATE)
    private val key = "${NIP07Grants.STATE_KEY}:$accountNpub"
    private val journal = File(context.noBackupFilesDir, "browser-revoke-" + siteHash(key.toByteArray()))
    private fun stored() = NIP07Grants.decode(preferences.getString(key, null))

    fun load(): Set<NIP07Grant> = stored().filterNot { grant ->
        grant.scope != null && File(journal, grant.scope).exists()
    }.toSet()

    fun save(grants: Set<NIP07Grant>) {
        // A failed SharedPreferences commit can still change the in-memory preferences.
        // Leave a per-installation tombstone across process death until a durable rewrite.
        val removed = (stored() - grants).mapNotNull { it.scope }.toSet()
        for (scope in removed) {
            journal.mkdirs()
            runCatching { File(journal, scope).createNewFile() }
        }
        val editor = preferences.edit().putString(key, NIP07Grants.encode(grants))
        // Force a disk write on retry even when the preferences cache already matches.
        editor.putString("$key:write", UUID.randomUUID().toString())
        check(commit(editor)) { "Browser permission could not be saved" }
        journal.listFiles()?.forEach { it.delete() }
    }
}
