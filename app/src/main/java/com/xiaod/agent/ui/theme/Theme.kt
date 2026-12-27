package com.xiaod.agent.ui.theme

import android.app.Activity
import android.provider.Settings
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/** 小 D UI V2.1 浅色 / OLED 深色三级中性调色板。 */
data class XiaoDPalette(
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
    val surfaceElevated: Color,
    val surfaceSoft: Color,
    val surfacePressed: Color,
    val inputSurface: Color,
    val userBubble: Color,
    val selectedSurface: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val hairline: Color,
    val border: Color,
    val borderEmphasis: Color,
    val actionPrimary: Color,
    val onActionPrimary: Color,
    val accentBlue: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val dangerSoft: Color,
    val dangerPressed: Color,
    val scrim: Color,
)

private val LightXiaoDPalette = XiaoDPalette(
    isDark = false,
    background = XiaoDBgLight,
    surface = XiaoDSurfaceLight,
    surfaceElevated = XiaoDSurfaceElevatedLight,
    surfaceSoft = XiaoDSurfaceSoftLight,
    surfacePressed = XiaoDSurfacePressedLight,
    inputSurface = XiaoDInputSurfaceLight,
    userBubble = XiaoDUserBubbleLight,
    selectedSurface = XiaoDSelectedSurfaceLight,
    textPrimary = XiaoDTextPrimaryLight,
    textSecondary = XiaoDTextSecondaryLight,
    textMuted = XiaoDTextMutedLight,
    hairline = XiaoDHairlineLight,
    border = XiaoDBorderLight,
    borderEmphasis = XiaoDBorderEmphasisLight,
    actionPrimary = XiaoDActionPrimaryLight,
    onActionPrimary = XiaoDOnActionPrimaryLight,
    accentBlue = XiaoDAccentBlueLight,
    success = XiaoDSuccessLight,
    warning = XiaoDWarningLight,
    danger = XiaoDDangerLight,
    dangerSoft = XiaoDDangerSoftLight,
    dangerPressed = XiaoDDangerPressedLight,
    scrim = XiaoDScrimLight,
)

private val DarkXiaoDPalette = XiaoDPalette(
    isDark = true,
    background = XiaoDBgDark,
    surface = XiaoDSurfaceDark,
    surfaceElevated = XiaoDSurfaceElevatedDark,
    surfaceSoft = XiaoDSurfaceSoftDark,
    surfacePressed = XiaoDSurfacePressedDark,
    inputSurface = XiaoDInputSurfaceDark,
    userBubble = XiaoDUserBubbleDark,
    selectedSurface = XiaoDSelectedSurfaceDark,
    textPrimary = XiaoDTextPrimaryDark,
    textSecondary = XiaoDTextSecondaryDark,
    textMuted = XiaoDTextMutedDark,
    hairline = XiaoDHairlineDark,
    border = XiaoDBorderDark,
    borderEmphasis = XiaoDBorderEmphasisDark,
    actionPrimary = XiaoDActionPrimaryDark,
    onActionPrimary = XiaoDOnActionPrimaryDark,
    accentBlue = XiaoDAccentBlueDark,
    success = XiaoDSuccessDark,
    warning = XiaoDWarningDark,
    danger = XiaoDDangerDark,
    dangerSoft = XiaoDDangerSoftDark,
    dangerPressed = XiaoDDangerPressedDark,
    scrim = XiaoDScrimDark,
)

val LocalXiaoDPalette = staticCompositionLocalOf { LightXiaoDPalette }

private val NeutralLightColors = lightColorScheme(
    primary = XiaoDActionPrimaryLight,
    onPrimary = XiaoDOnActionPrimaryLight,
    primaryContainer = XiaoDSelectedSurfaceLight,
    onPrimaryContainer = XiaoDTextPrimaryLight,
    secondary = XiaoDTextSecondaryLight,
    onSecondary = XiaoDOnActionPrimaryLight,
    secondaryContainer = XiaoDSurfaceSoftLight,
    onSecondaryContainer = XiaoDTextPrimaryLight,
    tertiary = XiaoDSuccessLight,
    onTertiary = Color.White,
    background = XiaoDBgLight,
    onBackground = XiaoDTextPrimaryLight,
    surface = XiaoDSurfaceLight,
    onSurface = XiaoDTextPrimaryLight,
    surfaceVariant = XiaoDSurfaceSoftLight,
    onSurfaceVariant = XiaoDTextSecondaryLight,
    outline = XiaoDBorderLight,
    outlineVariant = XiaoDHairlineLight,
    error = XiaoDDangerLight,
    onError = Color.White,
)

