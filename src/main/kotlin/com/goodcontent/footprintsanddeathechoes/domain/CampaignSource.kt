package com.goodcontent.footprintsanddeathechoes.domain

import java.util.UUID

internal enum class CampaignForce(val offset: Long, val color: Int) {
    PILLAGERS(0, 0xFF5555), RATLANTEANS(16, 0xFFB732), ENDERLINGS(32, 0xC284FF);

    companion object {
        fun parse(name: String) = entries.firstOrNull { it.name == name } ?: PILLAGERS
    }
}

/** Version-8 application UUIDs, not player profiles. The original four IDs remain Pillagers.
 * Persist the force with the mark: never infer it from the viewer's current region. */
internal enum class CampaignSource(private val marker: Long) {
    MEMBER(1), ORIGIN(2), STEP(3), SPAWN(4);

    private val base = UUID.fromString("08e9e17b-d3ad-84b7-8163-07a17bbe0000")
    private val ids = CampaignForce.entries.associateWith { UUID(base.mostSignificantBits, base.leastSignificantBits + it.offset + marker) }
    val id get() = idFor(CampaignForce.PILLAGERS)
    fun idFor(force: CampaignForce) = ids.getValue(force)

    companion object {
        private val identities = entries.flatMap { source -> CampaignForce.entries.map { force ->
            source.idFor(force) to (source to force)
        } }.toMap()
        fun of(id: UUID?): CampaignSource? = identities[id]?.first
        fun forceOf(id: UUID?): CampaignForce? = identities[id]?.second
    }
}
