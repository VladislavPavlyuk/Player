package app.vibe.player.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewOutlineProvider
import androidx.core.content.ContextCompat
import app.vibe.player.R

fun View.vibeFocus(radiusDp: Float = 22f, onFocus: ((Boolean) -> Unit)? = null) {
    val density = resources.displayMetrics.density
    outlineProvider = ViewOutlineProvider.BACKGROUND
    clipToOutline = true
    fun paint(focused: Boolean) {
        background = GradientDrawable().apply {
            cornerRadius = radiusDp * density
            setColor(ContextCompat.getColor(context, R.color.panel))
            setStroke(
                ((if (focused) 2f else 1f) * density).toInt().coerceAtLeast(1),
                ContextCompat.getColor(context, if (focused) R.color.amber else R.color.line),
            )
        }
    }
    paint(isFocused)
    setOnFocusChangeListener { view, focused ->
        paint(focused)
        onFocus?.invoke(focused)
        view.pivotX = view.width / 2f
        view.pivotY = view.height / 2f
        view.animate()
            .scaleX(if (focused) 1.02f else 1f)
            .scaleY(if (focused) 1.02f else 1f)
            .setDuration(140)
            .start()
    }
}

fun monogram(title: String): String {
    val parts = title.split(' ', '.', '_').filter { it.isNotBlank() && it.first().isLetterOrDigit() }
    val raw = when {
        parts.size >= 2 -> "${parts[0].first()}${parts[1].first()}"
        title.length >= 2 -> title.take(2)
        else -> title
    }
    return raw.uppercase()
}

fun washFor(title: String): Int {
    val palette = intArrayOf(
        Color.argb(48, 255, 177, 90),
        Color.argb(42, 255, 107, 74),
        Color.argb(40, 155, 231, 196),
        Color.argb(40, 231, 201, 138),
        Color.argb(40, 126, 182, 255),
    )
    val index = (title.hashCode() and 0x7fffffff) % palette.size
    return palette[index]
}
