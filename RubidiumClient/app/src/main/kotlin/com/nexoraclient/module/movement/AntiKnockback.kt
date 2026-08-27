package com.rubidiumclient.module.movement

import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.events.PacketEvent
import com.rubidiumclient.module.*
import org.cloudburstmc.protocol.bedrock.packet.MoveEntityDeltaPacket
import org.cloudburstmc.protocol.bedrock.packet.SetEntityMotionPacket

class AntiKnockback : BaseModule(
    name        = "AntiKnockback",
    category    = ModuleCategory.MOVEMENT,
    description = "Gelen knockback'i tamamen engeller"
) {
    override fun onPacket(event: PacketEvent) {
        if (!isEnabled) return
        if (event.direction != PacketEvent.Direction.SERVER_TO_CLIENT) return

        when (val pkt = event.packet) {
            is SetEntityMotionPacket -> {
                // Bedrock'ta standart knockback iletim yöntemi — hemen
                // hemen tüm sunucular bunu kullanır.
                if (pkt.runtimeEntityId == EntityTracker.selfRuntimeId) event.cancel()
            }
            is MoveEntityDeltaPacket -> {
                // FIX: bazı özel combat plugin'leri (özellikle knockback'i
                // client fiziğine değil kendi hesaplamasına göre uygulayan
                // sunucular) push'u velocity yerine doğrudan bir pozisyon
                // delta'sı olarak gönderiyor. Kendi oyuncumuzun pozisyonu
                // normalde client-authoritative olduğu için sunucunun bu
                // paketle bizim runtimeId'mizi hedeflemesi zaten sıra dışı
                // — knockback taşıyorsa iptal ediyoruz.
                if (pkt.runtimeEntityId == EntityTracker.selfRuntimeId) event.cancel()
            }
            else -> {}
        }
    }
}