private val NeutralDarkColors = darkColorScheme(
    primary = XiaoDActionPrimaryDark,
    onPrimary = XiaoDOnActionPrimaryDark,
    primaryContainer = XiaoDSelectedSurfaceDark,
    onPrimaryContainer = XiaoDTextPrimaryDark,
    secondary = XiaoDTextSecondaryDark,
    onSecondary = XiaoDOnActionPrimaryDark,
    secondaryContainer = XiaoDSurfaceSoftDark,
    onSecondaryContainer = XiaoDTextPrimaryDark,
    tertiary = XiaoDSuccessDark,
    onTertiary = XiaoDOnActionPrimaryDark,
    background = XiaoDBgDark,
    onBackground = XiaoDTextPrimaryDark,
    surface = XiaoDSurfaceDark,
    onSurface = XiaoDTextPrimaryDark,
    surfaceVariant = XiaoDSurfaceSoftDark,
    onSurfaceVariant = XiaoDTextSecondaryDark,
    outline = XiaoDBorderDark,
    outlineVariant = XiaoDHairlineDark,
    error = XiaoDDangerDark,
    onError = XiaoDOnActionPrimaryDark,
)

/**
 * UI V2.1 排版体系：保留原生中文字体，优先阅读舒适度；
 * 数值、时间与百分比使用等宽数字（tnum）防止跳动。
 */
object XiaoDType {
    val emptyTitle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 25.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.4).sp,
    )
    val markdownH1 = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 21.sp,
        lineHeight = 30.sp,
        letterSpacing = (-0.2).sp,
    )
    val markdownH2 = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 27.sp,
        letterSpacing = (-0.1).sp,
    )
    val markdownH3 = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 25.sp,
        letterSpacing = 0.sp,
    )
    val topBarTitle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 18.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.2).sp,
    )
    val assistantBody = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 26.sp,
        letterSpacing = 0.sp,
    )
    val userBody = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.sp,
    )
    val confirmBody = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 25.sp,
        letterSpacing = 0.sp,
    )
    val cardTitle = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
    )
    val listItem = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
    )
    val button = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.sp,
    )
    val helper = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp,
    )
    val meta = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.sp,
    )
    val metaNumeric = meta.copy(fontFeatureSettings = "tnum")
    val codeBlock = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp,
    )
}

private val XiaoDTypography = Typography(
    headlineSmall = XiaoDType.emptyTitle,
    titleLarge = XiaoDType.topBarTitle,
    titleMedium = XiaoDType.cardTitle,
    bodyLarge = XiaoDType.assistantBody,
    bodyMedium = XiaoDType.helper,
    bodySmall = XiaoDType.meta,
    labelLarge = XiaoDType.button,
    labelMedium = XiaoDType.metaNumeric,
)

private val XiaoDShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** UI V2.1 空间与节奏规范。 */
object XiaoDSpace {
    val xxs: Dp = 2.dp
    val xs: Dp = 4.dp
    val sm: Dp = 8.dp
    val md: Dp = 12.dp
    val lg: Dp = 16.dp
    val xl: Dp = 20.dp
    val xxl: Dp = 24.dp

    val pageHorizontal: Dp = 20.dp
    val sameRoleGap: Dp = 8.dp
    val crossRoleGap: Dp = 24.dp
    val paragraphGap: Dp = 12.dp
    val beforeHeadingGap: Dp = 20.dp
    val afterHeadingGap: Dp = 8.dp
    val toolCardGap: Dp = 16.dp
    val settingsSectionGap: Dp = 22.dp
    val settingsRowGap: Dp = 2.dp
}

