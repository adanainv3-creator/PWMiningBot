package com.rubidiumclient.module.visual

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.rubidiumclient.module.BaseModule
import com.rubidiumclient.module.ModuleCategory
import com.rubidiumclient.module.ModuleManager
import kotlin.math.min

/**
 * Tam rainbow varyant — arka plan kutusu YOK, sadece yazının kendisi
 * karakter karakter kayan bir hue-shift (rainbow chase) ile boyanıyor.
 * Okunabilirlik için textPaint üzerinde shadow layer var (arka plan
 * kutusunun yerini bu alıyor).
 *
 * FPS notu: render() her frame çağrıldığı için burada YENİ List/Pair/String
 * allocation'ı yapmaktan kaçınıyoruz (GC duraklamaları frame time'a doğrudan
 * yansır). Karakter bazlı çizim için canvas.drawText(String,start,end,...)
 * overload'ı kullanılıyor — bu, orijinal String'in bir aralığını doğrudan
 * çizer, substring/toString() allocate ETMEZ. Genişlik ölçümü de reuse
 * edilen sabit boyutlu bir float[] buffer'a yazılıyor.
 */
class ArrayListModule : BaseModule(
    name = "ArrayList",
    category = ModuleCategory.VISUAL,
    description = "Aktif modülleri sağ üst köşede akan rainbow yazıyla listeler"
) {
    private val activationTimestamps = HashMap<String, Long>()
    private val slideProgress = HashMap<String, Float>()
    private var lastFrameTimeNs = 0L

    private var huePhase = 0f
    private val hsvBuffer = FloatArray(3)

    companion object {
        private const val HUE_SPEED_DEG_PER_SEC = 90f
        private const val ITEM_SPREAD_DEG = 26f
        private const val CHAR_SPREAD_DEG = 14f
        private const val MAX_NAME_LEN = 48
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 27f
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD)
        setShadowLayer(3f, 0f, 0f, Color.argb(200, 0, 0, 0))
    }

    private var cachedVersion = -1
    private var cachedSorted: List<BaseModule> = emptyList()
    private var cachedActiveNames: Set<String> = emptySet()

    private val textWidthCache = HashMap<String, Float>()
    private val categoryCache = HashMap<String, ModuleCategory>()

    private val reusableFadingOut = ArrayList<String>()
    private val reusableToRemove = ArrayList<String>()
    private val reusableDrawNames = ArrayList<String>()

    private val charWidthsBuffer = FloatArray(MAX_NAME_LEN)

    private val fm = textPaint.fontMetrics
    private val lineH = (fm.descent - fm.ascent) + 10f

    override fun onEnable() {
        super.onEnable()
        activationTimestamps.clear()
        slideProgress.clear()
        lastFrameTimeNs = 0L
        cachedVersion = -1
        huePhase = 0f
    }

    private fun trackActivations() {
        val now = System.currentTimeMillis()
        for (m in ModuleManager.modules) {
            if (m === this) continue
            if (m.name !in categoryCache) categoryCache[m.name] = m.category
            if (m.isEnabled) {
                activationTimestamps.putIfAbsent(m.name, now)
            } else {
                activationTimestamps.remove(m.name)
            }
        }
    }

    private fun textWidth(name: String): Float =
        textWidthCache.getOrPut(name) { textPaint.measureText(name) }

    private fun rainbowColorAt(itemIndex: Int, charIndex: Int): Int {
        hsvBuffer[0] = (huePhase + itemIndex * ITEM_SPREAD_DEG + charIndex * CHAR_SPREAD_DEG).mod(360f)
        hsvBuffer[1] = 0.85f
        hsvBuffer[2] = 1f
        return Color.HSVToColor(hsvBuffer)
    }

    fun render(canvas: Canvas, screenW: Int, screenH: Int) {
        if (!isEnabled) return
        trackActivations()

        val version = ModuleManager.version.value
        if (version != cachedVersion) {
            cachedVersion = version
            val active = ModuleManager.modules.filter { it.isEnabled && it !== this }
            cachedSorted = active.sortedByDescending { activationTimestamps[it.name] ?: 0L }
            cachedActiveNames = cachedSorted.mapTo(HashSet()) { it.name }
        }
        val sorted = cachedSorted
        val activeNames = cachedActiveNames

        val nowNs = System.nanoTime()
        val dt = if (lastFrameTimeNs == 0L) 0.016f else ((nowNs - lastFrameTimeNs) / 1_000_000_000f).coerceIn(0f, 0.1f)
        lastFrameTimeNs = nowNs
        val step = (0.8f * dt * 60f).coerceIn(0f, 1f)

        huePhase = (huePhase + dt * HUE_SPEED_DEG_PER_SEC).mod(360f)

        for (m in sorted) {
            val cur = slideProgress[m.name] ?: 0f
            slideProgress[m.name] = min(1f, cur + step)
        }

        reusableToRemove.clear()
        for (key in slideProgress.keys) {
            if (key !in activeNames) {
                val cur = slideProgress[key] ?: 0f
                val next = (cur - step).coerceAtLeast(0f)
                if (next <= 0f) reusableToRemove.add(key) else slideProgress[key] = next
            }
        }
        for (i in reusableToRemove.indices) slideProgress.remove(reusableToRemove[i])
        if (slideProgress.isEmpty()) return

        reusableFadingOut.clear()
        for (key in slideProgress.keys) {
            if (key !in activeNames) reusableFadingOut.add(key)
        }

        reusableDrawNames.clear()
        for (m in sorted) reusableDrawNames.add(m.name)
        for (i in reusableFadingOut.indices) reusableDrawNames.add(reusableFadingOut[i])

        val rightX = screenW - 16f

        var y = 16f
        for (i in reusableDrawNames.indices) {
            val name = reusableDrawNames[i]
            val progress = slideProgress[name] ?: continue
            val len = name.length.coerceAtMost(MAX_NAME_LEN)

            val textW = textWidth(name)
            val slideOffset = (1f - progress) * (textW + 40f)
            val rightEdge = rightX + slideOffset
            val textY = y + lineH - 6f - fm.descent

            val alpha = (255 * progress).toInt().coerceIn(0, 255)

            textPaint.getTextWidths(name, 0, len, charWidthsBuffer)

            var cx = rightEdge - textW
            for (ci in 0 until len) {
                textPaint.color = rainbowColorAt(i, ci)
                textPaint.alpha = alpha
                canvas.drawText(name, ci, ci + 1, cx, textY, textPaint)
                cx += charWidthsBuffer[ci]
            }

            y += lineH
        }
    }
}
