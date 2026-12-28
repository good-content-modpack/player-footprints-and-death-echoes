package com.goodcontent.footprintsanddeathechoes.storage

import java.util.UUID

/** Exact (annotation, viewer) index and stable persisted iteration order. */
internal class SeenRecordSet : AbstractMutableCollection<SeenStateRecord>() {
    private val records = LinkedHashMap<Pair<UUID, UUID>, SeenStateRecord>()
    override val size: Int get() = records.size
    override fun add(element: SeenStateRecord): Boolean = records.putIfAbsent(element.annotationId to element.playerId, element) == null
    override fun iterator(): MutableIterator<SeenStateRecord> = records.values.iterator()
    override fun remove(element: SeenStateRecord): Boolean = records.remove(element.annotationId to element.playerId, element)
    fun byKey(annotation: UUID, player: UUID): SeenStateRecord? = records[annotation to player]
    fun replace(element: SeenStateRecord) {
        val key = element.annotationId to element.playerId
        require(key in records)
        records[key] = element
    }
}
