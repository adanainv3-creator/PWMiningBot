package com.rubidiumclient.module.visual

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.rubidiumclient.core.proxy.EntityTracker
import com.rubidiumclient.module.*
import com.rubidiumclient.utils.GameFov
import com.rubidiumclient.utils.InventoryUtil
import com.rubidiumclient.utils.ItemIconProvider
import com.rubidiumclient.utils.MathUtil
import kotlinx.coroutines.Job
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

class ItemESPModule : BaseModule(
    name        = "ItemESP",
    category    = ModuleCategory.VISUAL,
    description = "Shows dropped ground items with a tracer and an icon, up to 256x256"
) {
    private val range          = float("Range",            48f,  8f,   128f)
    private val maxDisplay     = int  ("Max Display",       40,   1,    150)
    private val updateRateMs   = int  ("Update Rate (ms)",  150,  50,   1000)
    private val autoFovSync    = bool ("Auto FOV Sync",     true)
    private val fov            = float("Manual FOV",        110f, 30f,  130f)
    private val showTracer     = bool ("Show Tracer",       true)
    private val tracerWidth    = float("Tracer Width",      2f,   0.5f, 8f)
    private val showIcon       = bool ("Show Icon",         true)
    private val iconMaxSize    = float("Icon Max Size",     256f, 32f,  256f)
    private val iconMinSize    = float("Icon Min Size",     24f,  8f,   128f)
    private val iconRefDist    = float("Icon Ref Distance", 6f,   1f,   32f)
    private val showLabel      = bool ("Show Label",        true)
    private val showCount      = bool ("Show Count",        true)
    private val showDistance   = bool ("Show Distance",     true)
    private val fadeByDistance = bool ("Distance Fade",     true)
    private val minAlpha       = int  ("Min Alpha",         50,   0,    255)

    private val renderList = CopyOnWriteArrayList<RenderEntry>()
    private var updateJob: Job? = null

    data class RenderEntry(
        val x: Float, val y: Float, val z: Float,
        val identifier: String?,
        val label: String,
        val count: Int,
        val distance: Float,
        val icon: android.graphics.Bitmap?
    )

    companion object {
        private const val ACCENT_COLOR = 0xFFFFD24A.toInt()
    }

    override fun onEnable() {
        super.onEnable()
        updateJob = launchTickLoop(updateRateMs.value.toLong()) { updateTick() }
    }

    override fun onDisable() {
        updateJob?.cancel()
        super.onDisable()
        renderList.clear()
    }

    private fun updateTick() {
        val cx = EntityTracker.selfX
        val cy = EntityTracker.selfY
        val cz = EntityTracker.selfZ

        val entries = EntityTracker.getGroundItems(range.value)
            .mapNotNull { e ->
                val item = e.groundItem ?: return@mapNotNull null
                val identifier = InventoryUtil.resolveIdentifier(item)
                RenderEntry(
                    x = e.x, y = e.y, z = e.z,
                    identifier = identifier,
                    label = prettify(identifier),
                    count = item.count.coerceAtLeast(1),
                    distance = MathUtil.dist3(e.x, e.y, e.z, cx, cy, cz),
                    icon = if (showIcon.value) ItemIconProvider.get(identifier) else null
                )
            }
            .sortedBy { it.distance }
            .take(maxDisplay.value)

        renderList.clear()
        renderList.addAll(entries)
    }

    private fun prettify(identifier: String?): String {
        if (identifier.isNullOrBlank()) return "Item"
        val stripped = identifier.removePrefix("minecraft:")
        return stripped.split("_").joinToString(" ") { part ->
            part.replaceFirstChar { c -> c.uppercase() }
        }
    }

    fun render(canvas: Canvas, screenW: Int, screenH: Int) {
        if (!isEnabled) return
        if (renderList.isEmpty()) return

        val cx = EntityTracker.selfX
        val cy = EntityTracker.selfY
        val cz = EntityTracker.selfZ
        val yaw   = EntityTracker.selfYaw
        val pitch = EntityTracker.selfPitch
        val effectiveFov = if (autoFovSync.value) GameFov.current else fov.value

        val tracerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style       = Paint.Style.STROKE
            strokeCap   = Paint.Cap.ROUND
            color       = ACCENT_COLOR
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style     = Paint.Style.FILL
            color     = Color.WHITE
            textSize  = 24f
            textAlign = Paint.Align.CENTER
            setShadowLayer(3f, 1f, 1f, Color.BLACK)
        }
        val placeholderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        val placeholderFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val destRect = RectF()

        val centerX = screenW / 2f
        val centerY = screenH / 2f
        val maxRange = range.value

        for (entry in renderList) {
            val screen = MathUtil.worldToScreen(
                entry.x, entry.y + 0.15f, entry.z,
                cx, cy, cz, yaw, pitch, screenW, screenH, effectiveFov
            ) ?: continue

            val sx = screen.first
            val sy = screen.second

            val alphaScale = if (fadeByDistance.value) {
                val t = (1f - (entry.distance / maxRange)).coerceIn(0f, 1f)
                (minAlpha.value + (255 - minAlpha.value) * t) / 255f
            } else 1f
            val alpha255 = (255 * alphaScale).toInt().coerceIn(0, 255)

            if (showTracer.value) {
                tracerPaint.strokeWidth = tracerWidth.value
                tracerPaint.alpha = alpha255
                canvas.drawLine(centerX, centerY, sx, sy, tracerPaint)
            }

            var iconBottom = sy
            if (showIcon.value) {
                val t = (entry.distance / iconRefDist.value).coerceIn(0f, 1f)
                val size = iconMaxSize.value - (iconMaxSize.value - iconMinSize.value) * t
                val half = size / 2f
                destRect.set(sx - half, sy - half, sx + half, sy + half)

                val bmp = entry.icon
                if (bmp != null) {
                    val srcRect = android.graphics.Rect(0, 0, bmp.width, bmp.height)
                    val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { alpha = alpha255 }
                    canvas.drawBitmap(bmp, srcRect, destRect, bmpPaint)
                } else {
                    placeholderFillPaint.color = ACCENT_COLOR
                    placeholderFillPaint.alpha = (60 * alphaScale).toInt().coerceIn(0, 255)
                    placeholderPaint.color = ACCENT_COLOR
                    placeholderPaint.alpha = alpha255
                    canvas.drawRoundRect(destRect, 6f, 6f, placeholderFillPaint)
                    canvas.drawRoundRect(destRect, 6f, 6f, placeholderPaint)
                }
                iconBottom = destRect.bottom
            }

            if (showLabel.value || showCount.value || showDistance.value) {
                val label = buildString {
                    if (showLabel.value) append(entry.label)
                    if (showCount.value && entry.count > 1) {
                        if (isNotEmpty()) append(" ")
                        append("x${entry.count}")
                    }
                    if (showDistance.value) {
                        if (isNotEmpty()) append("  ")
                        append("${entry.distance.roundToInt()}m")
                    }
                }
                textPaint.alpha = alpha255
                canvas.drawText(label, sx, iconBottom + 22f, textPaint)
            }
        }
    }

    fun getItemCount(): Int = renderList.size
}
