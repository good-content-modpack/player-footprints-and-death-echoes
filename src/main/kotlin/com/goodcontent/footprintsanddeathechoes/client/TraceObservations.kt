// SPDX-License-Identifier: AGPL-3.0-or-later
package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.hudnotifications.GameplayNotice
import com.goodcontent.hudnotifications.NoticeClient
import com.goodcontent.hudnotifications.NoticeTheme
import com.goodcontent.footprintsanddeathechoes.domain.*
import com.goodcontent.footprintsanddeathechoes.dto.TraceOwner
import com.goodcontent.footprintsanddeathechoes.logic.visibleSnow
import net.minecraft.Util
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.PlayerFaceRenderer
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.block.SnowLayerBlock
import net.minecraft.world.level.storage.LevelResource
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import java.util.UUID
import kotlin.math.roundToInt

/** No mesh work or historical trace scans on hidden ticks. The notice bus has a single
 * transient slot, so an incursion takes priority over any pending player discovery. */
object TraceObservations {
    private const val NOTICE_KEY="traces:nearby"
    private const val CAMPAIGN_NOTICE="traces:incursions_nearby"
    private val faces=CampaignForce.entries.associateWith { force ->
        if (force==CampaignForce.PILLAGERS) ResourceLocation("minecraft","textures/entity/illager/pillager.png")
        else ResourceLocation("footprints_and_death_echoes","textures/gui/${force.name.lowercase()}.png")
    }
    private var campaignNear: CampaignForce?=null
    private val campaignEncounter=TraceEncounter()
    private val aim=TraceAimSelection()
    private var world: Any?=null
    private var epoch=Long.MIN_VALUE
    private var fresh=false
    private var ownerSummary: Component?=null
    private var nextCountAt=0L
    private var shares: List<TrailShare> = emptyList()
    private var cooldowns: TrailDiscoveries?=null
    private var candidate: UUID?=null
    private var since=0L
    private var submittedAt=0L
    private var holdUntil=0L
    private var nextScan=0L
    private var layerRevision=-1L
    internal val selectedOwner get() = aim.selected?.owner ?: shares.firstOrNull()?.owner

