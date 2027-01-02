package com.safeshot.app.ui.sections

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.safeshot.app.bypass.BypassController
import com.safeshot.app.bypass.BypassPhase
import com.safeshot.app.bypass.BypassPrefs
import com.safeshot.app.bypass.BypassTrigger
import com.safeshot.app.notification.LiveCaptureCapsuleManager
import com.safeshot.app.ui.LocalOneUiColors
import com.safeshot.app.ui.OneUiGroupCard
import com.safeshot.app.ui.OneUiInsetDivider
import com.safeshot.app.ui.OneUiSectionHeader
import com.safeshot.app.ui.OneUiSliderRow
import com.safeshot.app.ui.OneUiSwitchRow
import com.safeshot.app.ui.OneUiTokens
import kotlin.math.roundToInt

@Composable
fun BypassChargingSection() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val colors = LocalOneUiColors.current
    val snapshot by BypassController.snapshot.collectAsState()
    val config = snapshot.config
    val telemetry = snapshot.telemetry

    var sliderTargetPercent by remember(config.pcQuotaTargetPercent) {
        mutableFloatStateOf(config.pcQuotaTargetPercent.toFloat())
    }
    var canPromoteCapsule by remember {
        mutableStateOf(LiveCaptureCapsuleManager.canPostPromotedNotifications(context))
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canPromoteCapsule = LiveCaptureCapsuleManager.canPostPromotedNotifications(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        BypassController.refresh(context, BypassTrigger.UI_RESUME)
    }

    val phaseText = when {
        snapshot.remainingScreenOffGraceSec > 0 ->
            "Screen off · Resuming normal charging in ${snapshot.remainingScreenOffGraceSec}s"
        snapshot.phase == BypassPhase.ACTIVE_BYPASS ->
            "PT mode active · Direct USB power"
        snapshot.phase == BypassPhase.NEGOTIATING -> if (snapshot.remainingNegotiationSec > 0) {
            "Negotiating PPS… (${snapshot.remainingNegotiationSec}s lock)"
        } else {
            "Verifying hardware bypass state…"
        }
        snapshot.phase == BypassPhase.IDLE_CHARGING ->
            "Normal charging · Screen off or locked"
        snapshot.phase == BypassPhase.WAITING_FOR_CHARGER ->
            "Enabled · Waiting for charger"
        snapshot.phase == BypassPhase.BATTERY_TOO_LOW ->
            "Paused · Battery below 20%"
        snapshot.phase == BypassPhase.PC_MODE_CHARGING ->
            "PC quota · Charging to ${config.pcQuotaTargetPercent}%"
        snapshot.phase == BypassPhase.SHIZUKU_UNAVAILABLE ->
            "Shizuku required to toggle pass_through"
        snapshot.phase == BypassPhase.FALLBACK_WARNING ->
            snapshot.lastNote ?: "Not confirmed — check PPS charger"
        else ->
            "Off · Normal charging"
    }

    val phaseColor = when (snapshot.phase) {
        BypassPhase.ACTIVE_BYPASS -> colors.success
        BypassPhase.NEGOTIATING,
        BypassPhase.PC_MODE_CHARGING,
        BypassPhase.FALLBACK_WARNING,
        BypassPhase.BATTERY_TOO_LOW,
        BypassPhase.SHIZUKU_UNAVAILABLE -> colors.warning
        BypassPhase.IDLE_CHARGING,
        BypassPhase.WAITING_FOR_CHARGER,
        BypassPhase.OFF -> colors.textSecondary
    }

    val miscSourceTag = when {
        telemetry.miscEventFromBroadcast != null -> "broadcast"
        telemetry.miscEventFromDump != null -> "dump"
        else -> "n/a"
    }
    val miscHexText = telemetry.effectiveMiscEvent?.let {
        "0x${it.toUInt().toString(16)} ($miscSourceTag)"
    } ?: "n/a"
    val passThroughText = telemetry.passThroughSettingValue?.toString() ?: "n/a"
    val screenStateText = when {
        !telemetry.isScreenInteractive -> "Screen off"
        telemetry.isDeviceLocked -> "Locked"
        else -> "In use (unlocked)"
    }
    val remainText = when (val r = telemetry.chargeTimeRemainingMs) {
        null -> "n/a"
        -1L -> "-1 (paused)"
        else -> "${r / 1000L}s"
    }
    val counterText = telemetry.chargeCounterMicroAh?.let {
        "$it µAh (${telemetry.chargeCounterFlatSeconds}s flat)"
    } ?: "n/a"
    val currentText = telemetry.currentNowMicroAmps?.let {
        "${it / 1000L} mA (ref only)"
    } ?: "n/a"

    val canManualPulse = config.enabled &&
        telemetry.plugged &&
        snapshot.phase != BypassPhase.NEGOTIATING &&
        snapshot.phase != BypassPhase.SHIZUKU_UNAVAILABLE

    OneUiSectionHeader(title = "Bypass charging (One UI)")
    OneUiGroupCard {
        OneUiSwitchRow(
            title = "Pause USB power delivery",
            subtitle = phaseText,
            checked = config.enabled,
            onCheckedChange = { enabled ->
                BypassController.setEnabled(context, enabled)
            }
        )
        OneUiInsetDivider()
        OneUiSwitchRow(
            title = "Only while using phone",
            subtitle = "Enables PT mode when screen is on & unlocked; resumes normal charging 15s after screen off.",
            checked = config.onlyWhileUsingPhone,
            onCheckedChange = { next ->
                BypassController.updateConfig(context) { it.copy(onlyWhileUsingPhone = next) }
            }
        )

        if (Build.VERSION.SDK_INT >= 36 && !canPromoteCapsule) {
            OneUiInsetDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = OneUiTokens.RowHorizontalPadding,
                        vertical = 12.dp
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "PT mode status bar capsule",
                        color = colors.textPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "Allow Live notifications in system settings to show the \"PT\" pill.",
                        color = colors.warning,
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp
                    )
                }
                FilledTonalButton(
                    onClick = {
                        val promoIntent = Intent("android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS").apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val fallbackIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        val appDetailsIntent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", context.packageName, null)
                        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                        runCatching { context.startActivity(promoIntent) }
                            .onFailure {
                                runCatching { context.startActivity(fallbackIntent) }
                                    .onFailure { runCatching { context.startActivity(appDetailsIntent) } }
                            }
                    },
                    shape = RoundedCornerShape(percent = 50),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.masterPill,
                        contentColor = colors.textPrimary
                    )
                ) {
                    Text("Allow", fontSize = 13.sp)
                }
            }
        }

        OneUiInsetDivider()

        // Hardware verification telemetry block
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = OneUiTokens.RowHorizontalPadding,
                    vertical = 12.dp
                ),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "Hardware verification",
                color = phaseColor,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            TelemetryLine(label = "screen", value = screenStateText)
            TelemetryLine(label = "pass_through", value = passThroughText)
            TelemetryLine(label = "misc_event", value = miscHexText)
            if (!telemetry.directChargingStatus.isNullOrBlank()) {
                TelemetryLine(label = "chg_status", value = telemetry.directChargingStatus)
            }
            TelemetryLine(label = "remain", value = remainText)
            TelemetryLine(label = "charge_counter", value = counterText)
            TelemetryLine(label = "current_now", value = currentText)

            if (!snapshot.lastNote.isNullOrBlank() && snapshot.phase != BypassPhase.FALLBACK_WARNING) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = snapshot.lastNote!!,
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }

            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                FilledTonalButton(
                    onClick = { BypassController.manualVerifyWithDumpsys(context) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(percent = 50),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.masterPill,
                        contentColor = colors.textPrimary
                    )
                ) {
                    Text("Verify", fontSize = 13.sp)
                }
                FilledTonalButton(
                    enabled = canManualPulse,
                    onClick = { BypassController.sendManualPulse(context) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(percent = 50),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.masterPill,
                        contentColor = colors.textPrimary
                    )
                ) {
                    Text("Re-pulse", fontSize = 13.sp)
                }
            }
        }

        OneUiInsetDivider()
        OneUiSwitchRow(
            title = "Keep active guard",
            subtitle = "Restores pass_through=1 if Game Tools or GOS resets it to 0.",
            checked = config.keepActiveGuardEnabled,
            onCheckedChange = { next ->
                BypassController.updateConfig(context) { it.copy(keepActiveGuardEnabled = next) }
            }
        )
        OneUiInsetDivider()
        OneUiSwitchRow(
            title = "Auto re-handshake pulse",
            subtitle = "Sends 0→1 on plug-in or unlock (respects 30s PPS lock).",
            checked = config.rehandshakePulseEnabled,
            onCheckedChange = { next ->
                BypassController.updateConfig(context) { it.copy(rehandshakePulseEnabled = next) }
            }
        )
        OneUiInsetDivider()
        OneUiSwitchRow(
            title = "PC quota mode (3% hysteresis)",
            subtitle = "Charges up to target, pauses, and resumes below target−3%.",
            checked = config.pcQuotaEnabled,
            onCheckedChange = { next ->
                BypassController.updateConfig(context) { it.copy(pcQuotaEnabled = next) }
            }
        )
        if (config.pcQuotaEnabled) {
            OneUiInsetDivider()
            val targetInt = sliderTargetPercent.roundToInt()
            val lowThreshold = (targetInt - config.hysteresisPercent).coerceAtLeast(20)
            OneUiSliderRow(
                title = "Target battery level",
                valueLabel = "$targetInt% (recharge < $lowThreshold%)",
                value = sliderTargetPercent,
                valueRange = BypassPrefs.MIN_TARGET_PERCENT.toFloat()..BypassPrefs.MAX_TARGET_PERCENT.toFloat(),
                onValueChange = { sliderTargetPercent = it.roundToInt().toFloat() },
                onValueChangeFinished = {
                    val savedTarget = sliderTargetPercent.roundToInt()
                    BypassController.updateConfig(context) {
                        it.copy(pcQuotaTargetPercent = savedTarget)
                    }
                }
            )
        }
        OneUiInsetDivider()
        Text(
            text = "Requires ≥25W USB-PD PPS charger, Fast charging enabled, and battery ≥20%. Set One UI Battery protection higher than your PC quota target (or off) to avoid conflicts.",
            color = colors.textSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp,
            modifier = Modifier.padding(
                horizontal = OneUiTokens.RowHorizontalPadding,
                vertical = 12.dp
            )
        )
    }
}

@Composable
private fun TelemetryLine(label: String, value: String) {
    val colors = LocalOneUiColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = colors.textSecondary,
            fontSize = 12.5.sp
        )
        Text(
            text = value,
            color = colors.textPrimary,
            fontSize = 12.5.sp,
            style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum")
        )
    }
}
