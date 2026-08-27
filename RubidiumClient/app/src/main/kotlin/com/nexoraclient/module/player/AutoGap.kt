package com.rubidiumclient.module.player

import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.events.PacketEventBus
import com.rubidiumclient.module.*
import com.rubidiumclient.utils.PlacementUtil
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.cloudburstmc.math.vector.Vector3f
import org.cloudburstmc.math.vector.Vector3i
import org.cloudburstmc.protocol.bedrock.data.inventory.ContainerId
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventoryActionData
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventorySource
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventoryTransactionType
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.ItemUseTransaction
import org.cloudburstmc.protocol.bedrock.packet.InventoryTransactionPacket

// Can belirlenen esigin altina dusunce envanterdeki golden apple/enchanted
// golden apple'i otomatik yer. Gercek Bedrock client'i yemeyi bir ITEM_USE
// transaction'i (actionType=CLICK_AIR) ile baslatir; sunucu item'in kullanim
// suresi (gapple icin ~32 tick) dolunca yemeyi kendisi tamamlar — biz sadece
// "kullanmaya basladim" paketini bir kere gonderiyoruz. O sure dolana kadar
// hotbar'i degistirmiyoruz (degistirmek vanilla'da yemeyi iptal eder), sonra
// eski hotbar slotuna geri donuyoruz.
class AutoGap : BaseModule(
    name        = "AutoGap",
    category    = ModuleCategory.PLAYER,
    description = "Can belirlenen esigin altina dusunce otomatik (enchanted) golden apple yer"
) {
    private val healthThreshold  = float("Health Threshold", 10f, 1f, 20f)
    private val preferEnchanted  = bool ("Prefer Enchanted",  true)
    private val eatCooldownMs    = int  ("Eat Cooldown (ms)", 1700, 500, 5000)
    private val shortcut         = bool ("Shortcut",          false)

    companion object {
        private const val TICK_MS         = 150L
        private const val EAT_DURATION_MS = 1700L // ~32 tick gapple yeme suresi
        private const val ITEM_GAPPLE     = "minecraft:golden_apple"
        private const val ITEM_ENCH_GAPPLE = "minecraft:enchanted_golden_apple"

        // Yenmeye baslandigi andan (revert'e kadar) true. Diger moduller
        // (CrystalAura/AnchorAura/BedAura/trap moduleri PlacementUtil.prepareItemForUse
        // uzerinden, HotbarSwitcherModule/ObsidianMinerModule dogrudan) bu sure
        // icinde hotbar/held item degistirmeyi atlar — cunku vanilla'da
        // held item degisimi yemeyi ANINDA iptal eder.
        @Volatile var isEating: Boolean = false
            private set
    }

    @Volatile private var tickJob: kotlinx.coroutines.Job? = null
    @Volatile private var lastEatMs = 0L

    override fun onEnable() {
        super.onEnable()
        lastEatMs = 0L
        isEating = false
        tickJob = launchTickLoop(TICK_MS) { tick() }
    }

    override fun onDisable() {
        tickJob?.cancel()
        tickJob = null
        isEating = false
        super.onDisable()
    }

    private fun tick() {
        if (isEating) return
        val session = PacketEventBus.currentSession ?: return
        if (EntityTracker.selfHealth > healthThreshold.value) return

        val now = System.currentTimeMillis()
        if (now - lastEatMs < eatCooldownMs.value) return

        val primary   = if (preferEnchanted.value) ITEM_ENCH_GAPPLE else ITEM_GAPPLE
        val secondary = if (preferEnchanted.value) ITEM_GAPPLE else ITEM_ENCH_GAPPLE

        val identifier = when {
            PlacementUtil.findItemInInventory(primary)   != null -> primary
            PlacementUtil.findItemInInventory(secondary) != null -> secondary
            else -> return
        }

        val prepared = PlacementUtil.prepareItemForUse(session, identifier, noSwitch = true) ?: return
        val airDef   = PlacementUtil.getBlockDefinition(session, "minecraft:air") ?: return

        lastEatMs = now
        isEating = true

        session.serverBound(InventoryTransactionPacket().apply {
            transactionType          = InventoryTransactionType.ITEM_USE
            actionType               = 1 // CLICK_AIR — havada kullan (yeme/icme baslangici)
            blockPosition             = Vector3i.ZERO
            blockFace                 = -1
            hotbarSlot               = prepared.slot
            itemInHand               = prepared.item
            playerPosition           = Vector3f.from(EntityTracker.selfX, EntityTracker.selfY, EntityTracker.selfZ)
            clickPosition             = Vector3f.ZERO
            blockDefinition          = airDef
            triggerType              = ItemUseTransaction.TriggerType.PLAYER_INPUT
            clientInteractPrediction = ItemUseTransaction.PredictedResult.SUCCESS
            actions.add(
                InventoryActionData(
                    InventorySource.fromContainerWindowId(ContainerId.INVENTORY),
                    prepared.slot, prepared.item, prepared.item
                )
            )
        })

        scope.launch {
            delay(EAT_DURATION_MS)
            PlacementUtil.revert(session, prepared)
            isEating = false
        }
    }
}
