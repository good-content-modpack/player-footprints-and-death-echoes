// SPDX-License-Identifier: AGPL-3.0-or-later
package com.goodcontent.footprintsanddeathechoes.domain

import java.nio.ByteBuffer
import java.util.UUID
import kotlin.math.exp
import net.minecraft.core.BlockPos

/** A stable key within a dimension. Campaign tread and approach marks occupy separate slots. */
internal object TrailField {
    val unordered = UUID(0, 0)
    private val retention = MovementClass.entries.associateWith { movement ->
        val weight = when (movement) {
            MovementClass.SPRINT -> 1.5
            MovementClass.SNEAK -> 0.25
            MovementClass.JUMP_LANDING -> 1.05
            else -> 1.0
        }
        exp(-weight / 7.0)
    }

    fun accumulate(previous: Float, movement: MovementClass): Float {
        val remaining = (1.0 - previous) * retention.getValue(movement)
        return if (remaining < 1.0 / 1024) 1f else (1.0 - remaining).toFloat()
    }

    fun id(owner: UUID, support: BlockPos, kind: TraceKind = TraceKind.FOOTPRINT): UUID {
        val source = CampaignSource.of(owner)
        val slot = if (source == null || source == CampaignSource.MEMBER) owner
            else CampaignSource.STEP.idFor(requireNotNull(CampaignSource.forceOf(owner)))
        return UUID.nameUUIDFromBytes(ByteBuffer.allocate(28).putLong(slot.mostSignificantBits)
            .putLong(slot.leastSignificantBits).putLong(support.asLong()).putInt(kind.ordinal).array())
    }

    fun merge(old: FootTrace?, next: FootTrace): FootTrace {
        if (old != null && old.createdAt > next.createdAt && CampaignSource.of(next.sourcePlayerInternal) != null) return old
        if (next.kind != TraceKind.FOOTPRINT || CampaignSource.of(next.sourcePlayerInternal) != null) return next
        val prior = old?.takeIf { it.support == next.support && it.surviving }
        if (prior != null && prior.strength >= 1f) return prior
        return next.copy(strength = accumulate(prior?.strength ?: 0f, next.movementClass))
    }
}
