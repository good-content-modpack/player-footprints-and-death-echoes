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

    override fun init() {
        val top = height / 2 - 66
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
        graphics.drawCenteredString(font, title, x, y - 83, 0xFFFFFF)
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
