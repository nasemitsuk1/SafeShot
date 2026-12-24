package com.safeshot.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.positionChanged
import kotlin.math.abs
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Immutable
data class OneUiColors(
    val background: Color,
    val card: Color,
    val masterPill: Color,
    val masterPillOff: Color,
    val divider: Color,
    val accent: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val switchTrackOff: Color,
    val switchThumb: Color,
    val sliderInactiveTrack: Color,
    val sliderThumbCore: Color,
    val success: Color,
    val warning: Color,
    val ripple: Color
)

val LightOneUiColors = OneUiColors(
    background = Color(0xFFF3F3F5),
    card = Color(0xFFFFFFFF),
    masterPill = Color(0xFFE9E9EB),
    masterPillOff = Color(0xFFE9E9EB),
    divider = Color(0xFFE6E6EA),
    accent = Color(0xFF357AFF),
    textPrimary = Color(0xFF101012),
    textSecondary = Color(0xFF6F7075),
    switchTrackOff = Color(0xFF8F9095),
    switchThumb = Color(0xFFFFFFFF),
    sliderInactiveTrack = Color(0xFFD5D5DA),
    sliderThumbCore = Color(0xFFFFFFFF),
    success = Color(0xFF0E9F6E),
    warning = Color(0xFFD97706),
    ripple = Color(0x14000000)
)

val DarkOneUiColors = OneUiColors(
    background = Color(0xFF000000),
    card = Color(0xFF171719),
    masterPill = Color(0xFF2D2D2F),
    masterPillOff = Color(0xFF232325),
    divider = Color(0xFF333336),
    accent = Color(0xFF3979FF),
    textPrimary = Color(0xFFF5F5F7),
    textSecondary = Color(0xFF9A9BA0),
    switchTrackOff = Color(0xFF616065),
    switchThumb = Color(0xFFFFFFFF),
    sliderInactiveTrack = Color(0xFF3A3A3E),
    sliderThumbCore = Color(0xFF000000),
    success = Color(0xFF34D399),
    warning = Color(0xFFF59E0B),
    ripple = Color(0x1FFFFFFF)
)

val LocalOneUiColors = staticCompositionLocalOf { LightOneUiColors }

object OneUiTokens {
    val ScreenHorizontalMargin = 12.dp
    val CardCornerRadius = 26.dp
    val RowHorizontalPadding = 20.dp
    val RowVerticalPadding = 14.dp
    val DividerThickness = 0.75.dp
    val GroupSpacing = 12.dp
}

// Resolves to Samsung's system One UI Sans variable font (OneUISans-VF.ttf, family "sec")
// on One UI devices, and falls back gracefully to Android default sans-serif elsewhere.
private val OneUiDeviceFontName = DeviceFontFamilyName("sec")

val OneUiFontFamily: FontFamily = FontFamily(
    Font(OneUiDeviceFontName, FontWeight.Light),
    Font(OneUiDeviceFontName, FontWeight.Normal),
    Font(OneUiDeviceFontName, FontWeight.Medium),
    Font(OneUiDeviceFontName, FontWeight.SemiBold),
    Font(OneUiDeviceFontName, FontWeight.Bold)
)

fun Typography.withOneUiFont(): Typography = copy(
    displayLarge = displayLarge.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    displayMedium = displayMedium.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    displaySmall = displaySmall.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    headlineLarge = headlineLarge.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    headlineMedium = headlineMedium.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    headlineSmall = headlineSmall.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    titleLarge = titleLarge.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    titleMedium = titleMedium.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    titleSmall = titleSmall.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    bodyLarge = bodyLarge.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    bodyMedium = bodyMedium.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    bodySmall = bodySmall.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    labelLarge = labelLarge.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    labelMedium = labelMedium.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp),
    labelSmall = labelSmall.copy(fontFamily = OneUiFontFamily, letterSpacing = 0.sp)
)

@Composable
fun OneUiSectionHeader(
    title: String,
    modifier: Modifier = Modifier
) {
    val colors = LocalOneUiColors.current
    Text(
        text = title,
        color = colors.textSecondary,
        fontSize = 13.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.sp,
        fontWeight = FontWeight.SemiBold,
        style = LocalTextStyle.current.copy(
            platformStyle = PlatformTextStyle(includeFontPadding = false)
        ),
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = OneUiTokens.ScreenHorizontalMargin + OneUiTokens.RowHorizontalPadding,
                end = OneUiTokens.ScreenHorizontalMargin + OneUiTokens.RowHorizontalPadding,
                top = 16.dp,
                bottom = 4.dp
            )
    )
}

