package com.xiaod.agent.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

internal fun Modifier.softFloatingPillShadow(shape: Shape, isDark: Boolean): Modifier =
    if (isDark) {
        this
    } else {
        this.shadow(
            elevation = 4.dp,
            shape = shape,
            clip = false,
            ambientColor = Color(0x0D000000),
            spotColor = Color(0x16000000),
        )
    }

internal fun crispPillBorder(isDark: Boolean): BorderStroke =
    BorderStroke(
        width = if (isDark) 0.75.dp else 1.dp,
        color = if (isDark) Color(0xFF3A3A3A) else Color(0xFFE7E7E7),
    )
