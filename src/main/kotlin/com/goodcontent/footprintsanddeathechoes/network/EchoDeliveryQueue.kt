package com.goodcontent.footprintsanddeathechoes.network

import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException

internal data class DeathEchoKey(val id: String, val createdAt: Long)
internal data class NoteEchoKey(val id: String, val revision: Int)

internal sealed interface NoteEchoRead<out T> {
    data class Observed<T>(val value: T?) : NoteEchoRead<T>
    data object Loading : NoteEchoRead<Nothing>
    data object Unavailable : NoteEchoRead<Nothing>
}

internal inline fun <T> readNoteEcho(read: () -> T?, unexpected: (RuntimeException) -> Unit): NoteEchoRead<T> = try {
    NoteEchoRead.Observed(read())
} catch (error: TraceReadUnavailableException) {
    if (error.status == ShardRead.Loading) NoteEchoRead.Loading else NoteEchoRead.Unavailable
} catch (error: RuntimeException) {
    unexpected(error)
    NoteEchoRead.Unavailable
}

/** Queue only explicitly advertised versions; retaining an advertisement does not enqueue it twice. */
internal class EchoDeliveryQueue<K>(private val maximum: Int, private val automatic: Boolean) {
    private var advertised = emptySet<K>()
    private val pending = linkedSetOf<K>()
    private val sent = mutableSetOf<K>()
    private val retryAt = mutableMapOf<K, Long>()

    fun advertise(keys: Collection<K>) {
        advertised = keys.toSet()
        pending.retainAll(advertised)
        sent.retainAll(advertised)
        retryAt.keys.retainAll(advertised)
    }

    fun offer(key: K): Boolean {
        if (key !in advertised || key in sent || pending.size >= maximum) return false
        return pending.add(key)
    }

    fun next(now: Long): K? = if (automatic) advertised.firstOrNull { it !in sent && now >= (retryAt[it] ?: Long.MIN_VALUE) }
        else pending.firstOrNull { now >= (retryAt[it] ?: Long.MIN_VALUE) }
    fun release(key: K) { pending.remove(key); retryAt.remove(key) }
    fun complete(key: K) { release(key); if (key in advertised) sent.add(key) }
    fun retry(key: K, due: Long) { if (key in advertised) retryAt[key] = due }
}
