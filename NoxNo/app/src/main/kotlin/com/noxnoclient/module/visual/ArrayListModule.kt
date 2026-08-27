package com.noxnoclient.module.visual

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.noxnoclient.module.BaseModule
import com.noxnoclient.module.ModuleCategory
import com.noxnoclient.module.ModuleManager
import kotlin.math.min

class ArrayListModule : BaseModule(
    name = "ArrayList",
    category = ModuleCategory.VISUAL,
    description = "Shows active modules as a vivid rainbow-animated list in the top-right corner"
) {
    private val activationTimestamps = HashMap<String, Long>()
    private val slideProgress = HashMap<String, Float>()
    private var lastFrameTimeNs = 0L

    private var rainbowScrollPx = 0f

    companion object {
        private val RAINBOW_STOPS = intArrayOf(
            Color.rgb(255, 0, 0),
            Color.rgb(255, 140, 0),
            Color.rgb(255, 235, 0),
            Color.rgb(0, 230, 90),
            Color.rgb(0, 210, 210),
            Color.rgb(40, 90, 255),
            Color.rgb(180, 0, 255),
            Color.rgb(255, 0, 130),
            Color.rgb(255, 0, 0)
        )
        private const val RAINBOW_SPAN_PX      = 240f
        private const val RAINBOW_SCROLL_SPEED = 160f
        private const val RAINBOW_ITEM_SKEW_PX = 34f
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 27f
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create(Typeface.DEFAULT_BOLD, Typeface.BOLD)
        setShadowLayer(4f, 0f, 0f, Color.argb(200, 0, 0, 0))
    }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(150, 8, 8, 12)
    }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
    }
    private val reusableRect = RectF()

    private val rainbowShader = LinearGradient(
        0f, 0f, RAINBOW_SPAN_PX, 0f,
        RAINBOW_STOPS, null, Shader.TileMode.MIRROR
    )
    private val rainbowMatrix = Matrix()

    private var cachedVersion = -1
    private var cachedSorted: List<BaseModule> = emptyList()
    private var cachedActiveNames: Set<String> = emptySet()

    private val textWidthCache = HashMap<String, Float>()
    private val categoryCache = HashMap<String, ModuleCategory>()

    private val reusableFadingOut = ArrayList<String>()
    private val reusableToRemove = ArrayList<String>()
    private val reusableDrawNames = ArrayList<String>()
    private val reusableDrawCategories = ArrayList<ModuleCategory>()

    private val fm = textPaint.fontMetrics
    private val lineH = (fm.descent - fm.ascent) + 12f

    override fun onEnable() {
        super.onEnable()
        activationTimestamps.clear()
        slideProgress.clear()
        lastFrameTimeNs = 0L
        rainbowScrollPx = 0f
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

    private fun rainbowShaderFor(index: Int): LinearGradient {
        rainbowMatrix.setTranslate(-(rainbowScrollPx + index * RAINBOW_ITEM_SKEW_PX), 0f)
        rainbowShader.setLocalMatrix(rainbowMatrix)
        return rainbowShader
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

        rainbowScrollPx = (rainbowScrollPx + dt * RAINBOW_SCROLL_SPEED).mod(RAINBOW_SPAN_PX)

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
        reusableDrawCategories.clear()
        for (m in sorted) {
            reusableDrawNames.add(m.name)
            reusableDrawCategories.add(m.category)
        }
        for (i in reusableFadingOut.indices) {
            val n = reusableFadingOut[i]
            val category = categoryCache[n] ?: continue
            reusableDrawNames.add(n)
            reusableDrawCategories.add(category)
        }

        val rightX = screenW - 16f

        var y = 16f
        for (i in reusableDrawNames.indices) {
            val name = reusableDrawNames[i]
            val progress = slideProgress[name] ?: continue

            val textW = textWidth(name)
            val accentW = 5f
            val boxW = textW + 20f + accentW

            val slideOffset = (1f - progress) * (boxW + 24f)
            val boxRight = rightX + slideOffset
            val boxLeft = boxRight - boxW
            val boxTop = y
            val boxBottom = y + lineH - 6f

            val alpha = (255 * progress).toInt().coerceIn(0, 255)
            val shader = rainbowShaderFor(i)

            reusableRect.set(boxLeft, boxTop, boxRight, boxBottom)
            bgPaint.alpha = (150 * progress).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(reusableRect, 7f, 7f, bgPaint)

            borderPaint.shader = shader
            borderPaint.alpha = (255 * progress).toInt().coerceIn(0, 255)
            canvas.drawRoundRect(reusableRect, 7f, 7f, borderPaint)

            reusableRect.set(boxLeft, boxTop, boxLeft + accentW, boxBottom)
            accentPaint.shader = shader
            accentPaint.alpha = alpha
            canvas.drawRoundRect(reusableRect, 2.2f, 2.2f, accentPaint)

            textPaint.shader = shader
            textPaint.alpha = alpha
            val textY = boxTop + 5f - fm.ascent
            canvas.drawText(name, boxRight - 13f, textY, textPaint)

            y += lineH
        }
    }
}
