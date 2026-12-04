package studio.otherstuff.ambulando.app.fips.bundled

/** Serializes publication with synchronous revocation, independently of blocked native startup. */
internal class FipsStartFence {
    private var valid = true
    @Synchronized fun active() = valid
    @Synchronized fun invalidate(revoke: () -> Unit) { valid = false; revoke() }
    @Synchronized fun publish(action: () -> Unit): Boolean {
        if (!valid) return false
        action()
        return true
    }
}
