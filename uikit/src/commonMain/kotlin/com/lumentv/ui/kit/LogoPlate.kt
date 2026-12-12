package com.lumentv.ui.kit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection

/**
 * A channel's logo on its plate. Providers' logos are drawn for any background: many are see-through, so the name
 * written in their place ([fallback]) goes once the logo is there, and the black ones (France 2, 3, 4…) get a light
 * plate, as they cannot be seen on a dark one.
 *
 * [image] shows the picture with the app's own loader and says when it is loaded, with its painter.
 */
@Composable
fun LogoPlate(url: String?, shape: Shape, plate: Color, padding: Dp, modifier: Modifier = Modifier,
              fallback: @Composable () -> Unit = {}, image: @Composable (Modifier, loaded: (Painter) -> Unit) -> Unit) {
    var loaded by remember(url) { mutableStateOf(false) }
    var dark by remember(url) { mutableStateOf(url?.let { LogoTone.known[it] } ?: false) }
    Box(modifier.clip(shape).background(if (dark) LogoTone.LIGHT_PLATE else plate), contentAlignment = Alignment.Center) {
        if (!loaded) fallback()
        if (!url.isNullOrBlank()) image(Modifier.fillMaxSize().padding(padding)) { p ->
            loaded = true
            dark = LogoTone.known[url] ?: LogoTone.isDark(p).also { LogoTone.remember(url, it) }
        }
    }
}

object LogoTone {
    val LIGHT_PLATE = Color(0xFFD6D6DB)
    private const val SIDE = 24
    private const val KEPT = 2_000

    /** Logos already looked at (only from the interface's thread). */
    internal val known = HashMap<String, Boolean>()
    internal fun remember(url: String, dark: Boolean) { if (known.size >= KEPT) known.clear(); known[url] = dark }

    /** True when most of what the logo draws would be lost on a dark plate. */
    fun isDark(painter: Painter): Boolean = runCatching {
        val own = painter.intrinsicSize
        val ratio = if (own.width > 0 && own.height > 0 && own.width.isFinite() && own.height.isFinite()) own.width / own.height else 1f
        val size = if (ratio >= 1f) Size(SIDE.toFloat(), (SIDE / ratio).coerceAtLeast(1f)) else Size((SIDE * ratio).coerceAtLeast(1f), SIDE.toFloat())
        val bitmap = ImageBitmap(SIDE, SIDE)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(bitmap), Size(SIDE.toFloat(), SIDE.toFloat())) {
            translate((SIDE - size.width) / 2, (SIDE - size.height) / 2) { with(painter) { draw(size) } }
        }
        val map = bitmap.toPixelMap()
        var black = 0f; var light = 0f; var seen = 0f
        for (y in 0 until SIDE) for (x in 0 until SIDE) {
            val c = map[x, y]
            if (c.alpha < 0.2f) continue
            seen += c.alpha
            // As the eye sees it: a deep blue is nearly as dark as black, a red is not.
            if (c.red * 0.3f + c.green * 0.59f + c.blue * 0.11f < 0.22f) black += c.alpha else if (minOf(c.red, c.green, c.blue) > 0.75f) light += c.alpha
        }
        // A picture that fills its frame brings its own background.
        seen > 0 && seen < size.width * size.height * 0.97f && black > seen * 0.3f && black > light
    }.getOrDefault(false)
}
