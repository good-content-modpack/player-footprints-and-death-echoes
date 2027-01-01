package com.goodcontent.footprintsanddeathechoes.client

import com.goodcontent.footprintsanddeathechoes.config.TracesConfig
import net.minecraft.client.gui.GuiGraphics
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

/** Hold the mapped reveal key, change layers and release to return to the previous sight state. */
internal class TraceLayerScreen : Screen(Component.translatable("screen.traces.layers")) {
    override fun isPauseScreen() = false

    override fun removed() {
        val selected = TraceLayers.stored()
        val preference = TracesConfig.client.hiddenLayers
        if (preference.get() != selected) {
            preference.set(selected)
            preference.save()
        }
        super.removed()
    }

    private var page = 0
    private val contributors by lazy { TrailIndex.owners() }
    override fun init() {
        val top = height / 2 - 66
        val pages = (contributors.size + 4) / 5
        if (pages > 0) {
            fun change(delta: Int) {
                page = Math.floorMod(page + delta, pages + 1)
                clearWidgets(); init()
            }
            addRenderableWidget(Button.builder(Component.literal("<")) { change(-1) }.bounds(width/2-96,top+110,24,20).build())
            addRenderableWidget(Button.builder(Component.literal(">")) { change(1) }.bounds(width/2+72,top+110,24,20).build())
        }
        if (page > 0) {
            contributors.drop((page - 1) * 5).take(5).forEachIndexed { index, owner ->
                fun label() = Component.literal(owner.name ?: owner.id.toString().take(8)).withStyle { it.withColor(TraceRecencyPalette.player(owner)) }
                    .append(": ").append(Component.translatable(if (TraceLayers.muted(owner.id)) "options.off" else "options.on"))
                addRenderableWidget(Button.builder(label()) { button ->
                    TraceLayers.togglePlayer(owner.id); button.message = label()
                }.bounds(width/2-96,top+22*index,192,20).build())
            }
            return
        }
        TraceLayer.values().forEachIndexed { index, layer ->
            fun label() = Component.translatable("layer.traces.${layer.name.lowercase()}")
                .append(": ").append(Component.translatable(if (TraceLayers.shown(layer)) "options.on" else "options.off"))
            addRenderableWidget(Button.builder(label()) { button ->
                TraceLayers.toggle(layer)
                button.message = label()
            }.bounds(width / 2 - 96, top + 22 * index, 192, 20).build())
        }
    }

    override fun render(graphics: GuiGraphics, mouseX: Int, mouseY: Int, partialTick: Float) {
        val x = width / 2
        val y = height / 2
        graphics.fill(x - 104, y - 91, x + 104, y + 74, 0xBB101018.toInt())
        graphics.drawCenteredString(font, if (page == 0) title else Component.translatable("message.traces.contributors"), x, y - 83, 0xFFFFFF)
        if (contributors.isNotEmpty()) graphics.drawCenteredString(font, "${page+1} / ${1+(contributors.size+4)/5}", x, y+50, 0xFFFFFF)
        super.render(graphics, mouseX, mouseY, partialTick)
    }

    // Opening a screen clears KeyMapping.isDown. Close on the actual release, not that synthetic reset.
    override fun keyReleased(keyCode: Int, scanCode: Int, modifiers: Int): Boolean {
        if (!TracesClientConfig.revealToggle.matches(keyCode, scanCode)) return super.keyReleased(keyCode, scanCode, modifiers)
        onClose()
        return true
    }

    override fun mouseReleased(mouseX: Double, mouseY: Double, button: Int): Boolean {
        if (!TracesClientConfig.revealToggle.matchesMouse(button)) return super.mouseReleased(mouseX, mouseY, button)
        onClose()
        return true
    }
}