@Composable
fun OneUiGroupCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalOneUiColors.current
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = OneUiTokens.ScreenHorizontalMargin),
        shape = RoundedCornerShape(OneUiTokens.CardCornerRadius),
        color = colors.card,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
fun OneUiInsetDivider(modifier: Modifier = Modifier) {
    val colors = LocalOneUiColors.current
    HorizontalDivider(
        modifier = modifier.padding(horizontal = OneUiTokens.RowHorizontalPadding),
        thickness = OneUiTokens.DividerThickness,
        color = colors.divider
    )
}

@Composable
fun OneUiMasterSwitchBar(
    checked: Boolean,
    label: String,
    subtitle: String? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalOneUiColors.current
    val pillColor by animateColorAsState(
        targetValue = if (checked) colors.masterPill else colors.masterPillOff,
        animationSpec = tween(durationMillis = 180),
        label = "masterPillColor"
    )
    val labelColor by animateColorAsState(
        targetValue = if (checked) colors.accent else colors.textPrimary,
        animationSpec = tween(durationMillis = 180),
        label = "masterLabelColor"
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = OneUiTokens.ScreenHorizontalMargin)
            .clip(RoundedCornerShape(percent = 50))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = colors.ripple),
                onClick = onClick
            ),
        shape = RoundedCornerShape(percent = 50),
        color = pillColor,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 22.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    text = label,
                    color = labelColor,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        color = colors.textSecondary,
                        fontSize = 12.sp,
                        lineHeight = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            OneUiSwitch(
                checked = checked,
                onCheckedChange = null
            )
        }
    }
}

@Composable
fun OneUiSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = LocalOneUiColors.current
    val trackWidth = 44.dp
    val trackHeight = 25.dp
    val thumbSize = 20.dp
    val thumbPadding = 2.5.dp

    val trackColor by animateColorAsState(
        targetValue = if (checked) colors.accent else colors.switchTrackOff,
        animationSpec = tween(durationMillis = 180),
        label = "oneUiSwitchTrack"
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) trackWidth - thumbSize - thumbPadding else thumbPadding,
        animationSpec = tween(durationMillis = 180),
        label = "oneUiSwitchThumb"
    )

    val clickableModifier = if (onCheckedChange != null && enabled) {
        Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = { onCheckedChange(!checked) }
        )
    } else {
        Modifier
    }

    Box(
        modifier = modifier
            .alpha(if (enabled) 1f else 0.4f)
            .size(width = trackWidth, height = trackHeight)
            .clip(CircleShape)
            .background(trackColor)
            .then(clickableModifier),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(thumbSize)
                .clip(CircleShape)
                .background(colors.switchThumb)
        )
    }
}

@Composable
fun OneUiSwitchRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = LocalOneUiColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = colors.ripple),
                onClick = { onCheckedChange(!checked) }
            )
            .padding(
                horizontal = OneUiTokens.RowHorizontalPadding,
                vertical = OneUiTokens.RowVerticalPadding
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 16.dp)
                .alpha(if (enabled) 1f else 0.45f)
        ) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = 22.sp
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 17.sp
                )
            }
        }
        OneUiSwitch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled
        )
    }
}

/**
 * Native One UI 9 split-action switch row modeled on Settings -> Display -> Eye comfort shield:
 * - Left area: title + accent-colored active value subtitle (tapping opens the option picker).
 * - Thin vertical hairline divider (`|`).
 * - Right area: independent One UI switch toggling the feature on/off.
 */
@Composable
fun OneUiSplitSwitchRow(
    title: String,
    valueSubtitle: String,
    checked: Boolean,
    onBodyClick: () -> Unit,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = LocalOneUiColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .heightIn(min = 60.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .clickable(
                    enabled = enabled,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = ripple(color = colors.ripple),
                    onClick = onBodyClick
                )
                .padding(
                    start = OneUiTokens.RowHorizontalPadding,
                    end = 14.dp,
                    top = OneUiTokens.RowVerticalPadding,
                    bottom = OneUiTokens.RowVerticalPadding
                )
                .alpha(if (enabled) 1f else 0.45f),
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = 22.sp
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = valueSubtitle,
                color = if (checked) colors.accent else colors.textSecondary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Normal,
                lineHeight = 17.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Box(
            modifier = Modifier
                .width(OneUiTokens.DividerThickness)
                .height(24.dp)
                .background(colors.divider)
        )

        Box(
            modifier = Modifier
                .fillMaxHeight()
                .clickable(
                    enabled = enabled,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = ripple(color = colors.ripple),
                    onClick = { onCheckedChange(!checked) }
                )
                .padding(start = 16.dp, end = OneUiTokens.RowHorizontalPadding),
            contentAlignment = Alignment.Center
        ) {
            OneUiSwitch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled
            )
        }
    }
}

