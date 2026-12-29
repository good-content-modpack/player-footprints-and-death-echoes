package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.storage.NoteMutationResult
import com.goodcontent.footprintsanddeathechoes.storage.NoteRejectReason

// Run before opening the real fixture. Deliver each retry on a fresh stack, without
// ArchivePoll's clock: exhaustion must clean up even if the deadline never fires.
internal fun verifyDuplicatePollOwnership() {
    fun exercise(
        pending: NoteRejectReason, retries: Int,
        terminal: () -> NoteRejectReason, callbackFailure: Boolean = false,
        schedulingFailure: Throwable? = null,
    ): Throwable? {
        var closes = 0
        val close = onceOnServerThread { closes++ }
        var queued: (() -> Unit)? = null
        var calls = 0
        var settled = false
        val failure = runCatching {
            checkDuplicate(close, { _, action ->
                check(queued == null)
                if (calls == 2 && schedulingFailure != null) throw schedulingFailure
                queued = action
            }, { valid, message -> if (!valid) throw AssertionError(message) }, {
                check(closes == 0 && calls <= 180)
                NoteMutationResult.Rejected(if (calls++ < retries) pending else terminal())
            }) {
                check(closes == 0)
                settled = true
                if (callbackFailure) {
                    close() // Simulate a nested awaitNote unwinding through poll.
                    error("nested callback")
                }
            }
            while (true) {
                val next = queued ?: break
                queued = null
                next()
            }
        }.exceptionOrNull()
        check(queued == null && calls == minOf(retries + 1, 181))
        check(settled == (failure == null || callbackFailure))
        if (failure == null) {
            check(closes == 0) // Ownership passed to the asynchronous update/delete chain.
            close()
        }
        check(closes == 1)
        return failure
    }

    for (pending in listOf(NoteRejectReason.BUSY, NoteRejectReason.STORAGE_UNAVAILABLE)) {
        val exhausted = exercise(pending, 181, { error("unexpected extra poll") })
        check(exhausted is AssertionError && exhausted.message!!.startsWith("archive did not settle"))
        check(exercise(pending, 180, { NoteRejectReason.TARGET_BUSY }) == null)
    }
    val wrong = exercise(NoteRejectReason.BUSY, 1, { NoteRejectReason.STORAGE_CAPACITY })
    check(wrong is AssertionError && wrong.message!!.startsWith("one creator may only have one note"))
    val thrown = IllegalStateException("submit")
    check(exercise(NoteRejectReason.BUSY, 1, { throw thrown }) === thrown)
    val refused = IllegalStateException("reschedule")
    check(exercise(NoteRejectReason.BUSY, 1, { NoteRejectReason.BUSY }, schedulingFailure = refused) === refused)
    check(exercise(NoteRejectReason.BUSY, 1, { NoteRejectReason.TARGET_BUSY }, true)?.message == "nested callback")
}
