package com.goodcontent.footprintsanddeathechoes.item

import com.goodcontent.footprintsanddeathechoes.domain.TrafficPotential
import com.goodcontent.footprintsanddeathechoes.logic.TraceQueryService
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException
import java.util.Locale
import net.minecraft.ChatFormatting
import net.minecraft.network.chat.Component
import net.minecraft.world.InteractionResult
import net.minecraft.world.InteractionResultHolder
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.context.UseOnContext
import net.minecraft.world.level.Level
import kotlin.math.roundToInt

class FootTrafficProbeItem(properties: Properties) : Item(properties) {
    override fun use(level: Level, player: Player, hand: net.minecraft.world.InteractionHand): InteractionResultHolder<ItemStack> {
        if (!level.isClientSide) {
            report(level, player)
        }
        return InteractionResultHolder.sidedSuccess(player.getItemInHand(hand), level.isClientSide)
    }

    override fun useOn(context: UseOnContext): InteractionResult {
        val level = context.level
        val player = context.player ?: return InteractionResult.PASS
        if (!level.isClientSide) {
            report(level, player)
        }
        return InteractionResult.sidedSuccess(level.isClientSide)
    }

    private fun report(level: Level, player: Player) {
        if (level is net.minecraft.server.level.ServerLevel) {
            runTrafficProbe({ player.cooldowns.isOnCooldown(this) }, { player.cooldowns.addCooldown(this, it) }) {
                val report = trafficProbeReport { TraceQueryService().trafficPotential(level, player.blockPosition()) }
                deliverTrafficProbeReport(report, player::displayClientMessage)
            }
        }
    }
}

internal fun deliverTrafficProbeReport(report: String, send: (Component, Boolean) -> Unit) {
    send(Component.literal(report).withStyle(ChatFormatting.AQUA), false) // private chat wraps and retains the entire report
}

internal inline fun runTrafficProbe(onCooldown: () -> Boolean, charge: (Int) -> Unit, report: () -> Unit) {
    if (onCooldown()) return
    charge(20) // charge before possibly unavailable storage reads
    report()
}

internal fun trafficProbeReport(read: () -> TrafficPotential): String {
    val potential = try { read() } catch (_: TraceReadUnavailableException) {
        return "Foot Traffic Probe => local or regional archive unavailable; try again shortly"
    }
    val aliveDensity = if (potential.traceCount == 0) 0 else ((potential.aliveCount.toFloat() / potential.traceCount.toFloat()) * 100f).roundToInt()
    val mean = String.format(Locale.ROOT, "%.3f", potential.meanStrength)
    return "Foot Traffic Probe => trace=${potential.traceCount}, alive=${potential.aliveCount}, " +
        "aliveDensity=${aliveDensity}%, seq=${potential.sequenceCount}, max=${potential.maxStrength}, mean=$mean, " +
        "local=${potential.localSurvivingStrength}, region=${potential.regionalSurvivingStrength}, " +
        (if (potential.globalReady)
            "server=${potential.serverSurvivingStrength}, regionShare=${potential.regionalShare}, " +
                "serverShare=${potential.serverShare}, percentile=${potential.percentile}"
        else "server=not ready (archive summaries pending)")
}