/**
 * Native One UI 9 single-choice row modeled on Settings -> Display -> Motion smoothness / Screen mode:
 * displays the selected option in Samsung Blue directly beneath the title with zero chevron clutter.
 */
@Composable
fun OneUiChoiceRow(
    title: String,
    selectedValue: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = LocalOneUiColors.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = colors.ripple),
                onClick = onClick
            )
            .padding(
                horizontal = OneUiTokens.RowHorizontalPadding,
                vertical = OneUiTokens.RowVerticalPadding
            )
            .alpha(if (enabled) 1f else 0.42f),
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = title,
            color = colors.textPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 22.sp
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = selectedValue,
            color = colors.accent,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Normal,
            lineHeight = 17.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun OneUiActionRow(
    title: String,
    subtitle: String? = null,
    valueText: String? = null,
    subtitleColor: Color? = null,
    showChevron: Boolean = true,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalOneUiColors.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable(
                enabled = enabled,
                interactionSource = remember { MutableInteractionSource() },
                indication = ripple(color = colors.ripple),
                onClick = onClick
            )
            .padding(
                horizontal = OneUiTokens.RowHorizontalPadding,
                vertical = OneUiTokens.RowVerticalPadding
            )
            .alpha(if (enabled) 1f else 0.42f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        ) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = 22.sp
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    color = subtitleColor ?: colors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 17.sp
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (!valueText.isNullOrBlank()) {
                Text(
                    text = valueText,
                    color = colors.accent,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1
                )
            }
            if (showChevron) {
                if (!valueText.isNullOrBlank()) {
                    Spacer(modifier = Modifier.width(4.dp))
                }
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = colors.textSecondary.copy(alpha = 0.7f),
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

/**
 * Native One UI 9 pill-track slider modeled on Settings -> Display -> Brightness:
 * - Continuous rounded pill track (12dp height, Samsung Blue active / muted gray inactive, no gap or end dot).
 * - Circular ring thumb (black core in Dark mode, white core in Light mode, Samsung Blue outer stroke).
 * - Supports both tap-to-seek and smooth horizontal dragging with tactile thumb expansion.
 */
@Composable
fun OneUiSlider(
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = LocalOneUiColors.current
    val density = LocalDensity.current
    var trackWidthPx by remember { mutableIntStateOf(0) }
    var isPressed by remember { mutableStateOf(false) }

    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnValueChangeFinished by rememberUpdatedState(onValueChangeFinished)
    val latestRange by rememberUpdatedState(valueRange)

    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(1e-6f)
    val fraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)

    val thumbScale by animateFloatAsState(
        targetValue = if (isPressed && enabled) 1.12f else 1f,
        animationSpec = tween(durationMillis = 120),
        label = "oneUiSliderThumbScale"
    )

    val trackHeightPx = with(density) { 12.dp.toPx() }
    val thumbOuterRadiusPx = with(density) { 10.5.dp.toPx() }
    val thumbStrokePx = with(density) { 2.5.dp.toPx() }

    fun mapTouchXToValue(x: Float): Float {
        val usableStart = thumbOuterRadiusPx
        val usableEnd = (trackWidthPx.toFloat() - thumbOuterRadiusPx).coerceAtLeast(usableStart + 1f)
        val clampedFrac = ((x - usableStart) / (usableEnd - usableStart)).coerceIn(0f, 1f)
        val range = latestRange
        return range.start + clampedFrac * (range.endInclusive - range.start)
    }

    val activeColor = if (enabled) colors.accent else colors.switchTrackOff
    val inactiveColor = colors.sliderInactiveTrack
    val coreColor = colors.sliderThumbCore

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .onSizeChanged { trackWidthPx = it.width }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val touchSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val startX = down.position.x
                    val startY = down.position.y
                    var dragging = false
                    var cancelledForScroll = false

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            if (!cancelledForScroll) {
                                if (!dragging) {
                                    latestOnValueChange(mapTouchXToValue(change.position.x))
                                }
                                change.consume()
                                isPressed = false
                                latestOnValueChangeFinished()
                            }
                            break
                        }
                        if (change.isConsumed) {
                            cancelledForScroll = true
                            isPressed = false
                            break
                        }
                        if (!dragging) {
                            val dx = abs(change.position.x - startX)
                            val dy = abs(change.position.y - startY)
                            if (dy > touchSlop && dy > dx * 1.15f) {
                                // Yield cleanly to parent verticalScroll
                                cancelledForScroll = true
                                isPressed = false
                                break
                            }
                            if (dx > touchSlop * 0.6f) {
                                dragging = true
                                isPressed = true
                                latestOnValueChange(mapTouchXToValue(change.position.x))
                                change.consume()
                            }
                        } else if (change.positionChanged()) {
                            latestOnValueChange(mapTouchXToValue(change.position.x))
                            change.consume()
                        }
                    }
                    isPressed = false
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cy = size.height * 0.5f
            val trackTop = cy - trackHeightPx * 0.5f
            val trackCorner = CornerRadius(trackHeightPx * 0.5f, trackHeightPx * 0.5f)

            val usableStart = thumbOuterRadiusPx
            val usableEnd = (size.width - thumbOuterRadiusPx).coerceAtLeast(usableStart + 1f)
            val thumbCx = usableStart + fraction * (usableEnd - usableStart)

            // 1. Full continuous rounded pill track (inactive background)
            drawRoundRect(
                color = inactiveColor,
                topLeft = Offset(0f, trackTop),
                size = Size(size.width, trackHeightPx),
                cornerRadius = trackCorner
            )

            // 2. Continuous active pill fill up to thumb center
            val activeWidth = (thumbCx + trackHeightPx * 0.5f).coerceIn(trackHeightPx, size.width)
            drawRoundRect(
                color = activeColor,
                topLeft = Offset(0f, trackTop),
                size = Size(activeWidth, trackHeightPx),
                cornerRadius = trackCorner
            )

            // 3. One UI 9 circular ring thumb (dark/white core + Samsung Blue outer ring)
            val scaledRadius = thumbOuterRadiusPx * thumbScale
            val innerRadius = (scaledRadius - thumbStrokePx * 0.5f).coerceAtLeast(2f)
            drawCircle(
                color = coreColor,
                radius = innerRadius,
                center = Offset(thumbCx, cy)
            )
            drawCircle(
                color = activeColor,
                radius = innerRadius,
                center = Offset(thumbCx, cy),
                style = Stroke(width = thumbStrokePx)
            )
        }
    }
}

