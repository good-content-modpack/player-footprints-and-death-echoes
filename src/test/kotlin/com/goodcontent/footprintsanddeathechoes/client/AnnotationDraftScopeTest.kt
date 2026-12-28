package com.goodcontent.footprintsanddeathechoes.client

import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class AnnotationDraftScopeTest {
    @Test fun definiteRejectionRetiresOldRequestBeforeSameDraftIsSubmittedAgain() {
        val draft = AnnotationDraft(BlockPos(4, 70, 8), null, text = "keep this text")
        val unrelated = AnnotationDraft(BlockPos(5, 70, 8), null, text = "unrelated")
        val rejectedId = UUID.randomUUID()
        val retryId = UUID.randomUUID()
        val unrelatedId = UUID.randomUUID()
        val entries = linkedMapOf(rejectedId to draft, unrelatedId to unrelated)
        retireDraftAliases(entries, draft) { it }
        entries[retryId] = draft
        assertFalse(rejectedId in entries, "old request identity must never accept a late reply or occupy a slot")
        assertEquals(draft, entries[retryId])
        assertEquals(unrelated, entries[unrelatedId])
        entries.remove(retryId) // same request now durably committed
        assertFalse(entries.values.any { it === draft }, "later success must not leave a stale draft alias")
    }

    @Test fun oldConnectionSameDimensionCannotAliasCurrentWorldTarget() {
        val previous = UUID.randomUUID()
        val current = UUID.randomUUID()
        assertFalse(sameNoteCommandScope(previous, "minecraft:overworld", current, "minecraft:overworld"))
        assertFalse(sameNoteCommandScope(current, "minecraft:the_nether", current, "minecraft:overworld"))
        assertTrue(sameNoteCommandScope(current, "minecraft:overworld", current, "minecraft:overworld"))
        val rejectedPrevious = AnnotationDraft(BlockPos(1, 60, 1), null,
            publication = DraftPublication.EDITING, originSession = previous, originDimension = "minecraft:overworld")
        assertFalse(sameNoteCommandScope(requireNotNull(rejectedPrevious.originSession),
            requireNotNull(rejectedPrevious.originDimension), current, "minecraft:overworld"),
            "definitely rejected previous-connection text is still inspectable, never reusable in a new world")
    }

    @Test fun sixtyFifthDraftStaysUnboundUntilThereIsRoomToRetainIt() {
        val session = UUID.randomUUID()
        val draft = AnnotationDraft(BlockPos(4, 70, 8), null)
        assertFalse(reserveDraftOrigin(draft, session, "minecraft:overworld", 64, 1024))
        assertNull(draft.originSession)
        assertNull(draft.originDimension)
        assertTrue(reserveDraftOrigin(draft, session, "minecraft:overworld", 63, 1024))
        assertEquals(session, draft.originSession)
        assertEquals("minecraft:overworld", draft.originDimension)
    }

    @Test fun explicitSameNoteRebaseKeepsLocalTextAndUpdatesUntouchedFields() {
        val old = com.goodcontent.footprintsanddeathechoes.dto.VisibleAnnotationDto("a", "original", "pin", 12, 4, 70, 8,
            "global", 1, false, canEdit = true)
        val draft = AnnotationDraft(BlockPos(4, 70, 8), old, text = "local revision", needsReload = true)
        val latest = old.copy(text = "remote revision", icon = "trail", color = 22, revision = 2, hasEcho = true, echoRevision = 2)
        assertFalse(rebaseDraft(draft, latest.copy(id = "another")))
        assertFalse(rebaseDraft(draft, latest.copy(canEdit = false)))
        assertFalse(rebaseDraft(draft, old))
        assertEquals(1, draft.annotation?.revision)
        assertTrue(rebaseDraft(draft, latest))
        assertEquals("local revision", draft.text)
        assertEquals(2, draft.annotation?.revision)
        assertEquals("trail", draft.icon)
        assertEquals(GestureChoice.Keep, draft.gesture)
        assertFalse(draft.needsReload)
    }

    @Test fun lostResultAndRespawnMakeTheLocalRequestUnknownWithoutSendingAgain() {
        val timed = AnnotationDraft(BlockPos(4, 70, 8), null, text = "retain", publication = DraftPublication.PENDING, pendingSince = 100)
        expireDraft(timed, 60_099)
        assertEquals(DraftPublication.PENDING, timed.publication)
        expireDraft(timed, 60_100)
        assertEquals(DraftPublication.INDETERMINATE, timed.publication)
        assertEquals("retain", timed.text)
        assertNull(timed.pendingSince)
        val replaced = timed.copy(publication = DraftPublication.PENDING, pendingSince = 100)
        expireDraft(replaced, 101, replacedPlayer = true)
        assertEquals(DraftPublication.INDETERMINATE, replaced.publication)
    }

    @Test fun oldDraftsStillCountTowardGlobalRetainedMemoryUntilExplicitDismissal() {
        assertTrue(noteDraftHasRoom(63, 8L * 1024L * 1024L))
        assertFalse(noteDraftHasRoom(64, 1_024L), "reconnect cannot make previous entries free")
        assertFalse(noteDraftHasRoom(1, 8L * 1024L * 1024L + 1L))
    }
}
