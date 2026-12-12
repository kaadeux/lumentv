package com.lumentv.phone

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.lumentv.core.logoLetters
import com.lumentv.ui.kit.LogoPlate

/** A channel's logo, its name's first letters until it is there (see [LogoPlate]). */
@Composable
internal fun ChannelLogo(url: String?, name: String, modifier: Modifier, corner: Dp, padding: Dp = 4.dp, plate: Color = Palette.PanelHigh) =
    LogoPlate(url, RoundedCornerShape(corner), plate, padding, modifier,
        fallback = { Text(logoLetters(name), color = Palette.TextDim, fontSize = 11.sp, maxLines = 1) }) { m, loaded ->
        AsyncImage(url, name, contentScale = ContentScale.Fit, modifier = m, onSuccess = { loaded(it.painter) })
    }
