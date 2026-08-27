package com.rubidiumclient.module.combat

import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.core.relay.RubidiumRelaySession
import com.rubidiumclient.events.PacketEventBus
import com.rubidiumclient.module.BaseModule
import com.rubidiumclient.module.ModuleCategory
import com.rubidiumclient.module.social.isFriendEntity
import com.rubidiumclient.utils.MathUtil
import com.rubidiumclient.utils.PlacementUtil
import com.rubidiumclient.utils.WorldBlockTracker
import org.cloudburstmc.math.vector.Vector3i
import kotlin.math.floor

class BedAura : BaseModule(
    name        = "BedAura",
    category    = ModuleCategory.COMBAT,
    description = "Hedefin yanına yatak koyup patlatır (Nether/End)"
) {
    companion object {
        private const val TICK_MS           = 150L
        private const val ACTIVATE_DELAY_MS = 200L

        private val NEIGHBOR_OFFSETS = listOf(
            Triple(1, 0, 0), Triple(-1, 0, 0),
            Triple(0, 0, 1), Triple(0, 0, -1)
        )
    }

    private val targetRange  = int("Target Range", 8, 2, 16)
    private val friendSkip   = bool("Friend Skip", true)
    private val placeRange   = int("Place Range", 6, 2, 12)
    private val bedIdentifier = string("Bed", "minecraft:red_bed")
    private val noSwitch      = bool("No Switch", true)
    private val cooldownMs    = int("Cooldown (ms)", 1500, 200, 5000)
    private val requireNetherOrEnd = bool("Require Nether/End", true)
    private val shortcut = bool("Shortcut", false)

    private val NON_SOLID = setOf(
        "minecraft:air", "minecraft:water", "minecraft:flowing_water",
        "minecraft:lava", "minecraft:flowing_lava",
        "minecraft:void_air", "minecraft:cave_air"
    )

    private data class Attempt(val bedPos: Vector3i, val armedAt: Long)

    @Volatile private var active: Attempt? = null
    @Volatile private var lastAttemptMs = 0L
    @Volatile private var tickJob: kotlinx.coroutines.Job? = null

    override fun onEnable() {
        super.onEnable()
        active = null
        tickJob?.cancel()
        tickJob = launchTickLoop(TICK_MS) { tick() }
    }

    override fun onDisable() {
        tickJob?.cancel(); tickJob = null
        super.onDisable()
        active = null
    }

    private fun tick() {
        if (requireNetherOrEnd.value && EntityTracker.selfDimension == 0) return
        val session = PacketEventBus.currentSession ?: return

        active?.let { a ->
            if (System.currentTimeMillis() - a.armedAt >= ACTIVATE_DELAY_MS) {
                PlacementUtil.sendInteract(session, a.bedPos, bedIdentifier.value)
                active = null
            }
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastAttemptMs < cooldownMs.value) return

        val target = nearestEnemy() ?: return
        attemptPlace(session, target)
    }

    private fun nearestEnemy(): EntityTracker.TrackedEntity? {
        if (EntityTracker.selfRuntimeId <= 0L) return null
        val sx = EntityTracker.selfX; val sy = EntityTracker.selfY; val sz = EntityTracker.selfZ
        return EntityTracker.getPlayers(targetRange.value.toFloat())
            .asSequence()
            .filter { it.runtimeId != EntityTracker.selfRuntimeId }
            .filter { !friendSkip.value || !it.isFriendEntity }
            .minByOrNull { MathUtil.dist3sq(it.x, it.y, it.z, sx, sy, sz) }
    }

    private fun isFreeSpot(hasData: Boolean, pos: Vector3i): Boolean {
        if (!hasData) return true
        val id = WorldBlockTracker.getBlockIdentifier(pos.x, pos.y, pos.z) ?: return true
        return id in NON_SOLID
    }

    private fun hasSolidBelow(hasData: Boolean, pos: Vector3i): String? {
        val below = WorldBlockTracker.getBlockIdentifier(pos.x, pos.y - 1, pos.z)
        if (hasData && (below == null || below in NON_SOLID)) return null
        return below ?: "minecraft:obsidian"
    }

    private fun attemptPlace(session: RubidiumRelaySession, target: EntityTracker.TrackedEntity) {
        val tx = floor(target.x).toInt()
        val ty = floor(target.y).toInt()
        val tz = floor(target.z).toInt()

        val hasData = WorldBlockTracker.hasAnyTerrainData()

        // FIX: eskiden yatak hedefin TAM durduğu bloğa (dx=dy=dz=0)
        // konuluyordu — o blok hedef entity'nin kendi hitbox'ıyla çakıştığı
        // için sunucu placement'ı neredeyse her zaman reddediyordu. Ayrıca
        // yatak 2 bloklu bir eşya: ikinci yarının (herhangi bir yatay komşu)
        // da boş+altı solid olması gerekiyor, eskiden bu hiç kontrol
        // edilmiyordu. Artık hedefin çevresindeki 4 yatay komşu taranıyor,
        // hem kendisi hem de EN AZ BİR yatay komşusu boş olan ilk noktaya
        // yerleştiriliyor.
        var bedPos: Vector3i? = null
        var belowBlock: String? = null

        val centerCandidate = Vector3i.from(tx, ty, tz)
        for ((dx, _, dz) in NEIGHBOR_OFFSETS) {
            val candidate = Vector3i.from(tx + dx, ty, tz + dz)
            if (!isFreeSpot(hasData, candidate)) continue

            val below = hasSolidBelow(hasData, candidate) ?: continue

            val secondHalfOk = NEIGHBOR_OFFSETS.any { (ndx, _, ndz) ->
                val second = Vector3i.from(candidate.x + ndx, candidate.y, candidate.z + ndz)
                isFreeSpot(hasData, second) && hasSolidBelow(hasData, second) != null
            }
            if (!secondHalfOk) continue

            bedPos = candidate
            belowBlock = below
            break
        }

        if (bedPos == null) {
            if (isFreeSpot(hasData, centerCandidate)) {
                val below = hasSolidBelow(hasData, centerCandidate)
                if (below != null) {
                    bedPos = centerCandidate
                    belowBlock = below
                }
            }
        }

        if (bedPos == null || belowBlock == null) return

        val cx = bedPos.x + 0.5f; val cy = bedPos.y + 0.5f; val cz = bedPos.z + 0.5f
        if (MathUtil.dist3(cx, cy, cz, EntityTracker.selfX, EntityTracker.selfY + 1.62f, EntityTracker.selfZ) > placeRange.value) return

        lastAttemptMs = System.currentTimeMillis()

        val prepared = PlacementUtil.prepareItemForUse(session, bedIdentifier.value, noSwitch.value) ?: return
        val belowPos = Vector3i.from(bedPos.x, bedPos.y - 1, bedPos.z)
        val ok = PlacementUtil.sendPlacementUseRaw(session, prepared, belowPos, belowBlock, blockFace = 1)
        PlacementUtil.revert(session, prepared)
        if (!ok) return

        active = Attempt(bedPos, System.currentTimeMillis())
    }
}
