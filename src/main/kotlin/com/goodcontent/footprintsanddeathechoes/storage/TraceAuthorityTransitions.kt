package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.util.TraceShardId
import java.util.UUID

/** First reads and retries both preserve existing live authority and register only what actually fits. */
internal fun admitPresentShard(
    loaded: MutableMap<TraceShardId, TraceShardState>, id: TraceShardId, incoming: TraceShardState,
    makeRoom: (TraceShardId) -> Boolean, accepted: (TraceShardId, TraceShardState) -> Unit,
): ShardRead.Present<TraceShardState>? {
    loaded[id]?.let { return ShardRead.Present(it) }
    if (!makeRoom(id)) return null
    loaded[id] = incoming
    accepted(id, incoming)
    return ShardRead.Present(incoming)
}

/** Pure transitions used by the server-thread manager; no worker may apply live authority. */
internal enum class NoteRecoveryDecision { COMMITTED, RETRY_EXACT, CONFLICT, INDETERMINATE }

internal fun classifyNoteRecovery(
    observed: ShardRead<TraceShardState>, noteId: UUID, requestId: UUID,
    proposedRevision: Long, previouslyPublished: Boolean,
): NoteRecoveryDecision = when (observed) {
    is ShardRead.Present -> when {
        observed.value.archiveRevision() == proposedRevision &&
            observed.value.noteReceipts[noteId] == requestId -> NoteRecoveryDecision.COMMITTED
        observed.value.archiveRevision() >= proposedRevision ||
            observed.value.noteReceipts[noteId] == requestId -> NoteRecoveryDecision.CONFLICT
        else -> NoteRecoveryDecision.RETRY_EXACT
    }
    ShardRead.Absent -> if (previouslyPublished) NoteRecoveryDecision.INDETERMINATE else NoteRecoveryDecision.RETRY_EXACT
    else -> NoteRecoveryDecision.INDETERMINATE
}

/** Finish admitting owned dirty snapshots before stopping the worker, even if the caller was interrupted. */
internal fun drainArchiveBeforeShutdown(deadlineNanos: Long, now: () -> Long = System::nanoTime,
                                       pause: () -> Unit = { Thread.sleep(20) }, step: () -> Boolean): Boolean {
    var interrupted = Thread.interrupted()
    try {
        while (deadlineNanos - now() > 0) {
            if (step()) return true
            try { pause() } catch (_: InterruptedException) { interrupted = true }
        }
        return false
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

internal fun snapshotCompletionClearsDirty(capturedGeneration: Long, currentGeneration: Long, published: Boolean): Boolean =
    published && capturedGeneration == currentGeneration

internal fun pauseAfterRejectedCapture(wasPaused: Boolean, loadedAuthority: Boolean): Boolean =
    wasPaused || loadedAuthority

internal fun mayStartNoteRecovery(hasRead: Boolean, currentWindow: Long, nextRecoveryWindow: Long): Boolean =
    !hasRead && currentWindow >= nextRecoveryWindow

internal fun shouldSubmitLatestSnapshot(dirty: Boolean, inflight: Boolean, stagedNote: Boolean, conflict: Boolean): Boolean =
    dirty && !inflight && !stagedNote && !conflict

internal fun canStageShard(pendingShards: Collection<com.goodcontent.footprintsanddeathechoes.util.TraceShardId>,
                           shard: com.goodcontent.footprintsanddeathechoes.util.TraceShardId, inflightWrite: Boolean): Boolean =
    shard !in pendingShards && !inflightWrite

internal fun canReopenAdmission(conflicts: Int, unavailable: Int, failedWrites: Int, pendingNotes: Int,
                                pendingWrites: Int, dirty: Int, capacityAvailable: Boolean): Boolean =
    conflicts == 0 && unavailable == 0 && failedWrites == 0 && pendingNotes == 0 && pendingWrites == 0 &&
        dirty == 0 && capacityAvailable
