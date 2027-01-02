package com.safeshot.app.ui.sections

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.safeshot.app.minifloat.MiniFloatPrefs
import com.safeshot.app.minifloat.MiniFloatService
import com.safeshot.app.ui.LocalOneUiColors
import com.safeshot.app.ui.OneUiActionRow
import com.safeshot.app.ui.OneUiGroupCard
import com.safeshot.app.ui.OneUiInsetDivider
import com.safeshot.app.ui.OneUiSectionHeader
import com.safeshot.app.ui.OneUiSliderRow
import com.safeshot.app.ui.OneUiSwitchRow
import com.safeshot.app.ui.OneUiTokens
import kotlin.math.roundToInt

@Composable
fun MiniFloatSection(
    hasOverlayPermission: Boolean
) {
    val context = LocalContext.current
    val colors = LocalOneUiColors.current
    val isMiniFloatRunning by MiniFloatService.isRunning.collectAsState()

    var enabled by remember { mutableStateOf(MiniFloatPrefs.isEnabled(context)) }
    var scaleRatio by remember { mutableFloatStateOf(MiniFloatPrefs.getInitialScaleRatio(context)) }

    val scalePercent = (scaleRatio * 100f).roundToInt()

    OneUiSectionHeader(title = "MiniFloat")
    OneUiGroupCard {
        OneUiSwitchRow(
            title = "Enable MiniFloat",
            subtitle = if (enabled) {
                "Exposes Float Current & Swap Floating shortcuts for OHO+."
            } else {
                "Shortcut entry disabled until turned back on."
            },
            checked = enabled,
            onCheckedChange = { next ->
                enabled = next
                MiniFloatPrefs.setEnabled(context, next)
                if (!next && isMiniFloatRunning) {
                    val closeIntent = Intent(context, MiniFloatService::class.java).apply {
                        action = MiniFloatService.ACTION_CLOSE
                    }
                    runCatching { context.startService(closeIntent) }
                }
            }
        )
        OneUiInsetDivider()
        OneUiActionRow(
            title = "Overlay permission",
            subtitle = if (hasOverlayPermission) {
                "Granted · Appear on top enabled."
            } else {
                "Required · Tap to allow Appear on top."
            },
            subtitleColor = if (hasOverlayPermission) colors.success else colors.warning,
            onClick = {
                runCatching {
                    context.startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                    )
                }
            }
        )
        OneUiInsetDivider()
        OneUiSliderRow(
            title = "Initial window scale",
            valueLabel = "$scalePercent%",
            value = scaleRatio,
            valueRange = MiniFloatPrefs.MIN_SCALE_RATIO..MiniFloatPrefs.MAX_SCALE_RATIO,
            enabled = enabled,
            onValueChange = { scaleRatio = it },
            onValueChangeFinished = {
                MiniFloatPrefs.setInitialScaleRatio(context, scaleRatio)
            }
        )

        if (isMiniFloatRunning) {
            OneUiInsetDivider()
            OneUiActionRow(
                title = "Close active floating window",
                subtitle = "Restores the floating app back to the main display.",
                showChevron = false,
                onClick = {
                    val closeIntent = Intent(context, MiniFloatService::class.java).apply {
                        action = MiniFloatService.ACTION_CLOSE
                    }
                    runCatching { context.startService(closeIntent) }
                }
            )
        }

        OneUiInsetDivider()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = OneUiTokens.RowHorizontalPadding,
                    vertical = 12.dp
                )
        ) {
            Text(
                text = "OHO+: Home screen shortcuts → Float Current / Swap Floating.",
                color = colors.textSecondary,
                fontSize = 12.5.sp,
                lineHeight = 17.sp
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "Bottom pill: tap to dock · long press to swap · drag down for fullscreen · swipe up to dismiss.",
                color = colors.textSecondary,
                fontSize = 12.5.sp,
                lineHeight = 17.sp
            )
        }
    }
}
