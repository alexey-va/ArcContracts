package ru.arc.contracts

import ru.arc.contracts.ContractWeeklyLeaderboardGui.Loaded
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import java.util.concurrent.CompletableFuture

/** One main-thread publication per plugin generation. A desk, page or click never starts a read. */
internal class ContractWeeklyLeaderboardCache(
    private val load: (Loaded?) -> CompletableFuture<Loaded>,
    private val now: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    data class Current(val loaded: Loaded? = null, val failed: Boolean = false)

    private val tasks = LifecycleTaskScope()
    private var latest = Current()
    private var week: Long? = null
    private var nextRefreshAt = 0L
    private var pending: CompletableFuture<Loaded>? = null

    fun start() {
        // Admission opens at the end of startup. Check the clock once a second so a Monday
        // change does not wait out the previous week's remaining five-minute interval.
        tasks.runTimer(1L, 20L) { refreshIfDue() }
    }

    fun current(): Current = if (week == ContractRotation.weekStart(now())) latest else Current()

    private fun refreshIfDue() {
        val time = now()
        val target = ContractRotation.weekStart(time)
        if (pending != null || (target == week && time < nextRefreshAt)) return
        if (target != week) latest = Current()
        week = target
        nextRefreshAt = time + 300_000L
        val token = tasks.token()
        val request = try {
            load(latest.loaded)
        } catch (failure: Exception) {
            CompletableFuture.failedFuture(failure)
        }
        pending = request
        request.whenCompleteSync(tasks, token) { loaded, failure ->
            pending = null
            if (target != ContractRotation.weekStart(now())) {
                refreshIfDue()
            } else if (failure != null || loaded?.leaderboard?.weekStartsAt != target) {
                if (!latest.failed) ContractsRuntime.logWarning("Contract weekly leaderboard refresh failed", failure)
                latest = latest.copy(failed = true)
            } else {
                latest = Current(loaded)
            }
        }
    }

    override fun close() {
        tasks.close()
        pending?.cancel(false)
        pending = null
        latest = Current()
    }
}
