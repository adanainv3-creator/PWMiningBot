package com.rubidiumclient.module.visual

import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.events.PacketEvent
import com.rubidiumclient.module.BaseModule
import com.rubidiumclient.module.ModuleCategory
import org.cloudburstmc.protocol.bedrock.packet.MobEffectPacket

class NoEffect : BaseModule(
    name        = "NoEffect",
    category    = ModuleCategory.VISUAL,
    description = "Körlük, bulantı ve olumsuz iksir efektlerini kaldırır"
) {
    private val allEffects = bool("All Effects", false)

    // Minecraft Effect IDs for negative/disorienting effects
    private val NEGATIVE_EFFECTS = setOf(
        2,  // Slowness
        4,  // Mining Fatigue
        9,  // Nausea
        15, // Blindness
        18, // Weakness
        19, // Poison
        20, // Wither
        27, // Bad Omen
        28, // Village Hero (harmless but can skip)
        30  // Darkness
    )

    override fun onPacket(event: PacketEvent) {
        if (!isEnabled) return
        if (event.direction != PacketEvent.Direction.SERVER_TO_CLIENT) return

        val pkt = event.packet as? MobEffectPacket ?: return
        if (pkt.runtimeEntityId != EntityTracker.selfRuntimeId) return

        if (allEffects.value || pkt.effectId in NEGATIVE_EFFECTS) {
            if (pkt.event == MobEffectPacket.Event.ADD || pkt.event == MobEffectPacket.Event.MODIFY) {
                event.cancel()
            }
        }
    }
}
