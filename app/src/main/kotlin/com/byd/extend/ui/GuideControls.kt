package com.byd.extend.ui

import com.byd.extend.*

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun HeaderAction(
    label: String,
    p: UiPalette,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val press = rememberPressFeedback()
    val tint = if (enabled) p.guideAccent else p.muted.copy(alpha = 0.65f)
    val shape = RoundedCornerShape(7.dp)
    val link = icon == null
    Row(modifier.clip(shape)
        .then(if (link) Modifier else Modifier.border(1.dp, if (enabled) p.borderStrong else p.border, shape))
        .background(if (press.pressed) p.active else Color.Transparent)
        .then(press.modifier)
        .clickable(enabled = enabled, role = Role.Button, interactionSource = press.interactionSource,
            indication = null, onClick = onClick)
        .padding(horizontal = if (link) 6.dp else 10.dp, vertical = if (link) 7.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = tint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            fontStyle = if (link) FontStyle.Italic else FontStyle.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = tint)
    }
}

@Composable
internal fun GuideButton(
    text: String,
    palette: UiPalette,
    primary: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    destructive: Boolean = false,
    horizontalPadding: Dp = 12.dp,
    fontStyle: FontStyle = FontStyle.Normal,
    onClick: () -> Unit = {}
) {
    val press = rememberPressFeedback()
    val baseBackground = when {
        !enabled -> palette.disabled
        destructive -> palette.red.copy(alpha = if (palette.dark) 0.78f else 0.84f)
        primary -> palette.accent.copy(alpha = if (palette.dark) 0.78f else 0.08f)
        else -> palette.panelAlt
    }
    Box(
        modifier = modifier
            .height(44.dp)
            .clip(RoundedCornerShape(7.dp))
            .border(
                1.dp,
                when {
                    enabled && destructive -> palette.red
                    enabled && primary -> palette.accent
                    else -> palette.borderStrong
                },
                RoundedCornerShape(7.dp)
            )
            .background(
                if (press.pressed) {
                    if (destructive) palette.red else palette.accent.copy(alpha = if (palette.dark) 0.78f else 0.20f)
                } else baseBackground
            )
            .then(press.modifier)
            .clickable(
                enabled = enabled,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = horizontalPadding),
        contentAlignment = Alignment.Center
    ) {
        val foreground = when {
            !enabled -> palette.muted.copy(alpha = 0.62f)
            destructive -> Color.White
            primary && palette.dark -> Color.White
            else -> palette.text
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = foreground)
            Text(
                text = text,
                color = foreground,
                fontWeight = FontWeight.SemiBold,
                fontStyle = fontStyle,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun GuideIconButton(
    icon: ImageVector,
    contentDescription: String,
    palette: UiPalette,
    tint: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit = {}
) {
    val press = rememberPressFeedback()
    val baseBackground = if (enabled) {
        tint.copy(alpha = if (palette.dark) 0.20f else 0.12f)
    } else {
        Color.Transparent
    }
    val pressedBackground = tint.copy(alpha = if (palette.dark) 0.88f else 0.72f)
    Box(
        modifier = modifier
            .height(42.dp)
            .clip(RoundedCornerShape(7.dp))
            .border(
                1.dp,
                if (enabled) tint.copy(alpha = 0.85f) else palette.borderStrong,
                RoundedCornerShape(7.dp)
            )
            .background(if (press.pressed) pressedBackground else baseBackground)
            .then(press.modifier)
            .clickable(
                enabled = enabled,
                interactionSource = press.interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(6.dp),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = when {
                !enabled -> palette.muted.copy(alpha = 0.62f)
                press.pressed -> Color.White
                else -> tint
            },
            modifier = Modifier.size(28.dp)
        )
    }
}
