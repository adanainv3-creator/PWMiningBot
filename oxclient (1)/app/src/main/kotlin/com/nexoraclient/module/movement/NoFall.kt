package com.rubidiumclient.module.movement

import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.events.PacketEvent
import com.rubidiumclient.module.BaseModule
import com.rubidiumclient.module.ModuleCategory
import org.cloudburstmc.protocol.bedrock.data.PlayerAuthInputData
import org.cloudburstmc.protocol.bedrock.packet.MovePlayerPacket
import org.cloudburstmc.protocol.bedrock.packet.PlayerAuthInputPacket

class NoFall : BaseModule(
    name        = "NoFall",
    category    = ModuleCategory.MOVEMENT,
    description = "Düşüş hasarını engeller"
) {
    override fun onPacket(event: PacketEvent) {
        if (!isEnabled) return
        if (event.direction != PacketEvent.Direction.CLIENT_TO_SERVER) return

        when (val pkt = event.packet) {
            is PlayerAuthInputPacket -> {
                if (EntityTracker.selfY < EntityTracker.selfPrevY) {
                    pkt.inputData.add(PlayerAuthInputData.WANT_DOWN)
                    pkt.inputData.remove(PlayerAuthInputData.JUMPING)
                }
            }
            is MovePlayerPacket -> {
                if (pkt.runtimeEntityId == EntityTracker.selfRuntimeId) {
                    pkt.isOnGround = true
                }
            }
        }
    }
}
