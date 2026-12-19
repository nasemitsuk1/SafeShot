package com.safeshot.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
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
    val trackHeight = 24.dp
    val thumbSize = 18.dp
    val thumbPadding = 3.dp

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
                bottom = 8.dp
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
        Spacer(modifier = Modifier.height(4.dp))
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onValueChangeFinished,
            valueRange = valueRange,
            enabled = enabled,
            colors = SliderDefaults.colors(
                thumbColor = colors.accent,
                activeTrackColor = colors.accent,
                inactiveTrackColor = colors.divider,
                disabledThumbColor = colors.switchTrackOff,
                disabledActiveTrackColor = colors.switchTrackOff,
                disabledInactiveTrackColor = colors.divider
            )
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
