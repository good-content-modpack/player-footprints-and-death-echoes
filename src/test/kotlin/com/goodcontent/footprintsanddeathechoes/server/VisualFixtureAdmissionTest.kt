package com.goodcontent.footprintsanddeathechoes.server

import com.goodcontent.footprintsanddeathechoes.domain.GLOBAL_TEAM
import com.goodcontent.footprintsanddeathechoes.domain.TraceAnnotation
import com.goodcontent.footprintsanddeathechoes.storage.NoteMutationResult
import com.goodcontent.footprintsanddeathechoes.storage.NoteRejectReason
import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class VisualFixtureAdmissionTest {
    @Test fun coldSeedWaitsForAuthorityAndRunsOnceOrExpiresWithoutMutation() {
        val player = Any()
        val gate = VisualFixtureAdmission<Any>(10)
        var ran = 0; var expired = 0
        fun poll(tick: Int, ready: Boolean) = gate.poll(tick, { it === player }, { ready }, { expired++ }, { ran++ })
        gate.schedule(player, 100)
        poll(100, false)
        gate.schedule(player, 105)
        assertEquals(0, ran)
        poll(109, true); poll(110, true)
        assertEquals(1, ran)
        gate.schedule(player, 120)
        poll(130, true)
        assertEquals(1, ran)
        assertEquals(1, expired)
        gate.schedule(player, 131); gate.cancel(player); poll(132, true)
        assertEquals(1, ran)
    }

    @Test fun scenePublicationReportsSuccessOnlyAfterTheExactNoteAndDeletionCommit() {
        val at = BlockPos(3, 101, 9)
        val id = UUID(0, 1); val request = UUID(0, 2); val deletion = UUID(0, 3)
        val prior = TraceAnnotation(id, "old", "", 0, at, at.below(), GLOBAL_TEAM, 7, UUID(0, 4))
        assertEquals(1, nextFixtureRevision(null))
        assertEquals(8, nextFixtureRevision(prior))
        val next = prior.copy(text = "workshop", revision = nextFixtureRevision(prior))
        val old = prior.copy(id = UUID(0, 7), position = at.east(), targetBlock = at.east().below())
        var removeCalls = 0
        val states = mutableListOf<Boolean>()
        lateinit var accepted: (NoteMutationResult) -> Unit
        lateinit var removed: (NoteMutationResult) -> Unit
        commitVisualFixtureTransition(next, old, { true }, { callback -> accepted = callback; NoteMutationResult.Pending(request) },
            { current, callback -> assertEquals(old, current); removeCalls++; removed = callback; NoteMutationResult.Pending(deletion) }, states::add)
        assertTrue(states.isEmpty())
        assertEquals(0, removeCalls)
        accepted(NoteMutationResult.Indeterminate(request))
        assertTrue(states.isEmpty())
        accepted(NoteMutationResult.Committed(request, next))
        assertEquals(1, removeCalls)
        assertTrue(states.isEmpty())
        removed(NoteMutationResult.Committed(deletion, null, old.id, old.revision))
        assertEquals(listOf(true), states)

        states.clear()
        commitVisualFixtureTransition(next, old, { true }, { NoteMutationResult.Rejected(NoteRejectReason.BUSY) },
            { _, _ -> fail("failed upsert must not stage deletion") }, states::add)
        assertEquals(listOf(false), states)
    }
}
