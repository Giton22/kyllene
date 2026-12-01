package dev.hermeskotlin.android.notify

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withClip
import dev.hermeskotlin.android.R
import kotlin.math.ceil

/** Draw session portraits with an optional count or warning in the system template's large-icon slot. */
internal fun liveUpdateIcon(
    context: Context,
    chats: List<String>,
    count: String?,
    needsYou: Boolean,
    bots: BotNotifier,
): Bitmap? {
    val profiles = chats.map(bots::botWithChat)
    val showPortraits = needsYou || profiles.any { it != null }
    if (!showPortraits && count == null) return null

    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val portraitSize = 112f
    val step = 40f
    val stackWidth = if (showPortraits) portraitSize + step * (chats.size - 1) else 0f
    val countPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 38f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    val badgeWidth = count?.let { maxOf(44f, countPaint.measureText(it) + 20f) } ?: 0f
    // The system icon view can crop non-square images to fill its slot.
    val extent = ceil(maxOf(144f, stackWidth + 12f, badgeWidth + 8f)).toInt()
    val bitmap = createBitmap(extent, extent)
    val canvas = Canvas(bitmap)
    val left = (bitmap.width - stackWidth) / 2
    val top = (bitmap.height - portraitSize) / 2
    if (showPortraits) {
        profiles.indices.reversed().forEach { index ->
            val x = left + step * index
            val face = profiles[index]?.let { BotIcons.icon(it, bots.picture(it)).loadDrawable(context) }
                ?: ContextCompat.getDrawable(context, R.mipmap.ic_launcher)
            val radius = portraitSize / 2
            val cx = x + radius
            val cy = top + radius
            paint.color = if (needsYou) Amber else Color.rgb(42, 45, 53)
            canvas.drawCircle(cx, cy, radius, paint)
            val circle = Path().apply { addCircle(cx, cy, radius - 3, Path.Direction.CW) }
            canvas.withClip(circle) {
                face?.drawInside(this, x.toInt(), top.toInt(), portraitSize.toInt())
            }
        }
    }
    if (needsYou) {
        paint.color = Color.rgb(30, 32, 39)
        canvas.drawCircle(113f, 112f, 23f, paint)
        val warning = ContextCompat.getDrawable(context, R.drawable.ic_live_needs_you)
        warning?.setTint(Amber)
        warning?.drawInside(canvas, 96, 95, 34)
    } else if (count != null) {
        val badgeRight = if (showPortraits) {
            minOf(bitmap.width - 4f, left + stackWidth + 4f)
        } else {
            (bitmap.width + badgeWidth) / 2f
        }
        val badgeLeft = badgeRight - badgeWidth
        val centerY = if (showPortraits) top + portraitSize - 16f else bitmap.height / 2f
        paint.color = Color.rgb(48, 53, 65)
        canvas.drawRoundRect(badgeLeft, centerY - 22f, badgeRight, centerY + 22f, 22f, 22f, paint)
        val baseline = centerY - (countPaint.ascent() + countPaint.descent()) / 2
        canvas.drawText(count, badgeLeft + badgeWidth / 2, baseline, countPaint)
    }
    return bitmap
}

private fun Drawable.drawInside(canvas: Canvas, x: Int, y: Int, size: Int) {
    bounds = Rect(x, y, x + size, y + size)
    draw(canvas)
}

private val Amber = Color.rgb(255, 187, 69)
