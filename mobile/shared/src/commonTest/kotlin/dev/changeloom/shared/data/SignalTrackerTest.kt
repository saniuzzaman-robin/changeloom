package dev.changeloom.shared.data

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class SignalTrackerTest {
    @Test
    fun coalescesSignalsAndRetainsOnFailure() = runTest {
        var shouldFail = true
        val sent = mutableListOf<List<StorySignal>>()
        val tracker = SignalTracker(maxBatch = 10) { batch ->
            if (shouldFail) throw RuntimeException("offline")
            sent += batch
        }

        tracker.record(1L, opened = true, dwellMs = 5_000)
        tracker.record(1L, dwellMs = 22_000, sourceClicked = true)
        tracker.record(1L, dwellMs = 3_000, shared = true)
        tracker.flush()
        assertEquals(0, sent.size)

        shouldFail = false
        tracker.flush()
        assertEquals(1, sent.size)
        assertEquals(
            listOf(StorySignal(storyId = 1L, opened = true, dwellMs = 22_000, sourceClicked = true, shared = true)),
            sent[0],
        )

        // Second flush is a no-op once sent.
        tracker.flush()
        assertEquals(1, sent.size)
    }
}
