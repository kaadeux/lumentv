package com.lumentv.desktop

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.lumentv.core.logoLetters
import com.lumentv.ui.kit.LogoPlate

/** A channel's logo, its name's first letters until it is there (see [LogoPlate]). */
@Composable
internal fun ChannelLogo(ch: Ch, size: Dp) =
    LogoPlate(ch.logo, RoundedCornerShape(8.dp), Pal.panelHigh, 3.dp, Modifier.size(size),
        fallback = { Text(logoLetters(ch.name), color = Pal.dim, fontSize = 11.sp, maxLines = 1) }) { m, loaded ->
        AsyncImage(ch.logo, null, m, contentScale = ContentScale.Fit, filterQuality = FilterQuality.High, onSuccess = { loaded(it.painter) })
    }
