package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.util.TraceShardId

/** Pure server-thread ledger. Queue bytes, pinned dirty bytes, and read-result bytes are distinct. */
internal class TraceAuthorityBudget {
    companion object {
        const val MAX_SHARD_BYTES = 64L * 1024L * 1024L
        const val MIN_QUEUE_BYTES = 2 * MAX_SHARD_BYTES
    }
    private data class Reservation(val bytes: Int, val note: Boolean)
    private val reservations = mutableMapOf<Reservation, Int>()
    private val dirty = linkedMapOf<TraceShardId, Long>()
    private var dirtyBytes = 0L
    private var queueCount = 0
    private var queueBytes = 0L
    private var pendingNotes = 0
    private var borrowedReadBytes = 0L

    fun reserveDirty(id: TraceShardId, projected: Long, maxCount: Int, maxBytes: Long): Boolean {
        val prior = dirty[id]
        // The common pre-mutation path includes any pending positive note delta.
        if (projected < 0 || projected > MAX_SHARD_BYTES || (prior == null && dirty.size >= maxCount)) return false
        val total = dirtyBytes - (prior ?: 0L) + projected
        if (total > maxBytes || total < 0) return false
        dirtyBytes = total
        dirty[id] = projected
        return true
    }
    fun previousDirty(id: TraceShardId): Long? = dirty[id]
    fun restoreDirty(id: TraceShardId, prior: Long?) {
        dirtyBytes -= dirty.remove(id) ?: 0L
        if (prior != null) { dirty[id] = prior; dirtyBytes += prior }
    }
    fun releaseDirty(id: TraceShardId) = restoreDirty(id, null)
    fun dirtySnapshot(): Pair<Int, Long> = dirty.size to dirtyBytes

    fun reserveQueue(bytes: Int, maxCount: Int, maxBytes: Long, note: Boolean = false): Boolean {
        if (bytes < 0 || queueCount >= maxCount) return false
        // Once a note is admitted all ordinary readers and writers leave one worst-case
        // reconciliation result's headroom, not just the snapshot writers.
        val ceiling = if (note || pendingNotes > 0) maxBytes - MAX_SHARD_BYTES else maxBytes
        if (bytes.toLong() > ceiling - queueBytes) return false
        val reservation = Reservation(bytes, note)
        reservations[reservation] = (reservations[reservation] ?: 0) + 1
        queueCount++
        queueBytes += bytes
        if (note) pendingNotes++
        return true
    }
    /** A failed note future has completed; its reserved count slot now owns the reconciliation read. */
    fun borrowNoteRead(bytes: Int, maxBytes: Long): Boolean {
        if (pendingNotes <= 0 || bytes < 0 || bytes.toLong() > maxBytes - queueBytes) return false
        queueBytes += bytes
        borrowedReadBytes += bytes
        return true
    }
    fun releaseBorrowedRead(bytes: Int) {
        check(bytes >= 0 && borrowedReadBytes >= bytes && queueBytes >= bytes)
        borrowedReadBytes -= bytes
        queueBytes -= bytes
    }
    fun releaseQueue(bytes: Int, note: Boolean = false) {
        val reservation = Reservation(bytes, note)
        check(queueCount > 0 && queueBytes - borrowedReadBytes >= bytes && (!note || pendingNotes > 0))
        check(releaseReservation(reservation)) { "queue release does not own that reservation" }
        queueCount--
        queueBytes -= bytes
        if (note) pendingNotes--
    }
    fun resizeQueue(reserved: Int, exact: Int, maxBytes: Long, note: Boolean = false): Boolean {
        require(reserved >= 0 && exact >= 0)
        val original = Reservation(reserved, note)
        if (original !in reservations || queueBytes - borrowedReadBytes < reserved) return false
        val ceiling = if (pendingNotes > 0) maxBytes - MAX_SHARD_BYTES else maxBytes
        val adjusted = queueBytes - reserved + exact
        if (adjusted < borrowedReadBytes || (exact > reserved && adjusted > ceiling)) return false
        check(releaseReservation(original))
        val resized = Reservation(exact, note)
        reservations[resized] = (reservations[resized] ?: 0) + 1
        queueBytes = adjusted
        return true
    }
    private fun releaseReservation(reservation: Reservation): Boolean {
        val count = reservations[reservation] ?: return false
        if (count == 1) reservations.remove(reservation) else reservations[reservation] = count - 1
        return true
    }
    fun queueSnapshot(): Pair<Int, Long> = queueCount to queueBytes
}
