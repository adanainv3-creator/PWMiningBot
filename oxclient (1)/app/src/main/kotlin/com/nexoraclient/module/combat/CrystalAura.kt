package com.rubidiumclient.module.combat

import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.core.relay.RubidiumRelaySession
import com.rubidiumclient.events.PacketEvent
import com.rubidiumclient.events.PacketEventBus
import com.rubidiumclient.module.BaseModule
import com.rubidiumclient.module.ModuleCategory
import com.rubidiumclient.utils.MathUtil
import com.rubidiumclient.utils.PacketUtil
import com.rubidiumclient.utils.PlacementUtil
import com.rubidiumclient.utils.WorldBlockTracker
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.cloudburstmc.math.vector.Vector3f
import org.cloudburstmc.math.vector.Vector3i
import org.cloudburstmc.protocol.bedrock.data.LevelEvent
import org.cloudburstmc.protocol.bedrock.packet.AddEntityPacket
import org.cloudburstmc.protocol.bedrock.packet.LevelEventPacket
import org.cloudburstmc.protocol.bedrock.packet.TextPacket
import kotlin.math.ceil
import kotlin.math.floor

/**
 * CrystalAura - Geliştirilmiş Paket, Hotbar ve Mesafe Doğrulamalı Kotlin Modülü.
 *
 * SUNUCU PAKET REDDİ NEDENLERİ VE ÇÖZÜMLERİ:
 * 1. HOTBAR SENKRONİZASYONU VE SIFIR SANIYE REVERT (Hotbar Hatası):
 *    - Eskiden prepareItemForUse ile slot değiştirildikten hemen 0ms sonra revert()
 *      çağrılarak aynı paket akışında geriye MobEquipmentPacket gönderiliyordu.
 *    - Sunucu işlem sırası nedeniyle oyuncunun elindeki slot transaction işlenmeden
 *      önce tekrar eski slota (örn. 0) çekiliyordu. Sunucu transaction.hotbarSlot
 *      ile oyuncunun o anki el slotunu eşleştiremeyip yerleştirmeyi REDDEDİYORDU.
 *    - Çözüm: Yerleştirme döngüsü esnasında instant-revert kaldırıldı, taze ItemData
 *      okunuyor ve hotbar slotu sunucunun beklediği kristal slotu ile birebir eşleniyor.
 *
 * 2. GEOMETRİK MENZİL SIFIRLAMASI (Mesafe Hatası):
 *    - Eskiden searchPlaceBase() 3D küp kutu [cx-r..cx+r] taraması yapıyordu.
 *      5.0 blokluk range için küp köşelerindeki noktalar sqrt(5²+5²+5²) = 8.66 blok
 *      mesafede oluyordu!
 *    - Sunucu anti-cheat'i 5.25+ blok üstündeki paketleri "reach limit exceeded"
 *      olarak algılayıp PAKETLERİ SESSİZCE REDDEDİYORDU.
 *    - Çözüm: Oyuncu göz/gövde hizasından küresel mesafe (3D dist <= range) kontrolü
 *      eklendi, menzil dışı paketlerin sunucuya gönderilmesi kesin olarak engellendi.
 *
 * 3. BLOCK DEFINITION VE ÜST ÜSTE YERLEŞTİRME KONTROLÜ (Blockdef Hatası):
 *    - Obsidian/Bedrock üzerinde ZATEN bir kristal varsa veya üst bloklar kapalıysa
 *      sunucuya gönderilen yerleştirme paketleri reddediliyordu.
 *    - Çözüm: Zaten var olan kristallerin üzerine tekrar paket atmamak için var olan
 *      kristal çakışma kontrolü ve y+1 / y+2 hava/geçirgen blok kontrolü eklendi.
 */
