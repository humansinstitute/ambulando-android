package studio.otherstuff.ambulando.app.ui.onboarding

import studio.otherstuff.ambulando.core.transport.InstanceConnection
import studio.otherstuff.ambulando.core.transport.TowerOrigin
import studio.otherstuff.ambulando.core.transport.WorkspaceConnection

/** What a pasted, scanned or imported string is, decided locally with no network call. */
sealed interface ConnectionIntake {
    data object Empty : ConnectionIntake
    /** Still being typed or not an address yet. Nothing is wrong enough to report. */
    data object Incomplete : ConnectionIntake
    data class Instance(val code: InstanceConnection) : ConnectionIntake
    data class Workspace(val code: WorkspaceConnection) : ConnectionIntake
    data class Address(val origin: TowerOrigin) : ConnectionIntake
    data class Invalid(val message: String) : ConnectionIntake

    /** The route the code asks for first; explicit alternatives are listed by [modes]. Never changes without a tap. */
    val preferred: String? get() = when (this) { is Instance -> code.preferred; is Workspace -> code.preferred; else -> null }
    val modes: List<String> get() = when (this) { is Instance -> code.modes; is Workspace -> code.modes; else -> emptyList() }
    fun origin(mode: String): TowerOrigin? = when (this) { is Instance -> code.origin(mode); is Workspace -> code.origin(mode); is Address -> origin; else -> null }
    /** Codes get a confirmation card; an address goes straight to Continue. */
    val isCode: Boolean get() = this is Instance || this is Workspace
}

const val INSTANCE_CODE_INVALID = "This connection code isn't valid or isn't supported. Check where you copied it from."
const val WORKSPACE_CODE_INVALID = "This workspace code isn't valid or isn't supported. Check where you copied it from."

fun classifyConnectionInput(input: String): ConnectionIntake {
    val text = input.trim()
    if (text.isEmpty()) return ConnectionIntake.Empty
    if (text.startsWith("nstack:instance:")) return runCatching { ConnectionIntake.Instance(InstanceConnection.parse(text)) }
        .getOrElse { ConnectionIntake.Invalid(INSTANCE_CODE_INVALID) }
    if (text.startsWith("nstack:workspace:")) return runCatching { ConnectionIntake.Workspace(WorkspaceConnection.parse(text)) }
        .getOrElse { ConnectionIntake.Invalid(WORKSPACE_CODE_INVALID) }
    // A partial code is shown as an error only once it is long enough to be a whole one.
    if (text.startsWith("nstack:")) return if (text.length > 24) ConnectionIntake.Invalid(INSTANCE_CODE_INVALID) else ConnectionIntake.Incomplete
    return runCatching { ConnectionIntake.Address(TowerOrigin(text)) }.getOrElse { ConnectionIntake.Incomplete }
}

fun routeLabel(mode: String) = if (mode == "fips") "FIPS" else mode.uppercase()

/** The server named for people: its host, or a short identity for a mesh-only address. */
fun serverLabel(origin: TowerOrigin): String =
    if (origin.isFips) "NStack ${shortNpub(origin.host.removeSuffix(".fips"))}" else origin.host + (origin.port?.let { ":$it" } ?: "")

/** The route sentence on the confirmation card. */
fun routeSummary(mode: String, preferred: String?, modes: List<String>): String =
    "Connecting over ${routeLabel(mode)}" + when {
        modes.size < 2 -> ""
        mode == preferred -> " (preferred by this code)"
        else -> " (your choice instead of ${routeLabel(preferred ?: "")})"
    }
