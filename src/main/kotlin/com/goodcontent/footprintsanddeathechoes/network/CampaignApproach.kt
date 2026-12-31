package com.goodcontent.footprintsanddeathechoes.network

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.network.FriendlyByteBuf

/** Independent of FootTrace: no fabricated player, foot traffic, or discovery events. */
data class CampaignMark(val feet: BlockPos, val forward: Direction, val kind: Kind) {
    init { require(forward.axis.isHorizontal) { "campaign mark direction must be horizontal" } }
    enum class Kind { STEP, ORIGIN, SPAWN }
}

data class CampaignApproach(val createdAt: Long, val marks: List<CampaignMark>) {
    init {
        require(createdAt >= 0 && marks.size in 1..MAX_POINTS)
    }

    fun encode(buf: FriendlyByteBuf) {
        buf.writeVarLong(createdAt)
        buf.writeVarInt(marks.size)
        for (mark in marks) {
            buf.writeBlockPos(mark.feet)
            buf.writeByte(mark.kind.ordinal * 4 + mark.forward.get2DDataValue())
        }
    }

    companion object {
        const val MAX_POINTS = 1536 // Per nearby response, not a route length limit

        fun decode(buf: FriendlyByteBuf): CampaignApproach {
            val time = buf.readVarLong()
            val count = buf.readVarInt()
            require(count in 1..MAX_POINTS)
            return CampaignApproach(time, List(count) {
                val feet = buf.readBlockPos()
                val bits = buf.readUnsignedByte().toInt()
                require(bits < 12)
                CampaignMark(feet, Direction.from2DDataValue(bits % 4), CampaignMark.Kind.values()[bits / 4])
            })
        }
    }
}
