package com.goodcontent.footprintsanddeathechoes.api

import com.goodcontent.footprintsanddeathechoes.domain.TraceQueryResult
import com.goodcontent.footprintsanddeathechoes.domain.TrafficPotential
import net.minecraft.core.BlockPos
import net.minecraft.world.level.Level

interface TraceQueryApi {
    fun tracesWithin(level: Level, boundsMin: BlockPos, boundsMax: BlockPos): TraceQueryResult
    fun trafficPotential(level: Level, pos: BlockPos): TrafficPotential
}
