package com.xiaod.agent.ui.theme

import androidx.compose.ui.graphics.Color

// UI V2.1 浅色系统（对齐 ChatGPT Android 中性层级：#FCFCFC 画布托起 #FFFFFF 浮层胶囊）
val XiaoDBgLight = Color(0xFFFCFCFC)
val XiaoDSurfaceLight = Color(0xFFFFFFFF)
val XiaoDSurfaceElevatedLight = Color(0xFFFFFFFF)
val XiaoDSurfaceSoftLight = Color(0xFFF3F3F3)
val XiaoDSurfacePressedLight = Color(0xFFE8E8E8)
val XiaoDInputSurfaceLight = Color(0xFFFFFFFF)
val XiaoDUserBubbleLight = Color(0xFFF3F3F3)
val XiaoDSelectedSurfaceLight = Color(0xFFEAEAEA)
val XiaoDTextPrimaryLight = Color(0xFF0D0D0D)
val XiaoDTextSecondaryLight = Color(0xFF5D5D5D)
// #6E6E6E 在 #F3F3F3 上对比度 > 4.6:1，满足 WCAG AA 正文可读性
val XiaoDTextMutedLight = Color(0xFF6E6E6E)
val XiaoDHairlineLight = Color(0x0D000000) // 5% 黑
val XiaoDBorderLight = Color(0x1A000000) // 10% 黑
val XiaoDBorderEmphasisLight = Color(0x33000000) // 20% 黑
val XiaoDActionPrimaryLight = Color(0xFF0D0D0D)
val XiaoDOnActionPrimaryLight = Color(0xFFFFFFFF)
// #1D64D8 在 #FCFCFC / #FFFFFF 上对比度 >= 5.4:1，满足 WCAG AA 文本可读性
val XiaoDAccentBlueLight = Color(0xFF1D64D8)
val XiaoDScrimLight = Color(0x52000000)

// UI V2.1 深色系统（OLED 纯黑 #000000 + #212121 → #303030 → #414141 三级灰阶）
val XiaoDBgDark = Color(0xFF000000)
val XiaoDSurfaceDark = Color(0xFF212121)
val XiaoDSurfaceElevatedDark = Color(0xFF303030)
// #2B2B2B 位于 #212121 面板与 #303030 浮层之间，避免 OLED 深色下 1.00:1 同色隐形
val XiaoDSurfaceSoftDark = Color(0xFF2B2B2B)
val XiaoDSurfacePressedDark = Color(0xFF414141)
val XiaoDInputSurfaceDark = Color(0xFF303030)
val XiaoDUserBubbleDark = Color(0xFF2B2B2B)
val XiaoDSelectedSurfaceDark = Color(0xFF303030)
val XiaoDTextPrimaryDark = Color(0xFFFFFFFF)
val XiaoDTextSecondaryDark = Color(0xFFCDCDCD)
// #A3A3A3 在 #2B2B2B 上对比度 > 5.5:1，满足 WCAG AA
val XiaoDTextMutedDark = Color(0xFFA3A3A3)
val XiaoDHairlineDark = Color(0x1AFFFFFF) // 10% 白
val XiaoDBorderDark = Color(0x26FFFFFF) // 15% 白（深色 OLED 浮层 0.5dp 微描边）
val XiaoDBorderEmphasisDark = Color(0x40FFFFFF) // 25% 白
val XiaoDActionPrimaryDark = Color(0xFFFFFFFF)
val XiaoDOnActionPrimaryDark = Color(0xFF0D0D0D)
val XiaoDAccentBlueDark = Color(0xFF4B91FF)
val XiaoDScrimDark = Color(0x99000000)

// 克制语义色（仅用于小图标、短状态文字、审批提示与异常；常规对话与思考保持纯黑白灰）
val XiaoDSuccessLight = Color(0xFF286449)
val XiaoDWarningLight = Color(0xFF9A5B13)
val XiaoDDangerLight = Color(0xFFB42318)
val XiaoDDangerSoftLight = Color(0x17B42318)
val XiaoDDangerPressedLight = Color(0x2BB42318)

val XiaoDSuccessDark = Color(0xFF8CD1A4)
val XiaoDWarningDark = Color(0xFFE5B87B)
val XiaoDDangerDark = Color(0xFFFF8F87)
val XiaoDDangerSoftDark = Color(0x17FF8F87)
val XiaoDDangerPressedDark = Color(0x2BFF8F87)
