package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.storage.NoteMutationResult
import com.goodcontent.footprintsanddeathechoes.storage.NoteRejectReason

// A synchronous failure can unwind through several nested awaitNote calls.
internal fun onceOnServerThread(close: () -> Unit): () -> Unit {
    var closed = false
    return {
        if (!closed) {
            closed = true
            close()
        }
    }
}

internal fun checkDuplicate(
    close: () -> Unit,
    nextTick: (String, () -> Unit) -> Unit,
    assertTrue: (Boolean, String) -> Unit,
    submit: () -> NoteMutationResult,
    settled: () -> Unit,
) {
    fun poll(remaining: Int) {
        // A deferred poll no longer has the originating awaitNote catch on its stack.
        try {
            val duplicate = submit()
            if (duplicate == NoteMutationResult.Rejected(NoteRejectReason.BUSY)
                || duplicate == NoteMutationResult.Rejected(NoteRejectReason.STORAGE_UNAVAILABLE)) {
                assertTrue(remaining > 0, "archive did not settle before duplicate check: $duplicate")
                nextTick("duplicate note: $duplicate") { poll(remaining - 1) }
                return
            }
            assertTrue(duplicate == NoteMutationResult.Rejected(NoteRejectReason.TARGET_BUSY),
                "one creator may only have one note per block: $duplicate")
            settled()
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }
    poll(180)
}
