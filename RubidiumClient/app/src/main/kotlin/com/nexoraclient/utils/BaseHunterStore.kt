package com.rubidiumclient.utils

import com.rubidiumclient.module.ModuleManager
import com.rubidiumclient.module.StringSetting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// AutoBaseFinder/AutoTravel bulunan konumlar için /sethome komutunu sunucuya
// atıyor — ama çoğu sunucudaki homes eklentisi ücretsiz oyuncuları 2 home ile
// sınırlıyor, 3. bulunan konum sunucu tarafında sessizce reddediliyor ("max 2
// konum kaydediyor" şikayetinin kaynağı bu, istemci kodunda bir limit yoktu).
// Bu obje bulunan/hedeflenen konumları CLIENT tarafında, sunucudan bağımsız
// olarak tutar; overlay'deki "Go" butonu buradan okuyup AutoTravel'ı o
// koordinata yönlendirir.
object BaseHunterStore {

    enum class SpotSource { AUTOTRAVEL, HUNT }

    data class SavedSpot(
        val name: String,
        val x: Float,
        val y: Float,
        val z: Float,
        val source: SpotSource,
        val timestamp: Long = System.currentTimeMillis()
    )

    private const val MAX_HUNT_SPOTS = 40

    // AutoTravel'ın o an ayarlı/varılan tek hedefi (Classic & Grid'de aynı
    // isimle gösterilir, listede tek satır).
    private val _currentTarget = MutableStateFlow<SavedSpot?>(null)
    val currentTarget: StateFlow<SavedSpot?> = _currentTarget.asStateFlow()

    // AutoBaseFinder ve AutoTravel'ın "Base Hunting" taramasıyla bulduğu tüm
    // depolama bloğu konumları — en yeni en üstte, üst limit MAX_HUNT_SPOTS.
    private val _huntSpots = MutableStateFlow<List<SavedSpot>>(emptyList())
    val huntSpots: StateFlow<List<SavedSpot>> = _huntSpots.asStateFlow()

    fun setCurrentTarget(name: String, x: Float, y: Float, z: Float) {
        _currentTarget.value = SavedSpot(name, x, y, z, SpotSource.AUTOTRAVEL)
    }

    fun addHuntSpot(name: String, x: Float, y: Float, z: Float) {
        // ÖNEMLİ: isme göre değil, KONUMA göre tekilleştiriyoruz. AutoBaseFinder
        // ve AutoTravel birbirinden bağımsız iki sayaç kullanıyor (ikisi de her
        // onEnable()'da 1'den başlayıp "base1", "base2"... üretiyor) — isme göre
        // distinctBy kullanmak, farklı modüllerin ya da aynı modülün iki ayrı
        // enable turunun ürettiği aynı isimli ama TAMAMEN FARKLI konumdaki
        // kayıtların birbirinin üstüne yazılmasına yol açıyordu ("sadece 2 tane
        // kaydediliyor, yenisi eskisini siliyor" şikayetinin kaynağı buydu).
        // Konum bazlı tekilleştirme hem bu çakışmayı ortadan kaldırıyor hem de
        // aynı fiziksel bazın tekrar tekrar taranıp listeyi şişirmesini engelliyor.
        val spot = SavedSpot(name, x, y, z, SpotSource.HUNT)
        _huntSpots.value = (listOf(spot) + _huntSpots.value)
            .distinctBy { posKey(it.x, it.y, it.z) }
            .take(MAX_HUNT_SPOTS)
    }

    private fun posKey(x: Float, y: Float, z: Float) =
        Triple(x.toInt(), y.toInt(), z.toInt())

    fun removeHuntSpot(spot: SavedSpot) {
        _huntSpots.value = _huntSpots.value.filterNot { it.name == spot.name && it.timestamp == spot.timestamp }
    }

    fun clearHuntSpots() {
        _huntSpots.value = emptyList()
    }

    // Overlay'deki "Go" butonu: AutoTravel modülünün Target X/Y/Z ve Home Name
    // ayarlarını bu konuma yazıp modülü açar — AutoTravel oraya otomatik gider.
    fun goTo(spot: SavedSpot) {
        val module = ModuleManager.byName("AutoTravel") ?: return
        (module.getSetting("Target X") as? StringSetting)?.value = spot.x.toString()
        (module.getSetting("Target Y") as? StringSetting)?.value = spot.y.toString()
        (module.getSetting("Target Z") as? StringSetting)?.value = spot.z.toString()
        (module.getSetting("Home Name") as? StringSetting)?.value = spot.name
        ModuleManager.enable(module)
    }
}
