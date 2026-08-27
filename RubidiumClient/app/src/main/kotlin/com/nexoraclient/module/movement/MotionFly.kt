package com.rubidiumclient.module.movement

import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.core.relay.RubidiumRelaySession
import com.rubidiumclient.events.PacketEvent
import com.rubidiumclient.module.*
import kotlinx.coroutines.launch
import org.cloudburstmc.math.vector.Vector3f
import org.cloudburstmc.protocol.bedrock.data.Ability
import org.cloudburstmc.protocol.bedrock.data.AbilityLayer
import org.cloudburstmc.protocol.bedrock.data.PlayerAuthInputData
import org.cloudburstmc.protocol.bedrock.data.PlayerPermission
import org.cloudburstmc.protocol.bedrock.data.command.CommandPermission
import org.cloudburstmc.protocol.bedrock.packet.PlayerAuthInputPacket
import org.cloudburstmc.protocol.bedrock.packet.SetEntityMotionPacket
import org.cloudburstmc.protocol.bedrock.packet.UpdateAbilitiesPacket
import kotlin.math.cos
import kotlin.math.sin

class MotionFly : BaseModule(
    name        = "MotionFly",
    category    = ModuleCategory.MOVEMENT,
    description = "Motion paketi tabanlı uçuş - Lifeboat Bypass"
) {
    // REFERANS DOSYADAKİ AYARLAR - AYNI DEFAULT DEĞERLER
    private val horizontalSpeed = float("Horizontal Speed", 3.5f, 0.5f, 10.0f)
    private val verticalSpeed = float("Vertical Speed", 1.5f, 0.5f, 5.0f)
    private val glideSpeed = float("Glide Speed", 0.1f, -0.01f, 1.0f)
    private val bypassMode = bool("Lifeboat Bypass", true)  // REFERANS DOSYADA VAR
    private val shortcut = bool("Shortcut", false)

    @Volatile private var canFly = false
    @Volatile private var lastSession: RubidiumRelaySession? = null

    // REFERANS DOSYADAKİ FLY PACKET - AYNI
    private val flyPacket = UpdateAbilitiesPacket().apply {
        playerPermission = PlayerPermission.OPERATOR
        commandPermission = CommandPermission.OWNER
        uniqueEntityId = -1
        abilityLayers.add(AbilityLayer().apply {
            layerType = AbilityLayer.Type.BASE
            abilitiesSet.addAll(Ability.entries.toTypedArray())
            abilityValues.addAll(
                arrayOf(
                    Ability.BUILD,
                    Ability.MINE,
                    Ability.DOORS_AND_SWITCHES,
                    Ability.OPEN_CONTAINERS,
                    Ability.ATTACK_PLAYERS,
                    Ability.ATTACK_MOBS,
                    Ability.OPERATOR_COMMANDS,
                    Ability.MAY_FLY,
                    Ability.FLY_SPEED,
                    Ability.WALK_SPEED
                )
            )
            walkSpeed = 0.1f
            flySpeed = 0.5f
        })
    }

    // REFERANS DOSYADAKİ RESET PACKET - AYNI
    private val resetPacket = UpdateAbilitiesPacket().apply {
        playerPermission = PlayerPermission.VISITOR
        commandPermission = CommandPermission.ANY
        uniqueEntityId = -1
        abilityLayers.add(AbilityLayer().apply {
            layerType = AbilityLayer.Type.BASE
            abilitiesSet.addAll(Ability.entries.toTypedArray())
            abilityValues.addAll(
                arrayOf(
                    Ability.BUILD,
                    Ability.MINE,
                    Ability.DOORS_AND_SWITCHES,
                    Ability.OPEN_CONTAINERS,
                    Ability.ATTACK_PLAYERS,
                    Ability.ATTACK_MOBS,
                    Ability.OPERATOR_COMMANDS,
                    Ability.FLY_SPEED,
                    Ability.WALK_SPEED
                )
            )
            walkSpeed = 0.1f
            flySpeed = 0.05f
        })
    }

    override fun onEnable() {
        super.onEnable()
        canFly = false
    }

    override fun onDisable() {
        super.onDisable()
        lastSession?.let { applyFlyAbilities(false, it) }
    }

    override fun onPacket(event: PacketEvent) {
        if (!isEnabled) return
        val pkt = event.packet
        if (pkt !is PlayerAuthInputPacket) return
        if (event.direction != PacketEvent.Direction.CLIENT_TO_SERVER) return

        lastSession = event.session
        applyFlyAbilities(true, event.session)

        // FIX (rubber-band): throttle kaldırıldı — artık HER gerçek input
        // paketinde tazeleniyor. Eskiden 50ms throttle, gerçek paketlerin
        // düzensiz varış aralığıyla (ağ jitter'ı) çakışınca ara sıra bir
        // tazeleme atlanıyordu; Minecraft fiziğinde hız darbesi her tick
        // sürtünmeyle (drag) sönümlendiği için bu boşluk, gerçek client'ta
        // "dur-kalk" tarzı düzensiz pozisyon delta'ları üretiyordu.
        //
        // FIX (rubber-band): jitterState kaldırıldı — eskiden dikey hız her
        // pakette ±0.05 arasında salınıyordu (sabit değil). Yüksek hızda
        // (3.5-4) bu salınım pozisyon delta'sındaki düzensizliği büyütüp
        // sunucunun ani-hızlanma toleransını aşmaya daha yatkın hale
        // getiriyordu — düz/sabit dikey hız ile bu kaldırıldı.

        // REFERANS DOSYADAKİ VERTICAL HESAPLAMA - AYNI
        val vertical = when {
            pkt.inputData.contains(PlayerAuthInputData.WANT_UP) -> verticalSpeed.value
            pkt.inputData.contains(PlayerAuthInputData.WANT_DOWN) -> -verticalSpeed.value
            bypassMode.value -> -glideSpeed.value.coerceAtLeast(-0.1f)  // Lifeboat bypass
            else -> glideSpeed.value
        }

        // REFERANS DOSYADAKİ MOTION HESAPLAMA - AYNI
        val inputX = pkt.motion.x
        val inputZ = pkt.motion.y

        val yawRad = Math.toRadians(pkt.rotation.y.toDouble()).toFloat()
        val sinYaw = sin(yawRad)
        val cosYaw = cos(yawRad)

        val strafe = inputX * horizontalSpeed.value
        val forward = inputZ * horizontalSpeed.value

        val motionX = strafe * cosYaw - forward * sinYaw
        val motionZ = forward * cosYaw + strafe * sinYaw

        // REFERANS DOSYADAKİ MOTION PACKET - jitter kaldırıldı, sabit hız
        val motionPacket = SetEntityMotionPacket().apply {
            runtimeEntityId = EntityTracker.selfRuntimeId
            motion = Vector3f.from(motionX, vertical, motionZ)
        }

        event.session.clientBound(motionPacket)
    }

    private fun applyFlyAbilities(enabled: Boolean, session: RubidiumRelaySession) {
        if (canFly == enabled) return
        val id = EntityTracker.selfUniqueId
        flyPacket.uniqueEntityId = id
        resetPacket.uniqueEntityId = id
        session.clientBound(if (enabled) flyPacket else resetPacket)
        canFly = enabled
    }
}