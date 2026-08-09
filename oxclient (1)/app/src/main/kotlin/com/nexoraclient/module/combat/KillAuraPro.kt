package com.rubidiumclient.module.combat

import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.core.relay.RubidiumRelaySession
import com.rubidiumclient.events.PacketEvent
import com.rubidiumclient.events.PacketEventBus
import com.rubidiumclient.module.*
import com.rubidiumclient.module.social.isFriendEntity
import com.rubidiumclient.utils.CritLock
import com.rubidiumclient.utils.InventoryUtil
import com.rubidiumclient.utils.MathUtil
import com.rubidiumclient.utils.PacketUtil
import com.rubidiumclient.utils.RotationUtil
import kotlinx.coroutines.*
import org.cloudburstmc.math.vector.Vector3f
import org.cloudburstmc.protocol.bedrock.data.PlayerAuthInputData
import org.cloudburstmc.protocol.bedrock.packet.PlayerAuthInputPacket

class KillAuraPro : BaseModule(
    name        = "KillAuraPro",
    category    = ModuleCategory.COMBAT,
    description = "Silent burst-attack, garantili kritik"
), PacketEventBus.PacketListener {

    private val cpsMin           = int  ("CPS Min",           18,    1,   50)
    private val cpsMax           = int  ("CPS Max",           20,    1,   50)
    private val range            = float("Range",             10f,   1f,  18f)
    private val maxTargets       = int  ("Max Targets",        3,    1,   15)
    private val ignoreFriends    = bool ("Ignore Friends",    true)
    private val alwaysCrit       = bool ("Always Crit",       true)
    private val headLock         = bool ("Head Lock",         true)
    private val headLockSmooth   = float("Head Lock Smooth",  0.8f,  0.01f, 1f)
    private val noRotation       = bool ("No Rotation",       false)
    private val jitterRotation   = bool ("Jitter Rotation",   true)
    private val instantSnap      = bool ("Instant Snap",      false)
    private val prediction       = float("Prediction",        0.1f,  0f,   0.5f)
    private val switchDelay      = int  ("Switch Delay",      250,   0,    2000)
    private val forceNoCooldown  = bool ("Force No-Cooldown", false)
    private val autoWeapon       = bool ("Auto Weapon",       false)
    private val antiBot          = bool ("Anti Bot",          true)
    private val shortcut         = bool ("Shortcut",          false)

    @Volatile private var lastAttackMs   = 0L
    @Volatile private var lastScanMs     = 0L
    @Volatile private var pendingAttack  = false
    @Volatile private var critPending    = false
    @Volatile private var cachedTargets: List<EntityTracker.TrackedEntity> = emptyList()
    @Volatile private var headLockYaw    = 0f
    @Volatile private var headLockPitch  = 0f
    @Volatile private var lastPrimaryRid = -1L
    @Volatile private var lastSwitchMs   = 0L

    private var tickJob: Job? = null

    companion object {
        private const val CRIT_LOCK_KEY = "crit-injection"
    }

    override fun onEnable() {
        super.onEnable()
        lastAttackMs  = 0L
        lastScanMs    = 0L
        pendingAttack = false
        critPending   = false
        cachedTargets = emptyList()
        headLockYaw   = EntityTracker.selfYaw
        headLockPitch = EntityTracker.selfPitch
        lastPrimaryRid = -1L
        lastSwitchMs   = 0L
        PacketEventBus.register(this)
        tickJob = scope.launch { tickLoop() }
    }

    override fun onDisable() {
        tickJob?.cancel()
        PacketEventBus.unregister(this)
        super.onDisable()
    }

    override fun onPacket(event: PacketEvent) {
        if (!isEnabled) return
        if (event.direction != PacketEvent.Direction.CLIENT_TO_SERVER) return
        val pkt = event.packet as? PlayerAuthInputPacket ?: return

        val targets = cachedTargets
        val primary = targets.firstOrNull()

        if (headLock.value && primary != null) {
            val (px, py, pz) = primary.predictedPosition(prediction.value)
            val rot = RotationUtil.toPoint(px, py + 1.62f, pz)

            when {
                instantSnap.value -> {
                    headLockYaw   = rot.yaw
                    headLockPitch = rot.pitch
                }
                jitterRotation.value -> {
                    val smoothed = RotationUtil.smoothTo(headLockYaw, headLockPitch, rot, baseFactor = headLockSmooth.value)
                    headLockYaw   = smoothed.yaw
                    headLockPitch = smoothed.pitch
                }
                else -> {
                    headLockYaw   = smoothYaw(headLockYaw, rot.yaw, headLockSmooth.value)
                    headLockPitch = smoothPitch(headLockPitch, rot.pitch, headLockSmooth.value)
                }
            }

            if (!noRotation.value) {
                pkt.rotation = Vector3f.from(headLockPitch, headLockYaw, headLockYaw)
                EntityTracker.selfYaw   = headLockYaw
                EntityTracker.selfPitch = headLockPitch
            }
        }

        if (critPending && alwaysCrit.value && primary != null) {
            if (CritLock.tryAcquire(CRIT_LOCK_KEY)) {
                pkt.inputData.add(PlayerAuthInputData.JUMPING)
                CritLock.release(CRIT_LOCK_KEY)
            }
            critPending = false
        }

        if (!pendingAttack || primary == null) {
            event.cancelAndReplace(pkt)
            return
        }

        pendingAttack = false
        val session = event.session

        if (autoWeapon.value) autoSwitchWeapon(session)
        val slot = EntityTracker.selfHotbarSlot.coerceIn(0, 8)

        targets.take(maxTargets.value).forEach { t ->
            val (px, py, pz) = t.predictedPosition(prediction.value)
            val click = Vector3f.from(px, py + 1.5f, pz)
            PacketUtil.sendSwing(session)
            PacketUtil.sendAttack(session, t.runtimeId, slot, click)
        }

        event.cancelAndReplace(pkt)
    }

    private suspend fun tickLoop() {
        while (currentCoroutineContext().isActive) {
            if (isEnabled) tick()
            delay(5L)
        }
    }

    private fun tick() {
        val now = System.currentTimeMillis()

        if (!forceNoCooldown.value) {
            val delayMs = MathUtil.cpsToDelayMs(cpsMin.value, cpsMax.value)
            if (now - lastAttackMs < delayMs) return
        }

        if (now - lastScanMs >= 50L) {
            cachedTargets = selectTargets()
            lastScanMs    = now
        }

        if (cachedTargets.isEmpty()) return

        lastAttackMs  = now
        critPending   = alwaysCrit.value && EntityTracker.selfOnGround
        pendingAttack = true
    }

    private fun selectTargets(): List<EntityTracker.TrackedEntity> {
        val sx = EntityTracker.selfX; val sy = EntityTracker.selfY; val sz = EntityTracker.selfZ
        val raw = EntityTracker.getEntitiesInRange(range.value)
        val result = ArrayList<EntityTracker.TrackedEntity>(raw.size)
        for (e in raw) {
            if (!e.isPlayer || e.runtimeId == EntityTracker.selfRuntimeId) continue
            if (ignoreFriends.value && e.isFriendEntity) continue
            if (antiBot.value && e.isLikelyBot()) continue
            result.add(e)
        }
        result.sortBy { it.health }

        val now = System.currentTimeMillis()
        if (result.isNotEmpty()) {
            val top = result[0]
            if (top.runtimeId != lastPrimaryRid && now - lastSwitchMs < switchDelay.value) {
                val kept = result.find { it.runtimeId == lastPrimaryRid }
                if (kept != null) {
                    result.remove(kept)
                    result.add(0, kept)
                } else {
                    lastPrimaryRid = top.runtimeId
                    lastSwitchMs   = now
                }
            } else if (top.runtimeId != lastPrimaryRid) {
                lastPrimaryRid = top.runtimeId
                lastSwitchMs   = now
            }
        }

        return result
    }

    private fun autoSwitchWeapon(session: RubidiumRelaySession) {
        val wantTrident = EntityTracker.selfIsRaining || EntityTracker.selfInWater
        val desiredSlot = if (wantTrident) {
            findHotbarSlot { it == "minecraft:trident" } ?: findHotbarSlot { it.endsWith("_sword") }
        } else {
            findHotbarSlot { it.endsWith("_sword") } ?: findHotbarSlot { it == "minecraft:trident" }
        }

        if (desiredSlot != null && desiredSlot != EntityTracker.selfHotbarSlot) {
            InventoryUtil.sendHotbarSelect(session, desiredSlot)
            EntityTracker.selfHotbarSlot = desiredSlot
        }
    }

    private fun findHotbarSlot(predicate: (String) -> Boolean): Int? {
        for (slot in InventoryUtil.HOTBAR_START..InventoryUtil.HOTBAR_END) {
            val item = EntityTracker.getInventoryItem(slot) ?: continue
            val id = InventoryUtil.resolveIdentifier(item) ?: continue
            if (predicate(id)) return slot
        }
        return null
    }

    private fun EntityTracker.TrackedEntity.isLikelyBot() = name.isBlank() || uniqueId == 0L

    private fun smoothYaw(cur: Float, tgt: Float, f: Float): Float {
        var d = tgt - cur
        if (d > 180f) d -= 360f; if (d < -180f) d += 360f
        var r = (cur + d * f) % 360f
        if (r > 180f) r -= 360f; if (r < -180f) r += 360f
        return r
    }

    private fun smoothPitch(cur: Float, tgt: Float, f: Float) =
        (cur + (tgt - cur) * f).coerceIn(-90f, 90f)
}
