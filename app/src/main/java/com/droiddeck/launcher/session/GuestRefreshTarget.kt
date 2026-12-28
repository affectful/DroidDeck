package com.droiddeck.launcher.session

/**
 * Tracks the guest (gamescope/Steam) refresh and frame-rate target while ignoring
 * echoes caused by DroidDeck temporarily changing the host display mode for [ContentCadence].
 */
class GuestRefreshTarget(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class Snapshot(val refresh: Int, val frameRate: Int)

    @Volatile
    var refresh: Int = 0
        private set

    @Volatile
    var frameRate: Int = 0
        private set

    private var ownerId: Int = 0
    private var cadenceRefreshHz: Int = 0
    private var echoSeen: Boolean = false
    private var graceRefreshHz: Int = 0
    private var graceUntilMs: Long = 0L
    private var graceEchoSeen: Boolean = false
    private var graceOwnerId: Int = 0
    private var graceUnifiedLimiter: Boolean = false
    private var hasWithdrawnSnapshot: Boolean = false
    private var withdrawnRefresh: Int = 0
    private var withdrawnFrameRate: Int = 0
    private var pendingWithdrawal: Boolean = false
    private var pendingWithdrawalFrameRate: Int = 0
    private var pendingWithdrawalAtMs: Long = 0L

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(refresh, frameRate)

    @Synchronized
    fun notePanelTarget(cadenceActive: Boolean, selectedHz: Int, baseHz: Int) {
        val now = clock()
        expireGrace(now)
        if (cadenceActive && selectedHz > 0 && selectedHz != baseHz) {
            if (cadenceRefreshHz != selectedHz) {
                if (cadenceRefreshHz > 0) {
                    enterGrace(
                        hz = cadenceRefreshHz,
                        untilMs = now + ECHO_GRACE_MS,
                        seen = echoSeen,
                        originOwner = ownerId,
                        unified = isUnifiedLimiter(),
                    )
                } else if (graceRefreshHz == selectedHz) {
                    clearGrace()
                }
                cadenceRefreshHz = selectedHz
                echoSeen = false
            }
        } else if (cadenceRefreshHz > 0) {
            enterGrace(
                hz = cadenceRefreshHz,
                untilMs = now + ECHO_GRACE_MS,
                seen = echoSeen,
                originOwner = ownerId,
                unified = isUnifiedLimiter(),
            )
            cadenceRefreshHz = 0
            echoSeen = false
        }
    }

    /**
     * Records a guest target update from gamescope/Steam.
     * [owner] identifies the Wayland resource sending the request (`0` when the owning
     * resource was destroyed).
     * Returns true when [refresh] or [frameRate] changed, or when the user explicitly
     * re-selected the pre-cadence rate while a cadence override was active.
     */
    @Synchronized
    fun update(newRefresh: Int, newFrameRate: Int, owner: Int = DEFAULT_OWNER): Boolean {
        val now = clock()
        expireGrace(now)
        if (owner == OWNER_DESTROYED) {
            val changed = refresh != 0 || frameRate != 0
            refresh = 0
            frameRate = 0
            ownerId = 0
            clearCadenceTracking()
            clearPendingWithdrawal()
            return changed
        }
        val cleanRefresh = newRefresh.coerceAtLeast(0)
        val cleanFrameRate = newFrameRate.coerceAtLeast(0)
        var flushedWithdrawal = false
        if (pendingWithdrawal && now >= pendingWithdrawalAtMs) {
            flushedWithdrawal = applyPendingWithdrawal(now)
        }
        val ownerChanged = ownerId != 0 && owner != ownerId
        if (!ownerChanged) {
            if (isZeroRefreshEcho(cleanRefresh, cleanFrameRate, owner)) {
                if (cleanRefresh == refresh && cleanFrameRate == frameRate) {
                    clearPendingWithdrawal()
                    if (cleanRefresh == 0 && cleanFrameRate == 0) {
                        if (graceRefreshHz > 0 && graceOwnerId == 0) graceOwnerId = ownerId
                        ownerId = 0
                    }
                    if (cadenceRefreshHz == 0 && graceRefreshHz > 0 && graceEchoSeen) {
                        clearGrace()
                    }
                    return flushedWithdrawal
                }
                if (!pendingWithdrawal || pendingWithdrawalFrameRate != cleanFrameRate) {
                    pendingWithdrawal = true
                    pendingWithdrawalFrameRate = cleanFrameRate
                    pendingWithdrawalAtMs = now + WITHDRAWAL_DEFER_MS
                }
                return flushedWithdrawal
            }
            if (isCadenceRateEcho(cleanRefresh, cleanFrameRate, owner)) {
                clearPendingWithdrawal()
                if (cadenceRefreshHz > 0 && cleanRefresh == cadenceRefreshHz) echoSeen = true
                if (graceRefreshHz > 0 && cleanRefresh == graceRefreshHz &&
                    (graceOwnerId == 0 || owner == graceOwnerId)
                ) {
                    graceEchoSeen = true
                    if (hasWithdrawnSnapshot) {
                        refresh = withdrawnRefresh
                        frameRate = withdrawnFrameRate
                        ownerId = if (refresh > 0 || frameRate > 0) owner else 0
                        clearWithdrawnSnapshot()
                        return true
                    }
                }
                return flushedWithdrawal
            }
        }
        clearPendingWithdrawal()
        if (cleanRefresh == refresh && cleanFrameRate == frameRate) {
            ownerId = if (cleanRefresh > 0 || cleanFrameRate > 0) owner else 0
            if (cadenceRefreshHz > 0 && (echoSeen || ownerChanged)) {
                clearCadenceTracking()
                return true
            }
            if (cadenceRefreshHz == 0 && graceRefreshHz > 0 && (graceEchoSeen || ownerChanged)) {
                clearGrace()
            }
            return flushedWithdrawal
        }
        refresh = cleanRefresh
        frameRate = cleanFrameRate
        ownerId = if (cleanRefresh > 0 || cleanFrameRate > 0) owner else 0
        clearCadenceTracking()
        return true
    }

    @Synchronized
    fun pendingWithdrawalDelayMs(): Long? {
        if (!pendingWithdrawal) return null
        return (pendingWithdrawalAtMs - clock()).coerceAtLeast(1L)
    }

    @Synchronized
    fun flushPendingWithdrawal(): Boolean {
        val now = clock()
        expireGrace(now)
        if (!pendingWithdrawal || now < pendingWithdrawalAtMs) return false
        return applyPendingWithdrawal(now)
    }

    private fun applyPendingWithdrawal(now: Long): Boolean {
        val prevRefresh = refresh
        val prevFrameRate = frameRate
        val prevOwner = ownerId
        val wasUnified = isUnifiedLimiter()
        val targetFrameRate = pendingWithdrawalFrameRate
        val changed = prevRefresh != 0 || prevFrameRate != targetFrameRate
        refresh = 0
        frameRate = targetFrameRate
        if (targetFrameRate == 0) ownerId = 0
        if (cadenceRefreshHz > 0) {
            enterGrace(
                hz = cadenceRefreshHz,
                untilMs = now + ECHO_GRACE_MS,
                seen = echoSeen,
                originOwner = prevOwner,
                unified = wasUnified,
            )
            cadenceRefreshHz = 0
            echoSeen = false
        } else if (graceRefreshHz > 0) {
            if (graceOwnerId == 0) graceOwnerId = prevOwner
            if (wasUnified) graceUnifiedLimiter = true
        }
        if (graceRefreshHz > 0 && changed) {
            hasWithdrawnSnapshot = true
            withdrawnRefresh = prevRefresh
            withdrawnFrameRate = prevFrameRate
        }
        clearPendingWithdrawal()
        return changed
    }

    private fun isUnifiedLimiter(): Boolean = frameRate > 0 && frameRate == refresh

    private fun enterGrace(
        hz: Int,
        untilMs: Long,
        seen: Boolean,
        originOwner: Int,
        unified: Boolean,
    ) {
        graceRefreshHz = hz
        graceUntilMs = untilMs
        graceEchoSeen = seen
        graceOwnerId = originOwner
        graceUnifiedLimiter = unified
        clearWithdrawnSnapshot()
    }

    private fun clearWithdrawnSnapshot() {
        hasWithdrawnSnapshot = false
        withdrawnRefresh = 0
        withdrawnFrameRate = 0
    }

    private fun clearGrace() {
        graceRefreshHz = 0
        graceUntilMs = 0L
        graceEchoSeen = false
        graceOwnerId = 0
        graceUnifiedLimiter = false
        clearWithdrawnSnapshot()
    }

    private fun clearCadenceTracking() {
        cadenceRefreshHz = 0
        echoSeen = false
        clearGrace()
    }

    private fun clearPendingWithdrawal() {
        pendingWithdrawal = false
        pendingWithdrawalFrameRate = 0
        pendingWithdrawalAtMs = 0L
    }

    private fun isZeroRefreshEcho(newRefresh: Int, newFrameRate: Int, owner: Int): Boolean {
        if (newRefresh != 0) return false
        val active = cadenceRefreshHz
        val grace = graceRefreshHz
        val matchesActive = active > 0
        val matchesGrace = grace > 0 && (graceOwnerId == 0 || owner == graceOwnerId)
        if (!matchesActive && !matchesGrace) return false
        val unified = isUnifiedLimiter()
        if (newFrameRate == frameRate) return true
        if (newFrameRate <= 0) return false
        return (matchesActive && unified && newFrameRate == active) ||
            (matchesGrace && (unified || graceUnifiedLimiter) && newFrameRate == grace)
    }

    private fun isCadenceRateEcho(newRefresh: Int, newFrameRate: Int, owner: Int): Boolean {
        if (newRefresh <= 0) return false
        val matchesActive = cadenceRefreshHz > 0 && newRefresh == cadenceRefreshHz
        val matchesGrace = graceRefreshHz > 0 && newRefresh == graceRefreshHz &&
            (graceOwnerId == 0 || owner == graceOwnerId)
        if (!matchesActive && !matchesGrace) return false
        val unified = isUnifiedLimiter()
        if (newFrameRate == frameRate) return true
        return newFrameRate == newRefresh &&
            ((matchesActive && unified) || (matchesGrace && (unified || graceUnifiedLimiter)))
    }

    private fun expireGrace(now: Long) {
        if (graceRefreshHz > 0 && now >= graceUntilMs) {
            clearGrace()
        }
    }

    companion object {
        const val ECHO_GRACE_MS = 2_500L
        const val WITHDRAWAL_DEFER_MS = 500L
        const val OWNER_DESTROYED = 0
        const val DEFAULT_OWNER = 1
    }
}
