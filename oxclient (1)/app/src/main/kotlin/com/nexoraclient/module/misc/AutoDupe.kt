package com.rubidiumclient.module.misc

import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.events.PacketEvent
import com.rubidiumclient.module.BaseModule
import com.rubidiumclient.module.ModuleCategory
import com.rubidiumclient.utils.InventoryUtil
import org.cloudburstmc.math.vector.Vector3i
import org.cloudburstmc.nbt.NbtMap
import org.cloudburstmc.nbt.NbtMapBuilder
import org.cloudburstmc.protocol.bedrock.data.definitions.ItemDefinition
import org.cloudburstmc.protocol.bedrock.data.inventory.*
import org.cloudburstmc.protocol.bedrock.data.inventory.itemstack.request.ItemStackRequest
import org.cloudburstmc.protocol.bedrock.data.inventory.itemstack.request.ItemStackRequestSlotData
import org.cloudburstmc.protocol.bedrock.data.inventory.itemstack.response.ItemStackResponseStatus
import org.cloudburstmc.protocol.bedrock.data.inventory.itemstack.request.action.*
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventorySource
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventoryTransactionType
import org.cloudburstmc.protocol.bedrock.packet.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class AutoDupe : BaseModule(
    name = "Dupe",
    category = ModuleCategory.MISC,
    description = "Gelişmiş envanter manipülasyonu ve dupe araçları"
) {
    enum class DupeMode {
        GHOST,          // Drop + kopyala (ghost item)
        NBT_EXPLOIT,    // NBT bombası ile item kopyalama
        TRANSACTION,    // Transaction paketini spam'le
        CRAFTING,       // Crafting output'u kopyala
        CHEST_DESYNC,   // Sandık desync
        PACKET_SPAM     // Packet spam
    }

    private val mode = enum("Mode", DupeMode.GHOST)
    private val delay = int("Delay (ms)", 100, 50, 500)
    private val spamCount = int("Spam Count", 5, 1, 20)
    private val nbtSize = int("NBT Size (KB)", 64, 8, 512)

    private var tickJob: kotlinx.coroutines.Job? = null
    private var counter = 0
    private val requestIdCounter = AtomicInteger(1)

    private val trackedContainers = ConcurrentHashMap<Int, TrackedContainer>()
    private val netIdCache = ConcurrentHashMap<Int, ItemData>()

    data class TrackedContainer(
        val windowId: Int,
        val type: ContainerType,
        val pos: Vector3i? = null,
        var contents: List<ItemData> = emptyList(),
        var isOpen: Boolean = true
    )

    override fun onEnable() {
        super.onEnable()
        trackedContainers.clear()
        netIdCache.clear()
        counter = 0
        tickJob = launchTickLoop(delay.value.toLong()) { tick() }
    }

    override fun onDisable() {
        tickJob?.cancel()
        tickJob = null
        trackedContainers.clear()
        netIdCache.clear()
        super.onDisable()
    }

    override fun onPacket(event: PacketEvent) {
        if (!isEnabled) return
        val session = event.session ?: return

        when (val p = event.packet) {
            is ContainerOpenPacket -> handleContainerOpen(p, session)
            is ContainerClosePacket -> handleContainerClose(p, session)
            is InventoryContentPacket -> handleInventoryContent(p, session)
            is InventorySlotPacket -> handleInventorySlot(p, session)
            is ItemStackResponsePacket -> handleItemStackResponse(p, session)
            is ItemStackRequestPacket -> handleItemStackRequest(p, event, session)
            is InventoryTransactionPacket -> handleTransaction(p, event, session)
            is MobEquipmentPacket -> handleMobEquipment(p, session)
            is PlayerHotbarPacket -> handlePlayerHotbar(p)
        }
    }

    private fun handleContainerOpen(p: ContainerOpenPacket, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        trackedContainers[p.id.toInt()] = TrackedContainer(
            windowId = p.id.toInt(),
            type = p.type,
            pos = p.blockPosition
        )
    }

    private fun handleContainerClose(p: ContainerClosePacket, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        val windowId = p.id.toInt()
        if (mode.value == DupeMode.CHEST_DESYNC) {
            val container = trackedContainers[windowId]
            if (container != null && container.isOpen && !p.isServerInitiated()) {
                val restore = InventoryContentPacket().apply {
                    containerId = windowId
                    contents = container.contents
                }
                session.clientBound(restore)
                trackedContainers.remove(windowId)
            }
        } else {
            trackedContainers.remove(windowId)
        }
    }

    private fun handleInventoryContent(p: InventoryContentPacket, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        trackedContainers[p.containerId]?.let { it.contents = p.contents.toList() }
        p.contents.forEach { if (it.count > 0 && it.netId != 0) netIdCache[it.netId] = it }
    }

    private fun handleInventorySlot(p: InventorySlotPacket, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        if (p.item.count > 0 && p.item.netId != 0) netIdCache[p.item.netId] = p.item
    }

    private fun handleItemStackResponse(p: ItemStackResponsePacket, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        for (response in p.entries) {
            if (response.result != ItemStackResponseStatus.OK) continue
            for (container in response.containers) {
                for (slotInfo in container.items) {
                    if (slotInfo.count > 0) {
                        val cached = netIdCache[slotInfo.stackNetworkId]
                        if (cached != null) {
                            netIdCache[slotInfo.stackNetworkId] = cached.toBuilder().count(slotInfo.count).build()
                        }
                    }
                }
            }
        }
    }

    private fun handleItemStackRequest(p: ItemStackRequestPacket, event: PacketEvent, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        when (mode.value) {
            DupeMode.GHOST -> handleGhost(p, event, session)
            DupeMode.NBT_EXPLOIT -> handleNBTExploit(p, event, session)
            DupeMode.CRAFTING -> handleCrafting(p, event, session)
            DupeMode.PACKET_SPAM -> handlePacketSpam(p, event, session)
            else -> {}
        }
    }

    // ============================================================
    //  GHOST DUPE: DropAction'ı iptal et, item'i iki slota kopyala
    // ============================================================
    private fun handleGhost(p: ItemStackRequestPacket, event: PacketEvent, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        for (req in p.requests) {
            val drop = req.actions.firstOrNull { it is DropAction } as? DropAction ?: continue
            val source = drop.source
            val item = netIdCache[source.stackNetworkId] ?: continue
            if (item.count <= 0) continue

            val dest1 = findEmptyHotbarSlot()
            val dest2 = dest1?.let { findEmptyHotbarSlot(it) }
            if (dest1 == null || dest2 == null) continue

            event.cancel()

            val destData1 = ItemStackRequestSlotData(
                ContainerSlotType.HOTBAR_AND_INVENTORY,
                dest1,
                source.stackNetworkId,
                FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
            )
            val destData2 = ItemStackRequestSlotData(
                ContainerSlotType.HOTBAR_AND_INVENTORY,
                dest2,
                source.stackNetworkId,
                FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
            )

            // Aynı item'i iki farklı slota kopyala
            val take = TakeAction(drop.count, source, destData1)
            val place = PlaceAction(drop.count, source, destData2)

            val newReq = ItemStackRequest(
                requestIdCounter.getAndIncrement(),
                arrayOf(take, place),
                emptyArray()
            )
            session.serverBound(ItemStackRequestPacket().apply { requests.add(newReq) })
            return
        }
    }

    // ============================================================
    //  NBT EXPLOIT: Dev NBT ekleyerek item'i kopyala
    // ============================================================
    private fun handleNBTExploit(p: ItemStackRequestPacket, event: PacketEvent, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        for (req in p.requests) {
            // TakeAction veya DropAction yakala
            val action = req.actions.firstOrNull { it is TakeAction || it is DropAction }
            if (action == null) continue

            val source = when (action) {
                is TakeAction -> action.source
                is DropAction -> action.source
                else -> continue
            }

            val item = netIdCache[source.stackNetworkId] ?: continue
            if (item.count <= 0) continue

            event.cancel()

            // 1. Orijinal item'ı koru
            val originalItem = item

            // 2. NBT bombası oluştur (devasa NBT)
            val bombItem = createNbtBomb(originalItem)
            netIdCache[bombItem.netId] = bombItem

            // 3. Bombayı envantere gönder (client-side)
            val bombSlot = findEmptyHotbarSlot() ?: EntityTracker.selfHotbarSlot
            val slotPacket = InventorySlotPacket().apply {
                containerId = 0
                slot = bombSlot
                setItem(bombItem)
            }
            session.clientBound(slotPacket)

            // 4. Orijinal item'ı al (TakeAction)
            val sourceData = ItemStackRequestSlotData(
                ContainerSlotType.HOTBAR_AND_INVENTORY,
                source.slot,
                source.stackNetworkId,
                FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
            )
            val destData = ItemStackRequestSlotData(
                ContainerSlotType.HOTBAR_AND_INVENTORY,
                bombSlot,
                bombItem.netId,
                FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
            )

            // TakeAction: orijinal item'ı al -> bomb slotuna koy
            val takeOriginal = TakeAction(1, sourceData, destData)

            // 5. Bir de bombayı kopyala (PlaceAction)
            val bombSource = ItemStackRequestSlotData(
                ContainerSlotType.HOTBAR_AND_INVENTORY,
                bombSlot,
                bombItem.netId,
                FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
            )
            val bombDest = ItemStackRequestSlotData(
                ContainerSlotType.HOTBAR_AND_INVENTORY,
                findEmptyHotbarSlot(bombSlot) ?: 0,
                bombItem.netId,
                FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
            )
            val placeBomb = PlaceAction(1, bombSource, bombDest)

            // 6. İki action'ı tek request'te gönder
            val newReq = ItemStackRequest(
                requestIdCounter.getAndIncrement(),
                arrayOf(takeOriginal, placeBomb),
                emptyArray()
            )
            session.serverBound(ItemStackRequestPacket().apply { requests.add(newReq) })

            // 7. Ekstra: Bombayı server'a da göster (ItemStackRequest ile)
            val bombRequest = ItemStackRequest(
                requestIdCounter.getAndIncrement(),
                arrayOf(
                    TakeAction(1, bombSource, bombSource),
                    PlaceAction(1, bombSource, bombSource)
                ),
                emptyArray()
            )
            session.serverBound(ItemStackRequestPacket().apply { requests.add(bombRequest) })
        }
    }

    // ============================================================
    //  CRAFTING DUPE: Çıktıyı alırken grid'e geri koy
    // ============================================================
    private fun handleCrafting(p: ItemStackRequestPacket, event: PacketEvent, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        for (req in p.requests) {
            val take = req.actions.firstOrNull { 
                it is TakeAction && it.destination.container == ContainerSlotType.CREATED_OUTPUT
            } as? TakeAction ?: continue

            val source = take.source
            val dest = take.destination

            event.cancel()

            val gridSlot = ItemStackRequestSlotData(
                ContainerSlotType.CRAFTING_INPUT,
                1,
                source.stackNetworkId,
                FullContainerName(ContainerSlotType.CRAFTING_INPUT, null)
            )

            // Çıktıyı grid'e geri koy
            val placeToGrid = PlaceAction(1, dest, gridSlot)
            // Grid'den tekrar al
            val takeFromGrid = TakeAction(1, gridSlot, dest)

            val newReq = ItemStackRequest(
                requestIdCounter.getAndIncrement(),
                arrayOf(placeToGrid, takeFromGrid),
                emptyArray()
            )
            session.serverBound(ItemStackRequestPacket().apply { requests.add(newReq) })
            return
        }
    }

    // ============================================================
    //  PACKET SPAM: Aynı request'i defalarca gönder
    // ============================================================
    private fun handlePacketSpam(p: ItemStackRequestPacket, event: PacketEvent, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        if (counter % 2 == 0) {
            repeat(spamCount.value.coerceAtMost(10)) {
                session.serverBound(p.clone())
            }
            event.cancel()
        }
    }

    // ============================================================
    //  TRANSACTION DUPE
    // ============================================================
    private fun handleTransaction(p: InventoryTransactionPacket, event: PacketEvent, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        if (mode.value != DupeMode.TRANSACTION || p.transactionType != InventoryTransactionType.NORMAL) return
        
        val hasContainer = p.actions.any { it.source.type == InventorySource.Type.CONTAINER }
        if (hasContainer && counter % 3 == 0) {
            event.cancel()
            session.serverBound(p.clone())
            session.serverBound(p.clone())
        }
    }

    private fun handleMobEquipment(p: MobEquipmentPacket, session: com.rubidiumclient.core.relay.RubidiumRelaySession) {
        if (p.runtimeEntityId != EntityTracker.selfRuntimeId) return
        if (p.item.count > 0 && p.item.netId != 0) netIdCache[p.item.netId] = p.item
    }

    private fun handlePlayerHotbar(p: PlayerHotbarPacket) {
        if (p.containerId == ContainerId.INVENTORY) {
            EntityTracker.selfHotbarSlot = p.selectedHotbarSlot
        }
    }

    // ============================================================
    //  YARDIMCI FONKSİYONLAR
    // ============================================================

    private fun findEmptyHotbarSlot(exclude: Int = -1): Int? {
        for (slot in 0..8) {
            if (slot == exclude) continue
            val item = EntityTracker.getInventoryItem(slot)
            if (item == null || item.count == 0) return slot
        }
        return null
    }

    private fun createNbtBomb(base: ItemData): ItemData {
        val size = nbtSize.value * 1024
        
        // Dev NBT oluştur
        val bombNbt = NbtMap.builder()
            .putInt("id", base.definition?.runtimeId ?: 1)
            .putInt("Damage", 0)
            .putInt("Count", base.count)
            .putByteArray("payload", ByteArray(size) { 0 })
            .putString("exploit", "x".repeat(1024))
            .putString("display", "{\"Name\":\"§cNBT Bomb\"}")
            .apply {
                // Çoklu nested tag ekle (okunması zor olsun)
                for (i in 0..10) {
                    val nested = NbtMap.builder()
                        .putInt("layer_$i", i)
                        .putString("data_$i", "x".repeat(512))
                        .build()
                    putCompound("nested_$i", nested)
                }
            }
            .build()

        val dummyDef = object : ItemDefinition {
            override fun getRuntimeId(): Int = base.definition?.runtimeId ?: 1
            override fun getIdentifier(): String = base.definition?.identifier ?: "minecraft:air"
            override fun isComponentBased(): Boolean = false
        }

        return ItemData.builder()
            .definition(dummyDef)
            .netId(requestIdCounter.getAndIncrement())
            .count(base.count)
            .damage(0)
            .tag(bombNbt)
            .usingNetId(true)
            .build()
    }

    // ============================================================
    //  TICK LOOP (Periyodik işlemler)
    // ============================================================

    private fun tick() {
        counter++
        val session = com.rubidiumclient.events.PacketEventBus.currentSession ?: return

        when (mode.value) {
            DupeMode.GHOST -> {
                // Periyodik drop denemesi
                if (counter % 10 == 0) {
                    val held = EntityTracker.getHeldItem()
                    if (held != null && held.count > 0 && held.netId != 0) {
                        val source = ItemStackRequestSlotData(
                            ContainerSlotType.HOTBAR_AND_INVENTORY,
                            EntityTracker.selfHotbarSlot,
                            held.netId,
                            FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
                        )
                        val drop = DropAction(1, source, false)
                        val req = ItemStackRequest(
                            requestIdCounter.getAndIncrement(),
                            arrayOf(drop),
                            emptyArray()
                        )
                        session.serverBound(ItemStackRequestPacket().apply { requests.add(req) })
                    }
                }
            }

            DupeMode.NBT_EXPLOIT -> {
                // Periyodik NBT bombası gönder
                if (counter % 15 == 0) {
                    val held = EntityTracker.getHeldItem()
                    if (held != null && held.count > 0) {
                        val bomb = createNbtBomb(held)
                        netIdCache[bomb.netId] = bomb

                        // Bombayı envantere yerleştir
                        val slotPkt = InventorySlotPacket().apply {
                            containerId = 0
                            slot = EntityTracker.selfHotbarSlot
                            item = bomb
                        }
                        session.clientBound(slotPkt)

                        // Bombayı kopyalamayı dene
                        val source = ItemStackRequestSlotData(
                            ContainerSlotType.HOTBAR_AND_INVENTORY,
                            EntityTracker.selfHotbarSlot,
                            bomb.netId,
                            FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
                        )
                        val dest = ItemStackRequestSlotData(
                            ContainerSlotType.HOTBAR_AND_INVENTORY,
                            findEmptyHotbarSlot(EntityTracker.selfHotbarSlot) ?: 0,
                            bomb.netId,
                            FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
                        )
                        val take = TakeAction(1, source, dest)
                        val place = PlaceAction(1, source, dest)
                        val req = ItemStackRequest(
                            requestIdCounter.getAndIncrement(),
                            arrayOf(take, place),
                            emptyArray()
                        )
                        session.serverBound(ItemStackRequestPacket().apply { requests.add(req) })
                    }
                }
            }

            DupeMode.CHEST_DESYNC -> {
                if (counter % 20 == 0) {
                    for ((windowId, container) in trackedContainers) {
                        if (container.isOpen && container.contents.isNotEmpty()) {
                            val close = ContainerClosePacket().apply {
                                id = windowId.toByte()
                                type = ContainerType.CONTAINER
                                setServerInitiated(false)
                            }
                            session.serverBound(close)
                            container.isOpen = false
                            val restore = InventoryContentPacket().apply {
                                containerId = windowId
                                contents = container.contents
                            }
                            session.clientBound(restore)
                            break
                        }
                    }
                }
            }

            DupeMode.PACKET_SPAM -> {
                if (counter % 5 == 0) {
                    val held = EntityTracker.getHeldItem()
                    if (held != null && held.count > 0) {
                        val source = ItemStackRequestSlotData(
                            ContainerSlotType.HOTBAR_AND_INVENTORY,
                            EntityTracker.selfHotbarSlot,
                            held.netId,
                            FullContainerName(ContainerSlotType.HOTBAR_AND_INVENTORY, null)
                        )
                        val drop = DropAction(1, source, false)
                        val req = ItemStackRequest(
                            requestIdCounter.getAndIncrement(),
                            arrayOf(drop),
                            emptyArray()
                        )
                        val pkt = ItemStackRequestPacket().apply { requests.add(req) }
                        repeat(spamCount.value.coerceAtMost(5)) { session.serverBound(pkt.clone()) }
                    }
                }
            }

            else -> {}
        }
    }
}