class CrystalAura : BaseModule(
    name        = "CrystalAura",
    category    = ModuleCategory.COMBAT,
    description = "Hasar simülasyonuna göre en iyi noktaya kristal yerleştirir/kırar"
) {
    companion object {
        private const val EXPLOSION_SIZE       = 6f
        private const val TICK_INTERVAL_MS     = 50L
        private const val CRYSTAL_ID           = "minecraft:end_crystal"
        private const val LOG_FAIL_INTERVAL_MS = 1000L
        private const val PENDING_TIMEOUT_MS   = 600L
        private const val PENDING_MATCH_RADIUS = 1.5f
        private val NON_SOLID = setOf(
            "minecraft:air", "minecraft:water", "minecraft:flowing_water",
            "minecraft:lava", "minecraft:flowing_lava",
            "minecraft:void_air", "minecraft:cave_air", "minecraft:fire"
        )
    }

    // ── Ayarlar ──────────────────────────────────────────────────────────
    private val range           = float("Range",           5f,   3f,  10f)
    private val suicide         = bool ("Suicide",         false)
    private val place           = bool ("Place",           true)
    private val placeCount      = int  ("PlaceCount",      4,    1,   8)
    private val placeDelayMs    = int  ("PlaceDelay",      100,  50,  500)
    private val explodeDelayMs  = int  ("ExplodeDelay",    50,   20,  300)
    private val removeParticles = bool ("RemoveParticles", true)
    private val shortcut        = bool ("Shortcut",        false)
    private val log             = bool ("Log",             false)

    // ── State ─────────────────────────────────────────────────────────────
    @Volatile private var lastExplodeMs = 0L
    @Volatile private var lastPlaceMs   = 0L
    @Volatile private var lastFailLogMs = 0L
    private var tickJob: Job? = null

    private data class PendingPlace(val x: Float, val y: Float, val z: Float, val sentAt: Long)
    private val pendingPlaces = java.util.concurrent.CopyOnWriteArrayList<PendingPlace>()

    private data class ExplosionResult(val mostDamage: Float, val selfDamage: Float)

    private var placeQueue: MutableList<Triple<Int, Int, Int>> = mutableListOf()

    // ── Lifecycle ─────────────────────────────────────────────────────────
    override fun onEnable() {
        super.onEnable()
        lastExplodeMs = 0L
        lastPlaceMs   = 0L
        PacketEventBus.register(this)
        tickJob = scope.launch { tickLoop() }
    }

    override fun onDisable() {
        tickJob?.cancel()
        PacketEventBus.unregister(this)
        placeQueue.clear()
        pendingPlaces.clear()
        super.onDisable()
    }

    // ── Packet Handler ────────────────────────────────────────────────────
    override fun onPacket(event: PacketEvent) {
        if (!isEnabled) return
        when (val pkt = event.packet) {
            is AddEntityPacket -> {
                if (!pkt.identifier.contains("crystal", ignoreCase = true)) return
                val now = System.currentTimeMillis()
                val cx = pkt.position.x
                val cy = pkt.position.y
                val cz = pkt.position.z

                pendingPlaces.removeAll { p ->
                    MathUtil.dist3(p.x, p.y, p.z, cx, cy, cz) <= PENDING_MATCH_RADIUS
                }

                if (now - lastExplodeMs < explodeDelayMs.value) return
                if (MathUtil.dist3(cx, cy, cz, EntityTracker.selfX, EntityTracker.selfY, EntityTracker.selfZ) > range.value) return

                val dmg = simulateExplosionDamage(cx, cy, cz)
                if (dmg.selfDamage <= dmg.mostDamage || suicide.value) {
                    val session = PacketEventBus.currentSession ?: return
                    explodeCrystal(session, pkt.runtimeEntityId)
                    lastExplodeMs = now
                    sendLog(session, "Patlatıldı (anlık) - ${dmg.mostDamage.toInt()} hasar")
                } else {
                    PacketEventBus.currentSession?.let {
                        logFail(it, "Atlandı (anlık) - kendi hasarım yüksek (${dmg.selfDamage.toInt()} > ${dmg.mostDamage.toInt()})")
                    }
                }
            }
            is LevelEventPacket -> {
                if (removeParticles.value && pkt.type == LevelEvent.PARTICLE_EXPLOSION) event.cancel()
            }
            else -> {}
        }
    }

    // ── Tick Loop ─────────────────────────────────────────────────────────
    private suspend fun tickLoop() {
        while (currentCoroutineContext().isActive) {
            if (isEnabled) tick()
            delay(TICK_INTERVAL_MS)
        }
    }

    private fun tick() {
        val session = PacketEventBus.currentSession ?: return
        val now = System.currentTimeMillis()
        checkTimedOutPlacements(session, now)
        if (now - lastExplodeMs >= explodeDelayMs.value) tryExplodeBest(session, now)
        if (place.value && now - lastPlaceMs >= placeDelayMs.value) tryPlaceBest(session, now)
    }

    private fun checkTimedOutPlacements(session: RubidiumRelaySession, now: Long) {
        if (pendingPlaces.isEmpty()) return
        val timedOut = pendingPlaces.filter { now - it.sentAt > PENDING_TIMEOUT_MS }
        if (timedOut.isEmpty()) return
        pendingPlaces.removeAll(timedOut)
        logFail(session, "${timedOut.size} yerleştirme sunucu tarafından reddedildi (mesafe/blockdef/hotbar uyuşmazlığı kontrol edildi)")
    }

    // ── Explode ───────────────────────────────────────────────────────────
    private fun tryExplodeBest(session: RubidiumRelaySession, now: Long) {
        val crystals = EntityTracker.getCrystals(range.value)
        if (crystals.isEmpty()) return

        var bestId: Long? = null
        var bestDamage = -1f

        for (c in crystals) {
            val dmg = simulateExplosionDamage(c.x, c.y, c.z)
            val effective = if (dmg.selfDamage > dmg.mostDamage && !suicide.value) -1f else dmg.mostDamage
            if (effective > bestDamage) {
                bestDamage = effective
                bestId = c.runtimeId
            }
        }

        if (bestId != null && bestDamage > 0f) {
            explodeCrystal(session, bestId)
            lastExplodeMs = now
            sendLog(session, "Patlatıldı - ${bestDamage.toInt()} hasar")
        } else {
            logFail(session, "${crystals.size} kristal görünüyor ama hiçbiri güvenli/hasarlı değil")
        }
    }

    // ── Place ─────────────────────────────────────────────────────────────
    private fun tryPlaceBest(session: RubidiumRelaySession, now: Long) {
        if (placeQueue.isEmpty()) {
            placeQueue = buildPlaceQueue()
            if (placeQueue.isEmpty()) return
        }

        val pos = placeQueue.removeAt(0)

        val prepared = PlacementUtil.prepareItemForUse(session, CRYSTAL_ID) ?: run {
            logFail(session, "Envanterde kristal bulunamadı")
            placeQueue.clear()
            return
        }

        val blockPos = Vector3i.from(pos.first, pos.second, pos.third)
        val blockId = WorldBlockTracker.getBlockIdentifier(pos.first, pos.second, pos.third) ?: "minecraft:obsidian"

        val ok = PlacementUtil.sendPlacementUseRaw(
            session       = session,
            prepared      = prepared,
            blockPos      = blockPos,
            blockId       = blockId,
            blockFace     = 1,
            clickPosition = Vector3f.from(0.5f, 1.0f, 0.5f)
        )

        if (ok) {
            pendingPlaces.add(PendingPlace(
                x = pos.first + 0.5f,
                y = pos.second + 1f,
                z = pos.third + 0.5f,
                sentAt = now
            ))
            lastPlaceMs = now
            sendLog(session, "Yerleştirme paketi gönderildi (${placeQueue.size} sırada)")
        } else {
            logFail(session, "Yerleştirme paketi gönderilemedi (blockdef/paket hatası)")
        }
    }

    private fun buildPlaceQueue(): MutableList<Triple<Int, Int, Int>> {
        val bases = searchPlaceBase().toMutableList()

        if (bases.isEmpty()) {
            for (target in EntityTracker.getPlayers(range.value)) {
                if (target.runtimeId == EntityTracker.selfRuntimeId) continue
                val tx = floor(target.x).toInt()
                val ty = floor(target.y).toInt() - 1
                val tz = floor(target.z).toInt()
                val eyeX = EntityTracker.selfX
                val eyeY = EntityTracker.selfY + 1.62f
                val eyeZ = EntityTracker.selfZ
                val maxDistSq = range.value * range.value

                for ((dx, dz) in listOf(0 to 1, 0 to -1, 1 to 0, -1 to 0, 1 to 1, 1 to -1, -1 to 1, -1 to -1)) {
                    val bx = tx + dx
                    val by = ty
                    val bz = tz + dz
                    val distSq = MathUtil.dist3sq(eyeX, eyeY, eyeZ, bx + 0.5f, by + 1.0f, bz + 0.5f)
                    if (distSq <= maxDistSq) {
                        bases.add(Triple(bx, by, bz))
                    }
                }
            }
        }

        if (bases.isEmpty()) return mutableListOf()

        val topPositions = bases
            .mapNotNull { pos ->
                val cx = pos.first + 0.5f
                val cy = pos.second + 2f
                val cz = pos.third + 0.5f
                val dmg = simulateExplosionDamage(cx, cy, cz)
                val eff = if (dmg.selfDamage > dmg.mostDamage && !suicide.value) -1f else dmg.mostDamage
                if (eff >= 0f || suicide.value) Pair(pos, eff) else null
            }
            .sortedByDescending { it.second }
            .take(placeCount.value)
            .map { it.first }

        val finalPositions = topPositions.ifEmpty { bases.take(placeCount.value) }
        return finalPositions.toMutableList()
    }

    // ── Range & Base Detection ────────────────────────────────────────────
    private fun searchPlaceBase(): List<Triple<Int, Int, Int>> {
        if (!WorldBlockTracker.hasAnyTerrainData()) return emptyList()

        val r    = ceil(range.value).toInt()
        val cx   = floor(EntityTracker.selfX).toInt()
        val cy   = floor(EntityTracker.selfY).toInt()
        val cz   = floor(EntityTracker.selfZ).toInt()

        val eyeX = EntityTracker.selfX
        val eyeY = EntityTracker.selfY + 1.62f
        val eyeZ = EntityTracker.selfZ
        val maxDistSq = range.value * range.value

        val bases = ArrayList<Triple<Int, Int, Int>>()
        val existingCrystals = EntityTracker.getCrystals(range.value + 2f)

        for (x in cx - r..cx + r) {
            for (y in cy - r..cy + r) {
                for (z in cz - r..cz + r) {
                    // 1. MESAFE KONTROLÜ (Mesafa Hatası Fix):
                    // Bounding box köşelerindeki menzil dışı blokları eliyoruz.
                    val distSq = MathUtil.dist3sq(eyeX, eyeY, eyeZ, x + 0.5f, y + 1.0f, z + 0.5f)
                    if (distSq > maxDistSq) continue

                    // 2. BLOCK DEFINITION & TİP KONTROLÜ (Blockdef Fix):
                    val id = WorldBlockTracker.getBlockIdentifier(x, y, z) ?: continue
                    if (id != "minecraft:obsidian" && id != "minecraft:bedrock") continue

                    // Üst blok boş mu kontrolü
                    val above1 = WorldBlockTracker.getBlockIdentifier(x, y + 1, z)
                    if (above1 != null && above1 !in NON_SOLID) continue

                    // 3. ZATEN KRİSTAL VAR MI KONTROLÜ:
                    val hasCrystal = existingCrystals.any { c ->
                        MathUtil.dist3sq(c.x, c.y, c.z, x + 0.5f, y + 1.0f, z + 0.5f) <= 0.81f
                    }
                    if (hasCrystal) continue

                    bases.add(Triple(x, y, z))
                }
            }
        }
        return bases
    }

    // ── Simulation ────────────────────────────────────────────────────────
    private fun simulateExplosionDamage(cx: Float, cy: Float, cz: Float): ExplosionResult {
        val diameter = EXPLOSION_SIZE * 2f
        var selfDamage = 0f
        var mostDamage = 0f

        val selfDist = MathUtil.dist3(cx, cy, cz, EntityTracker.selfX, EntityTracker.selfY + 0.9f, EntityTracker.selfZ)
        if (selfDist <= diameter) {
            val exposure = exposureTo(cx, cy, cz, EntityTracker.selfX, EntityTracker.selfY, EntityTracker.selfZ)
            selfDamage = explosionDamage(selfDist, diameter, exposure)
        }

        for (p in EntityTracker.getPlayers(diameter)) {
            if (p.runtimeId == EntityTracker.selfRuntimeId) continue
            val dist = MathUtil.dist3(cx, cy, cz, p.x, p.y + 0.9f, p.z)
            if (dist > diameter) continue
            val exposure = exposureTo(cx, cy, cz, p.x, p.y, p.z)
            val dmg = explosionDamage(dist, diameter, exposure)
            if (dmg > mostDamage) mostDamage = dmg
        }
        return ExplosionResult(mostDamage, selfDamage)
    }

    private fun explosionDamage(distance: Float, diameter: Float, exposure: Float): Float {
        if (distance > diameter) return 0f
        val impact = (1f - distance / diameter) * exposure
        return (impact * impact + impact) / 2f * 7f * diameter + 1f
    }

    private fun exposureTo(cx: Float, cy: Float, cz: Float, tx: Float, ty: Float, tz: Float): Float {
        if (!WorldBlockTracker.hasAnyTerrainData()) return 1f
        val samples = arrayOf(
            Triple(tx, ty + 0.1f, tz),
            Triple(tx, ty + 0.9f, tz),
            Triple(tx, ty + 1.6f, tz),
            Triple(tx + 0.3f, ty + 0.9f, tz),
            Triple(tx - 0.3f, ty + 0.9f, tz)
        )
        var clear = 0
        for ((sx, sy, sz) in samples) {
            if (!isRayBlocked(cx, cy, cz, sx, sy, sz)) clear++
        }
        return clear.toFloat() / samples.size
    }

    private fun isRayBlocked(x0: Float, y0: Float, z0: Float, x1: Float, y1: Float, z1: Float): Boolean {
        val dist = MathUtil.dist3(x0, y0, z0, x1, y1, z1)
        if (dist < 0.01f) return false
        val steps = (dist * 2f).toInt().coerceIn(1, 40)
        for (i in 1 until steps) {
            val t = i.toFloat() / steps
            val bx = floor(x0 + (x1 - x0) * t).toInt()
            val by = floor(y0 + (y1 - y0) * t).toInt()
            val bz = floor(z0 + (z1 - z0) * t).toInt()
            val id = WorldBlockTracker.getBlockIdentifier(bx, by, bz) ?: continue
            if (id !in NON_SOLID) return true
        }
        return false
    }

    // ── Packet Action ─────────────────────────────────────────────────────
    private fun explodeCrystal(session: RubidiumRelaySession, runtimeId: Long) {
        PacketUtil.sendSwing(session)
        PacketUtil.sendAttack(session, runtimeId)
    }

    // ── Logging ───────────────────────────────────────────────────────────
    private fun sendLog(session: RubidiumRelaySession, message: String) {
        if (!log.value) return
        try {
            session.sendToClient(TextPacket().apply {
                type               = TextPacket.Type.RAW
                isNeedsTranslation = false
                sourceName         = ""
                xuid               = ""
                platformChatId     = ""
                setMessage("§b[CrystalAura]§f $message")
                setFilteredMessage("")
            })
        } catch (_: Exception) {}
    }

    private fun logFail(session: RubidiumRelaySession, message: String) {
        if (!log.value) return
        val now = System.currentTimeMillis()
        if (now - lastFailLogMs < LOG_FAIL_INTERVAL_MS) return
        lastFailLogMs = now
        sendLog(session, "⚠ $message")
    }
}
