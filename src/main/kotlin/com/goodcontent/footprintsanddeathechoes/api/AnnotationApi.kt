package com.goodcontent.footprintsanddeathechoes.api

import com.goodcontent.footprintsanddeathechoes.domain.AnnotationViewResult
import com.goodcontent.footprintsanddeathechoes.domain.EchoMutation
import com.goodcontent.footprintsanddeathechoes.storage.NoteMutationResult
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.Level
import java.util.UUID

/**
 * Submit note mutations on the owning server thread, with a unique request ID for the edit.
 * A synchronous [NoteMutationResult.Rejected] was not admitted and will not invoke completion.
 * [NoteMutationResult.Pending] means staged, not saved. Inspect the ordered server-thread
 * completion stream for this request: the callback is not one-shot. A nonterminal
 * [NoteMutationResult.Indeterminate] preserves the request as pending, and may later resolve.
 * A terminal `Indeterminate` says that the outcome is unknown even though there will be no more
 * callbacks. Do not submit a new request to replay either indeterminate result; inspect current
 * archive state before deciding what to do. Only [NoteMutationResult.Committed] announces
 * durable publication, and [NoteMutationResult.Rejected] is a terminal refusal.
 */
interface AnnotationApi {
    fun annotationsWithin(level: Level, boundsMin: BlockPos, boundsMax: BlockPos, viewer: Player?): AnnotationViewResult

    fun submitCreate(level: ServerLevel, viewer: Player, requestId: UUID, target: BlockPos,
                     text: String, icon: String, color: Int, echo: ByteArray?,
                     completion: (NoteMutationResult) -> Unit): NoteMutationResult

    fun submitUpdate(level: ServerLevel, viewer: Player, requestId: UUID, id: UUID, expectedRevision: Int,
                     text: String, icon: String, color: Int, mutation: EchoMutation, echo: ByteArray?,
                     completion: (NoteMutationResult) -> Unit): NoteMutationResult

    fun submitDelete(level: ServerLevel, viewer: Player, requestId: UUID, id: UUID, expectedRevision: Int,
                     completion: (NoteMutationResult) -> Unit): NoteMutationResult
}
