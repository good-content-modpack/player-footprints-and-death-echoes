package com.goodcontent.footprintsanddeathechoes.prototype

import com.goodcontent.footprintsanddeathechoes.echo.EchoClip

import net.minecraft.client.KeyMapping
import net.minecraftforge.client.event.RegisterKeyMappingsEvent
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.fml.common.Mod
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext
import org.slf4j.LoggerFactory
import org.lwjgl.glfw.GLFW

@Mod(EchoPrototypeMod.MOD_ID)
class EchoPrototypeMod {
    init {
        FMLJavaModLoadingContext.get().modEventBus.addListener(EchoPrototypeKeys::register)
        MinecraftForge.EVENT_BUS.register(EchoPrototypeController)
        MinecraftForge.EVENT_BUS.register(EchoPoseCapture)
        SyntheticBendAnimation.register()
        LoggerFactory.getLogger("TracesEchoPrototype").info("ECHO_PROTOTYPE_READY controls=F4,F6,F7,F8 sampleRate={}", EchoClip.SAMPLE_RATE)
    }

    companion object {
        const val MOD_ID = "footprints_and_death_echoes_echo_prototype"
    }
}

internal object EchoPrototypeKeys {
    lateinit var quarkWave: KeyMapping
        private set
    lateinit var syntheticBend: KeyMapping
        private set
    lateinit var duration: KeyMapping
        private set
    lateinit var record: KeyMapping
        private set

    fun register(event: RegisterKeyMappingsEvent) {
        quarkWave = KeyMapping("key.footprints_and_death_echoes_echo_prototype.quark_wave", GLFW.GLFW_KEY_F4, CATEGORY)
        syntheticBend = KeyMapping("key.footprints_and_death_echoes_echo_prototype.synthetic", GLFW.GLFW_KEY_F6, CATEGORY)
        duration = KeyMapping("key.footprints_and_death_echoes_echo_prototype.duration", GLFW.GLFW_KEY_F7, CATEGORY)
        record = KeyMapping("key.footprints_and_death_echoes_echo_prototype.record", GLFW.GLFW_KEY_F8, CATEGORY)
        event.register(quarkWave)
        event.register(syntheticBend)
        event.register(duration)
        event.register(record)
    }

    private const val CATEGORY = "key.categories.footprints_and_death_echoes_echo_prototype"
}
