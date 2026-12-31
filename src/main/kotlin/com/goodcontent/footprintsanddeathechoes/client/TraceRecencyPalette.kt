package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.dto.TraceOwner
import com.goodcontent.footprintsanddeathechoes.domain.CampaignForce
import net.minecraft.util.Mth
import kotlin.math.roundToInt

/** Only campaign marks use login-relative colors. */
object TraceRecencyPalette {
    const val UNATTRIBUTED_RGB = 0x35E7FF

    internal fun player(owner: TraceOwner): Int {
        if (owner.trailRgb != 0) return owner.trailRgb
        // If saved colors are unreadable, use a stable non-red fallback without replacing them.
        val id = owner.id
        val seed = 31 * id.mostSignificantBits.hashCode() + id.leastSignificantBits.hashCode()
        val fraction = (Mth.murmurHash3Mixer(seed) ushr 8) / 16777216f
        return Mth.hsvToRgb((48f + 260f * fraction) / 360f, 0.74f, 1f)
    }

    internal fun campaign(createdAt: Long, loginGameTime: Long, windowTicks: Long,
                          force: CampaignForce = CampaignForce.PILLAGERS) = when (force) {
        CampaignForce.PILLAGERS -> gradient(createdAt, loginGameTime, windowTicks, 0xD71445, 0xFF2525, 0xFF631E)
        CampaignForce.RATLANTEANS -> gradient(createdAt, loginGameTime, windowTicks, 0xC98612, force.color, 0xFFDE62)
        CampaignForce.ENDERLINGS -> gradient(createdAt, loginGameTime, windowTicks, 0x883DDA, force.color, 0xE5AEFF)
    }

    private fun gradient(createdAt: Long, loginGameTime: Long, windowTicks: Long, before: Int, login: Int, after: Int): Int {
        val window = windowTicks.coerceAtLeast(1L)
        return if (createdAt <= loginGameTime) {
            val amount = ((createdAt - (loginGameTime - window)).toDouble() / window).coerceIn(0.0, 1.0)
            interpolate(before, login, amount)
        } else {
            val amount = ((createdAt - loginGameTime).toDouble() / window).coerceIn(0.0, 1.0)
            interpolate(login, after, amount)
        }
    }

    internal fun interpolate(from: Int, to: Int, amount: Double): Int {
        fun channel(shift: Int): Int {
            val start = (from shr shift) and 0xff
            val end = (to shr shift) and 0xff
            return (start + (end - start) * amount.coerceIn(0.0, 1.0)).roundToInt().coerceIn(0, 255)
        }
        return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}
