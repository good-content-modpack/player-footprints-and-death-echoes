package com.goodcontent.footprintsanddeathechoes.storage

import com.goodcontent.footprintsanddeathechoes.domain.TraceSupport
import com.goodcontent.footprintsanddeathechoes.util.TraceShardId
import net.minecraft.core.BlockPos
import java.util.UUID

internal data class SeenStateRecord(val annotationId: UUID, val playerId: UUID, val highestRevision: Int)

internal fun shouldPruneInvalidSupport(
    support: TraceSupport,
    isChunkLoaded: (BlockPos) -> Boolean,
    isValid: (TraceSupport) -> Boolean,
): Boolean = isChunkLoaded(support.position) && !isValid(support)

internal data class StorageOutageFrontier(
    val rejectedCaptures: Long,
    val rejectedAnnotations: Long,
    val affectedShards: Set<TraceShardId>,
    val deferredByKind: Map<Kind, Long> = emptyMap(),
    val writeAdmissionPaused: Boolean = false,
) {
    enum class Kind { CAPTURE, ANNOTATION, EVENT_REMOVAL, EROSION, SEEN_STATE, READ }
}

internal object StorageOutageStatus {
    fun format(frontier: StorageOutageFrontier): String {
        val regions = frontier.affectedShards.size
        val history = "historical rejections: captures=${frontier.rejectedCaptures} annotations=${frontier.rejectedAnnotations}"
        if (regions == 0 && !frontier.writeAdmissionPaused) return "no active storage outage; $history"
        val paused = if (frontier.writeAdmissionPaused) "; write admission is paused" else ""
        return "active storage outage: affected regions=$regions$paused; $history; " +
            "unsaved footprints may be lost on crash; unavailable archive data must not be treated as empty"
    }
}
