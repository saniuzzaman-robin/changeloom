package dev.changeloom.shared.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Coalesces per-story engagement signals (real opens, dwell time, source clicks, shares) and sends
 * them in bounded batches. Failed batches stay queued for the next [flush].
 */
class SignalTracker(
    private val maxBatch: Int = ChangeloomApi.MAX_SIGNAL_IDS,
    private val send: suspend (List<StorySignal>) -> Unit,
) {
    private val mutex = Mutex()
    private val pending = LinkedHashMap<Long, StorySignal>()

    suspend fun record(
        storyId: Long,
        opened: Boolean = false,
        dwellMs: Int = 0,
        sourceClicked: Boolean = false,
        shared: Boolean = false,
    ) {
        val clampedDwell = dwellMs.coerceIn(0, MAX_DWELL_MS)
        if (!opened && clampedDwell == 0 && !sourceClicked && !shared) return
        mutex.withLock {
            val prev = pending[storyId]
            pending[storyId] = StorySignal(
                storyId = storyId,
                opened = (prev?.opened == true || opened).takeIf { it },
                dwellMs = maxOf(prev?.dwellMs ?: 0, clampedDwell).takeIf { it > 0 },
                sourceClicked = (prev?.sourceClicked == true || sourceClicked).takeIf { it },
                shared = (prev?.shared == true || shared).takeIf { it },
            )
        }
    }

    /** Sends everything queued, [maxBatch] signals per call. Stops at the first failure and keeps unsent signals. */
    suspend fun flush() = mutex.withLock {
        while (pending.isNotEmpty()) {
            val batch = pending.values.take(maxBatch)
            try {
                send(batch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@withLock
            }
            batch.forEach { pending.remove(it.storyId) }
        }
    }

    /** Flushes every [intervalMillis] until cancelled. */
    suspend fun run(intervalMillis: Long): Nothing {
        while (true) {
            delay(intervalMillis)
            flush()
        }
    }

    companion object {
        const val MAX_DWELL_MS = 300_000
    }
}