/** 最小独立交互热区：48dp 无障碍基准。 */
object XiaoDHitTarget {
    val standard: Dp = 48.dp
    val settingsRow: Dp = 56.dp
    val floatingCircle: Dp = 48.dp
}

/** UI V2.1 圆角阶梯（含 Android 分组设置 24dp 外圆角 / 4dp 内圆角）。 */
object XiaoDRadius {
    val settingsInner: Dp = 4.dp
    val xs: Dp = 8.dp
    val sm: Dp = 12.dp
    val code: Dp = 14.dp
    val md: Dp = 16.dp
    val confirm: Dp = 18.dp
    val bubble: Dp = 20.dp
    val lg: Dp = 22.dp
    val bento: Dp = 24.dp
    val settingsOuter: Dp = 24.dp
    val action: Dp = 24.dp
    val xl: Dp = 28.dp
    val pill: Dp = 999.dp
}

/**
 * UI V2.1 Android 动效规范（弹簧物理驱动，对齐 M3 Expressive / iOS 阻尼手感）：
 * - 核心原则：所有状态过渡用弹簧而非定长 tween —— 弹簧继承初速度、可随时打断、不会「机械匀速」。
 * - 空间类（位移/尺寸/缩放）用临界阻尼（NoBouncy）保证不抖动；按压反馈允许轻微回弹带来「触感」。
 * - 透明度类（enter/exit）同样用无回弹弹簧，避免 alpha 过冲。
 * - 闲置态零无限动画：所有弹簧都在 settle 后自然终止，不引入循环动画。
 */
object XiaoDMotion {
    val ControlEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val CapsuleGlideEasing = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)
    val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    fun <T> emphasizedIn(ms: Int = 200, delay: Int = 0) =
        tween<T>(durationMillis = ms, delayMillis = delay, easing = ControlEasing)

    fun <T> emphasizedOut(ms: Int = 140) =
        tween<T>(durationMillis = ms, easing = EmphasizedAccelerate)

    // —— 透明度 / 出现消失：无回弹弹簧，保留初速度连续性 ——
    val enter = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
    )
    val exit = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
    )
    val state = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
    )
    val selection = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
    )
    val capsule = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
    )
    val progress = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
    )

    // —— 按压：快响应 + 轻微回弹，松手有「弹回」手感而非匀速复位 ——
    val press = spring<Float>(
        dampingRatio = 0.62f,
        stiffness = Spring.StiffnessHigh,
    )
    val stateColor = spring<Color>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
    )

    val drawer = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
    )
    val drawerExit = spring<Float>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
    )

    // —— 尺寸：弹簧带 1px 可见性阈值，避免亚像素抖动 ——
    val enterSize = spring<IntSize>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
        visibilityThreshold = IntSize(1, 1),
    )
    val exitSize = spring<IntSize>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
        visibilityThreshold = IntSize(1, 1),
    )
    val stateSize = spring<IntSize>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
        visibilityThreshold = IntSize(1, 1),
    )

    val drawerOffset = spring<IntOffset>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow,
        visibilityThreshold = IntOffset(1, 1),
    )
    val exitOffset = spring<IntOffset>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMedium,
        visibilityThreshold = IntOffset(1, 1),
    )

    /** 按压缩放目标：0.96 在 48dp 热区上肉眼可辨，0.98 几乎看不出反馈。 */
    const val pressScale = 0.96f

    /** 读取系统无障碍动画缩放设置，当为 0f 时表示用户开启了减少动效/关闭动画。 */
    @Composable
    fun isReducedMotionEnabled(): Boolean {
        val context = LocalContext.current
        return remember(context) {
            runCatching {
                Settings.Global.getFloat(
                    context.contentResolver,
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                ) == 0f
            }.getOrDefault(false)
        }
    }
}

@Composable
fun XiaoDTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val palette = if (darkTheme) DarkXiaoDPalette else LightXiaoDPalette
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !darkTheme
                isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }

    CompositionLocalProvider(LocalXiaoDPalette provides palette) {
        MaterialTheme(
            colorScheme = if (darkTheme) NeutralDarkColors else NeutralLightColors,
            typography = XiaoDTypography,
            shapes = XiaoDShapes,
            content = content,
        )
    }
}
