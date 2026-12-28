package com.goodcontent.footprintsanddeathechoes.server

import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.storage.NoteMutationResult

internal class VisualFixtureAdmission<T>(private val waitTicks: Int) {
    private var pending: Pair<T, Int>? = null
    fun schedule(owner: T, tick: Int) {
        if (pending?.first === owner) return
        pending = owner to (tick + waitTicks)
    }
    fun cancel(owner: T) { if (pending?.first === owner) pending = null }
    fun poll(tick: Int, stillOwned: (T) -> Boolean, ready: (T) -> Boolean, expired: (T) -> Unit, run: (T) -> Unit) {
        val (owner, deadline) = pending ?: return
        if (!stillOwned(owner)) { pending = null; return }
        if (tick - deadline >= 0) { pending = null; expired(owner); return }
        if (!ready(owner)) return
        pending = null // never rerun a seed that already started mutating
        run(owner)
    }
}

internal fun nextFixtureRevision(prior: TraceAnnotation?): Int = Math.addExact(prior?.revision ?: 0, 1)

/** No transition receipt until the exact new note and, if present, the prior scene's removal both commit. */
internal fun commitVisualFixtureTransition(
    next: TraceAnnotation,
    old: TraceAnnotation?,
    active: () -> Boolean,
    publish: ((NoteMutationResult) -> Unit) -> NoteMutationResult,
    remove: (TraceAnnotation, (NoteMutationResult) -> Unit) -> NoteMutationResult,
    complete: (Boolean) -> Unit,
) {
    fun receive(result: NoteMutationResult, committed: (NoteMutationResult.Committed) -> Unit) {
        when (result) {
            is NoteMutationResult.Pending -> Unit
            is NoteMutationResult.Indeterminate -> if (result.terminal) complete(false)
            is NoteMutationResult.Rejected -> complete(false)
            is NoteMutationResult.Committed -> if (active()) committed(result) else complete(false)
        }
    }
    fun onPublish(result: NoteMutationResult) = receive(result) { saved ->
        if (saved.annotationId != next.id || saved.revision != next.revision || saved.annotation == null) complete(false)
        else if (old == null) complete(true)
        else {
            val onRemove: (NoteMutationResult) -> Unit = { deletion ->
                receive(deletion) { retired ->
                    complete(retired.annotationId == old.id && retired.revision == old.revision && retired.annotation == null)
                }
            }
            onRemove(remove(old, onRemove))
        }
    }
    onPublish(publish(::onPublish))
}
