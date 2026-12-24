package com.goodcontent.footprintsanddeathechoes.client

import net.minecraft.client.renderer.RenderType
import net.minecraft.resources.ResourceLocation
import com.goodcontent.footprintsanddeathechoes.domain.TraceKind

object TracesRenderTypes {
    private val footprintTexture = ResourceLocation.fromNamespaceAndPath("footprints_and_death_echoes", "textures/effect/leg_contact.png")
    private val whiteTexture = ResourceLocation.fromNamespaceAndPath("minecraft", "textures/misc/white.png")
    private val bloodPoolTexture = ResourceLocation.fromNamespaceAndPath("footprints_and_death_echoes", "textures/effect/blood_pool.png")

    val footprints: RenderType = FootprintRenderType.decal(footprintTexture)
    private val arrival: RenderType = RenderType.entityTranslucent(
        ResourceLocation.fromNamespaceAndPath("footprints_and_death_echoes", "textures/effect/icon_pin.png"),
    )
    private val departure: RenderType = RenderType.entityTranslucent(
        ResourceLocation.fromNamespaceAndPath("footprints_and_death_echoes", "textures/effect/icon_direction.png"),
    )
    fun trace(kind: TraceKind): RenderType = when (kind) {
        TraceKind.FOOTPRINT -> footprints
        TraceKind.ARRIVAL -> arrival
        TraceKind.DEPARTURE -> departure
    }
    val traceTypes: Set<RenderType> = setOf(footprints, arrival, departure)
    private val noteTypes = com.goodcontent.footprintsanddeathechoes.domain.AnnotationComponents.icons.associateWith { icon ->
        RenderType.entityTranslucent(ResourceLocation.fromNamespaceAndPath("footprints_and_death_echoes", "textures/effect/icon_$icon.png"))
    }
    fun note(icon: String): RenderType = noteTypes[icon] ?: noteTypes.getValue("pin")
    val guidance: RenderType = RenderType.entityTranslucent(whiteTexture)
    val bloodPools: RenderType = RenderType.entityTranslucent(bloodPoolTexture)
}
