package com.goodcontent.footprintsanddeathechoes

import com.goodcontent.footprintsanddeathechoes.client.ViewedRetryGate
import com.goodcontent.footprintsanddeathechoes.echo.*
import com.goodcontent.footprintsanddeathechoes.item.trafficProbeReport
import com.goodcontent.footprintsanddeathechoes.logic.ViewedReceipt
import com.goodcontent.footprintsanddeathechoes.logic.classifyViewedReceipt
import com.goodcontent.footprintsanddeathechoes.server.TraceServerRuntime.PendingDeathCapture
import com.goodcontent.footprintsanddeathechoes.server.validateAndConsumeCapture
import com.goodcontent.footprintsanddeathechoes.storage.ShardRead
import com.goodcontent.footprintsanddeathechoes.storage.TraceReadUnavailableException
import java.util.concurrent.ConcurrentHashMap
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class EchoAuthorityBoundaryTest {
    private fun geometry(vararg x: Float) = EchoClip(EchoEncoding.GEOMETRY, 20, intArrayOf(),
        x.map { EchoFrame(EchoRoot(0f, 0f, 0f, 0f, 0f), floatArrayOf(it, 0f, 0f)) })

    @Test fun reversedBoundaryValuesRoundTripButAValidVarintOutsideTheCodecEnvelopeFails() {
        val legal = EchoClipCodec.encodeQuantized(geometry(2048f, -2048f))
        assertEquals(listOf(2048f, -2048f), EchoClipCodec.decodeQuantized(legal).frames.map { it.channels[0] })
        val baseline = EchoClipCodec.encodeQuantized(geometry(0f))
        // The header takes 11 bytes and the zero root five one-byte fields before x.
        val outside = baseline.copyOfRange(0, 16) + byteArrayOf(0x82.toByte(), 0x80.toByte(), 0x80.toByte(), 0x08) + baseline.copyOfRange(17, baseline.size)
        assertThrows(IllegalArgumentException::class.java) { EchoClipCodec.decodeQuantized(outside) }
    }

    @Test fun varIntRejectsOverflowInTheFifthGroupBeforeShiftingItIntoTheResult() {
        val baseline = EchoClipCodec.encodeQuantized(geometry(0f))
        val overflow = baseline.copyOfRange(0, 7) + byteArrayOf(0x94.toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10) +
            baseline.copyOfRange(8, baseline.size)
        assertThrows(IllegalArgumentException::class.java) { EchoClipCodec.decodeQuantized(overflow) }
        val padded = baseline.copyOfRange(0, 7) + byteArrayOf(0x94.toByte(), 0) + baseline.copyOfRange(8, baseline.size)
        assertThrows(IllegalArgumentException::class.java) { EchoClipCodec.decodeQuantized(padded) }
    }

    @Test fun unauthorizedAndIndeterminateCaptureDoNotConsumeTheOwnerNonce() {
        val pending = ConcurrentHashMap<String, String>().apply { put("nonce", "owner") }
        assertThrows(IllegalArgumentException::class.java) { validateAndConsumeCapture(pending, "nonce") { require(it == "other") } }
        assertThrows(TraceReadUnavailableException::class.java) {
            validateAndConsumeCapture(pending, "nonce") { throw TraceReadUnavailableException(ShardRead.Loading) }
        }
        assertEquals("owner", pending["nonce"])
        assertEquals("validated owner", validateAndConsumeCapture(pending, "nonce") { "validated $it" })
        assertThrows(IllegalArgumentException::class.java) { validateAndConsumeCapture(pending, "nonce") { it } }
    }

    @Test fun captureAdmissionAndCleanupShareTheWindowAcrossSignedTickRollover() {
        val beforeWrap = Int.MAX_VALUE - 5
        val request = PendingDeathCapture(java.util.UUID.randomUUID(), "minecraft:overworld", java.util.UUID.randomUUID(),
            net.minecraft.world.phys.Vec3.ZERO, 1L, beforeWrap)
        val withinWindow = Int.MIN_VALUE + 94 // 100 ticks after the capture
        val afterWindow = withinWindow + 1
        assertFalse(request.expired(beforeWrap))
        assertFalse(request.expired(Int.MIN_VALUE))
        assertFalse(request.expired(withinWindow))
        assertTrue(request.expired(afterWindow))
        val pending = ConcurrentHashMap(mapOf("fresh" to request, "old" to request.copy(captureTick = beforeWrap - 1)))
        assertThrows(IllegalArgumentException::class.java) {
            validateAndConsumeCapture(pending, "old") { it.requireFresh(withinWindow) }
        }
        assertTrue(pending.containsKey("old")) // invalid submission does not own retirement
        pending.entries.removeIf { it.value.expired(withinWindow) }
        assertEquals(setOf("fresh"), pending.keys)
        assertEquals(request, validateAndConsumeCapture(pending, "fresh") { it.requireFresh(withinWindow); it })
        assertTrue(pending.isEmpty())
    }

    @Test fun probeDistinguishesUnavailableAreaFromEmptyLocalAndPendingGlobal() {
        val empty = com.goodcontent.footprintsanddeathechoes.domain.TrafficPotential("overworld", 0, 0, 0, 0f, 0f, 0, false)
        assertTrue(trafficProbeReport { throw TraceReadUnavailableException(ShardRead.Loading) }.contains("archive unavailable"))
        assertTrue(trafficProbeReport { empty.copy(globalReady = false) }.contains("archive summaries pending"))
        assertTrue(trafficProbeReport { empty }.contains("trace=0, alive=0"))
        assertTrue(trafficProbeReport { empty }.contains("server=0.0"))
    }

    @Test fun unseenRevisionRearmsOnExitWithoutSuppressingGuidanceForever() {
        val gate = ViewedRetryGate<String>()
        for (time in listOf(0L, 1000L, 2000L)) assertTrue(gate.admit("note-revision", time))
        assertTrue(gate.suppresses("note-revision", 2999))
        assertFalse(gate.suppresses("note-revision", 3000))
        gate.releaseOutside(setOf("note-revision"), 3000)
        assertFalse(gate.admit("note-revision", 3000)) // still in the same approach
        gate.releaseOutside(emptySet(), 3000)
        assertTrue(gate.admit("note-revision", 3000))
        gate.clear() // session replacement of the same note revision
        assertTrue(gate.admit("note-revision", 3001))
    }

    @Test fun unavailableViewedEntryDoesNotPreventAnotherReceiptAndCanBeRetriedWithAFiniteBudget() {
        val results = listOf<() -> ViewedReceipt>({ throw TraceReadUnavailableException(ShardRead.Loading) }, { ViewedReceipt.RECORDED })
            .map { classifyViewedReceipt(it) }
        assertEquals(listOf(ViewedReceipt.UNAVAILABLE, ViewedReceipt.RECORDED), results)
        val gate = ViewedRetryGate<String>()
        assertTrue(gate.admit("a", 0))
        assertFalse(gate.admit("a", 999))
        assertTrue(gate.admit("a", 1_000))
        assertTrue(gate.admit("a", 2_000))
        assertFalse(gate.admit("a", 10_000))
        gate.retainUnseen(emptySet())
        assertFalse(gate.sent("a"))
        repeat(8) { assertTrue(gate.admit("entry-$it", 20_000)) }
        assertFalse(gate.admit("overflow", 20_000))
        assertTrue(gate.admit("overflow", 20_100))
    }
}