@Composable
fun OneUiSliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val colors = LocalOneUiColors.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = OneUiTokens.RowHorizontalPadding,
                end = OneUiTokens.RowHorizontalPadding,
                top = OneUiTokens.RowVerticalPadding,
                bottom = 10.dp
            )
            .alpha(if (enabled) 1f else 0.42f)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = title,
                color = colors.textPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f).padding(end = 12.dp)
            )
            Text(
                text = valueLabel,
                color = colors.textSecondary,
                fontSize = 14.sp,
                style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
                maxLines = 1
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        OneUiSlider(
            value = value,
            valueRange = valueRange,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            enabled = enabled
        )
    }
}

@Composable
fun OneUiBottomDialog(
    title: String,
    onDismiss: () -> Unit,
    dismissText: String = "Cancel",
    content: @Composable ColumnScope.() -> Unit
) {
    val colors = LocalOneUiColors.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 14.dp),
            contentAlignment = Alignment.BottomCenter
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    ),
                shape = RoundedCornerShape(OneUiTokens.CardCornerRadius),
                color = colors.card,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 22.dp, bottom = 10.dp)
                ) {
                    Text(
                        text = title,
                        color = colors.textPrimary,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    content()
                    Spacer(modifier = Modifier.height(6.dp))
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp),
                        shape = RoundedCornerShape(percent = 50)
                    ) {
                        Text(
                            text = dismissText,
                            color = colors.textPrimary,
                            style = MaterialTheme.typography.labelLarge,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun <T> OneUiSingleChoiceDialog(
    title: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    descriptionOf: ((T) -> String?)? = null,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalOneUiColors.current
    OneUiBottomDialog(
        title = title,
        onDismiss = onDismiss
    ) {
        options.forEachIndexed { index, option ->
            val isSelected = option == selected
            val desc = descriptionOf?.invoke(option)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(color = colors.ripple),
                        onClick = {
                            onSelect(option)
                            onDismiss()
                        }
                    )
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = labelOf(option),
                        color = if (isSelected) colors.accent else colors.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                    )
                    if (!desc.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = desc,
                            color = colors.textSecondary,
                            fontSize = 13.sp,
                            lineHeight = 17.sp
                        )
                    }
                }
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            if (index < options.lastIndex) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 24.dp),
                    thickness = OneUiTokens.DividerThickness,
                    color = colors.divider
                )
            }
        }
    }
}