    fun reset(preserveCooldown: Boolean=false) {
        NoticeClient.cancelTransient(NOTICE_KEY);NoticeClient.cancelTransient(CAMPAIGN_NOTICE)
        campaignNear=null;campaignEncounter.reset(preserveCooldown)
        aim.clear();shares=emptyList();TraceOwnerSkins.clear()
        world=null;epoch=Long.MIN_VALUE;fresh=false;ownerSummary=null;nextScan=0
        candidate=null;submittedAt=0;holdUntil=0
        if (!preserveCooldown) cooldowns=null
    }
    private fun canShow(mc: Minecraft) = mc.player!=null && mc.level!=null && mc.screen==null && !mc.options.hideGui
    private fun hintValid(): Boolean {
        val mc=Minecraft.getInstance()
        return canShow(mc) && TracesClientHandlers.inputContextAvailable(mc) && !TracesClientState.overlayEnabled &&
            mc.level===world && epoch==TracesClientState.observationEpoch && fresh &&
            TracesClientState.subscriptionFresh(mc.level!!.dimension().location().toString())
    }
    fun tick(now: Long=Util.getMillis()) {
        val mc=Minecraft.getInstance();val level=mc.level;val player=mc.player
        if (level==null || player==null) { if (world!=null) reset(true);return }
        if (world!==level || epoch!=TracesClientState.observationEpoch) {
            reset(true);world=level;epoch=TracesClientState.observationEpoch
            if (cooldowns==null) {
                val server=mc.singleplayerServer?.getWorldPath(LevelResource.ROOT)?.toAbsolutePath()?.normalize()?.toString()
                    ?: mc.currentServer?.ip ?: "local"
                val key=UUID.nameUUIDFromBytes("${player.uuid}:$server".toByteArray())
                cooldowns=TrailDiscoveries(mc.gameDirectory.toPath().resolve("traces/discoveries/$key.txt"))
            }
        }
        val dimension=level.dimension().location().toString()
        fresh=TracesClientState.subscriptionFresh(dimension,now)
        if (layerRevision!=TraceLayers.revision) {
            layerRevision=TraceLayers.revision;aim.clear();shares=emptyList();ownerSummary=null;nextScan=0
        }
        val visible=TracesClientState.overlayEnabled
        if (!fresh || !canShow(mc)) {
            shares=emptyList();aim.clear();candidate=null;campaignNear=null;nextScan=0
            NoticeClient.cancelTransient(NOTICE_KEY);NoticeClient.cancelTransient(CAMPAIGN_NOTICE);return
        }
        val camera=mc.gameRenderer.mainCamera
        val origin=camera.position;val direction=Vec3(camera.lookVector).normalize()
        if (visible) {
            candidate=null;NoticeClient.cancelTransient(NOTICE_KEY);NoticeClient.cancelTransient(CAMPAIGN_NOTICE)
            val target=level.clip(ClipContext(origin,origin.add(direction.scale(12.0)),ClipContext.Block.OUTLINE,ClipContext.Fluid.NONE,player))
            shares=if (target.type==HitResult.Type.BLOCK && target.direction==Direction.UP) {
                val p=target.blockPos
                TideRenderer.inspect(if (level.getBlockState(p).block is SnowLayerBlock) p.below() else p,target.location)
            } else emptyList()
            if (ownerSummary==null || now>=nextCountAt) {
                ownerSummary=Component.translatable("message.traces.loaded_owners",128,TrailIndex.count(player.position(),player.uuid))
                nextCountAt=now+500
            }
        } else { shares=emptyList();aim.clear();ownerSummary=null }
        if (now<nextScan) return
        nextScan=now+if (visible) 100 else 200
        val wall=System.currentTimeMillis();val ledger=requireNotNull(cooldowns)
        var nearest: UUID?=null;var distance=Double.POSITIVE_INFINITY;var forceDistance=Double.POSITIVE_INFINITY
        var force: CampaignForce?=null;var outer=false
        val candidates=mutableListOf<TraceAimCandidate>()
        fun clear(from: Vec3,to: Vec3): Boolean {
            val hit=level.clip(ClipContext(from,to,ClipContext.Block.COLLIDER,ClipContext.Fluid.NONE,player))
            return hit.type==HitResult.Type.MISS || from.distanceToSqr(hit.location)+.0025>=from.distanceToSqr(to)
        }
        val eye=player.eyePosition
        fun observe(owner: TraceOwner,center: Vec3) {
            val faction=CampaignSource.forceOf(owner.id)
            if (faction!=null) {
                if (TraceObservationGeometry.inside(center,player.position(),12.0,4.0)) outer=true
                if (visible) TraceObservationGeometry.aim(center,origin,direction) { clear(origin,center) }?.let { (off,along) ->
                    candidates+=TraceAimCandidate(owner,off,along,faction.name)
                }
            }
            val d=eye.distanceToSqr(center)
            if (!TraceObservationGeometry.inside(center,player.position(),8.0,3.0)) return
            if (faction!=null) {
                if (d<forceDistance && clear(eye,center)) { force=faction;forceDistance=d }
            } else if (!visible && d<distance && (owner.id==candidate && now<holdUntil || ledger.eligible(dimension,owner.id,player.blockPosition(),wall)) && clear(eye,center)) {
                nearest=owner.id;distance=if (owner.id==candidate) -1.0 else d
            }
        }
        TrailIndex.nearby(player.position(),player.uuid) { trace ->
            val support=trace.support ?: return@nearby
            val pos=support.position
            if (!level.hasChunkAt(pos) || BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos).block)!=support.blockId) return@nearby
            val snow=visibleSnow(level,pos)
            observe(trace.owner!!,Vec3(trace.x,if (snow>0) pos.y+1+snow+.006 else trace.y,trace.z))
        }
        if (TraceLayers.shown(TraceLayer.PILLAGERS)) for (decal in TracesClientState.campaignDecals(dimension)) {
            val p=decal.feet.below()
            if (level.hasChunkAt(p) && level.getBlockState(p).isFaceSturdy(level,p,Direction.UP))
                observe(TraceOwner(CampaignSource.MEMBER.id),Vec3.atBottomCenterOf(decal.feet).add(0.0,.006,0.0))
        }
        if (visible) aim.update(candidates,now)
        campaignNear=force
        val current=force
        if (current==null) NoticeClient.cancelTransient(CAMPAIGN_NOTICE)
        if (campaignEncounter.update(now,fresh,current!=null,outer,visible,hintValid()) && current!=null) {
            NoticeClient.submitTransient(CAMPAIGN_NOTICE,GameplayNotice("traces:${current.name.lowercase()}_nearby",NoticeTheme.COMBAT,
                Component.translatable("message.traces.${current.name.lowercase()}_nearby"),
                Component.translatable("message.traces.nearby_hint",Component.keybind("key.traces.reveal")),current.color),
                { hintValid() && campaignNear==current },{ campaignEncounter.shown(Util.getMillis()) })
        }
        val id=nearest.takeIf { current==null && hintValid() }
        if (candidate!=id) {
            candidate=id;since=now;submittedAt=0;holdUntil=0;NoticeClient.cancelTransient(NOTICE_KEY)
        }
        if (id==null || now-since<500 || now<holdUntil || submittedAt!=0L && now-submittedAt<6000L) return
        submittedAt=now
        NoticeClient.submitTransient(NOTICE_KEY,GameplayNotice(NOTICE_KEY,NoticeTheme.TRACES,
            Component.translatable("message.traces.nearby"),
            Component.translatable("message.traces.nearby_hint",Component.keybind("key.traces.reveal"))),
            { hintValid() && candidate==id && campaignNear==null },{
                ledger.shown(dimension,id,player.blockPosition(),System.currentTimeMillis());holdUntil=Util.getMillis()+6000L
            })
    }

    fun render(graphics: GuiGraphics,width: Int,height: Int) {
        val mc=Minecraft.getInstance()
        if (!canShow(mc) || !TracesClientState.overlayEnabled) return
        val alpha=TraceSightOverlayRenderer.visibility()
        if (alpha<.02f) return
        val opacity=(alpha*255).toInt() shl 24
        graphics.drawString(mc.font,Component.translatable("message.traces.layers_hint",TracesClientConfig.revealToggle.translatedKeyMessage),
            6,18,opacity or 0xeeeeee,true)
        if (!fresh || world!==mc.level || epoch!=TracesClientState.observationEpoch) return
        ownerSummary?.let { graphics.drawString(mc.font,it,6,6,opacity or 0xffffff,true) }
        val x=width/2;val y=height/2
        val selected=aim.selected?.owner
        val faction=CampaignSource.forceOf(selected?.id)
        if (faction!=null) {
            val label=Component.translatable("message.traces.${faction.name.lowercase()}")
            graphics.drawString(mc.font,label,x-18-mc.font.width(label),y-4,opacity or faction.color,true)
            val texture=faces.getValue(faction)
            if (faction==CampaignForce.PILLAGERS) graphics.blit(texture,x+18,y-10,16,20,8f,8f,8,10,64,64)
            else graphics.blit(texture,x+18,y-8,0f,0f,16,16,16,16)
            return
        }
        if (shares.isEmpty()) return
        val lines=minOf(shares.size,((height-72)/13).coerceAtLeast(1))
        val pages=(shares.size+lines-1)/lines
        val start=((Util.getMillis()/3000)%pages).toInt()*lines
        val top=y-6*lines
        for (index in start until minOf(start+lines,shares.size)) {
            val (owner,fraction)=shares[index]
            val name=owner.name ?: if (owner.id==mc.player?.uuid) mc.player!!.scoreboardName else Component.translatable("message.traces.unknown").string
            val percent=if (fraction<.005) "<1%" else "${(fraction*100).roundToInt()}%"
            val text=mc.font.plainSubstrByWidth(name,(x-61).coerceAtLeast(0))+"  "+percent
            val row=top+13*(index-start)
            graphics.drawString(mc.font,text,x-18-mc.font.width(text),row,opacity or TraceRecencyPalette.player(owner),true)
            PlayerFaceRenderer.draw(graphics,TraceOwnerSkins.texture(owner),x+18,row-1,11,true,false)
        }
        if (pages>1) graphics.drawString(mc.font,"${start/lines+1}/$pages",x+18,top+13*lines,opacity or 0xffffff,true)
    }
}
