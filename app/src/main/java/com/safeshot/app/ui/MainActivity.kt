package com.safeshot.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.safeshot.app.animation.AnimationSandboxGenerator
import com.safeshot.app.animation.LumaVeilThemeMode
import com.safeshot.app.animation.RedactionExportStyle
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.capture.CaptureSettingsStore
import com.safeshot.app.capture.SafeShotAccessibilityService
import com.safeshot.app.model.CaptureSource
import java.util.Locale
import kotlin.math.roundToLong
import kotlin.random.Random

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SafeShotTheme {
                MainSetupScreen(
                    onOpenAppDetails = {
                        openAppDetails()
                    },
                    onOpenAccessibilitySettings = {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    },
                    onRequestBatteryUnrestricted = {
                        requestIgnoreBatteryOptimizations()
                    },
                    onSelfTestCapture = {
                        SafeShotAccessibilityService.instance?.requestCapture(
                            source = CaptureSource.MANUAL_SELF_TEST,
                            delayMs = 150L
                        )
                    },
                    onLaunchAnimationSandbox = { preferDark ->
                        val sample = AnimationSandboxGenerator.buildSampleCapture(
                            context = this,
                            preferDarkSample = preferDark
                        )
                        CaptureSessionStore.update(sample)
                        startActivity(Intent(this, EditorActivity::class.java))
                    }
                )
            }
        }
    }

    private fun openAppDetails() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        )
        startActivity(intent)
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        try {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.fromParts("package", packageName, null)
            )
            startActivity(intent)
        } catch (_: Throwable) {
            openAppDetails()
        }
    }
}

private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

@Composable
fun SafeShotTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colors = if (dark) {
        darkColorScheme(
            background = Color(0xFF000000),
            surface = Color(0xFF17171A),
            surfaceVariant = Color(0xFF222328),
            primary = Color(0xFF3B82F6)
        )
    } else {
        lightColorScheme(
            background = Color(0xFFF4F5F7),
            surface = Color(0xFFFFFFFF),
            surfaceVariant = Color(0xFFE9ECF2),
            primary = Color(0xFF2563EB)
        )
    }
    MaterialTheme(colorScheme = colors, content = content)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MainSetupScreen(
    onOpenAppDetails: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onSelfTestCapture: () -> Unit,
    onLaunchAnimationSandbox: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val systemDark = isSystemInDarkTheme()
    val isServiceRunning by SafeShotAccessibilityService.isRunning.collectAsState()

    var batteryExempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var tileDelay by remember { mutableFloatStateOf(CaptureSettingsStore.getTileDelayMs(context).toFloat()) }
    var saveOriginal by remember { mutableStateOf(CaptureSettingsStore.getSaveOriginalEnabled(context)) }
    var exportStyle by remember { mutableStateOf(CaptureSettingsStore.getRedactionExportStyle(context)) }
    var autoCropStatusBar by remember { mutableStateOf(CaptureSettingsStore.getAutoCropStatusBar(context)) }
    var animEnabled by remember { mutableStateOf(CaptureSettingsStore.getAnimationEnabled(context)) }
    var animDurationMs by remember { mutableFloatStateOf(CaptureSettingsStore.getAnimationDurationMs(context).toFloat()) }
    var animThemeMode by remember { mutableStateOf(CaptureSettingsStore.getAnimationThemeMode(context)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryExempt = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "SafeShot",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "100% Offline Privacy Screenshot & Redaction",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // 1. Accessibility Service Setup
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Accessibility Capture Service", fontWeight = FontWeight.SemiBold)
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (isServiceRunning) Color(0x2610B981) else Color(0x26EF4444)
                        ) {
                            Text(
                                text = if (isServiceRunning) "Active" else "Off",
                                color = if (isServiceRunning) Color(0xFF10B981) else Color(0xFFEF4444),
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Text(
                        text = "For sideloaded APKs on Android 15+, tap Step 1, open the top-right menu (⋮) -> Allow restricted settings, then tap Step 2 to enable SafeShot and its Side + Volume Up shortcut.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        FilledTonalButton(
                            onClick = onOpenAppDetails,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text("1. App Info")
                        }
                        Button(
                            onClick = onOpenAccessibilitySettings,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text("2. Accessibility")
                        }
                    }

                    if (isServiceRunning) {
                        FilledTonalButton(
                            onClick = onSelfTestCapture,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text("Test Capture Now")
                        }
                    }
                }
            }

            // 2. Background Keep-Alive (Samsung One UI Battery Exemption)
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Background Keep-Alive", fontWeight = FontWeight.SemiBold)
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = if (batteryExempt) Color(0x2610B981) else Color(0x26F59E0B)
                        ) {
                            Text(
                                text = if (batteryExempt) "Unrestricted" else "Optimized",
                                color = if (batteryExempt) Color(0xFF10B981) else Color(0xFFF59E0B),
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Text(
                        text = "Prevent One UI from killing the capture service in the background. Also add SafeShot under Settings -> Battery -> Background usage limits -> Never auto sleeping apps.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (!batteryExempt) {
                        Button(
                            onClick = onRequestBatteryUnrestricted,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text("Allow Unrestricted Battery")
                        }
                    } else {
                        FilledTonalButton(
                            onClick = onOpenAppDetails,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text("Open Battery & App Info")
                        }
                    }
                }
            }

            // 3. LumaVeil Transition Effect
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("LumaVeil Transition Effect", fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "Syncs transition veil, redaction mist, brackets & toolbar",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = animEnabled,
                            onCheckedChange = { enabled ->
                                animEnabled = enabled
                                CaptureSettingsStore.setAnimationEnabled(context, enabled)
                            }
                        )
                    }

                    val secFormatted = String.format(Locale.US, "%.2f s", animDurationMs / 1000f)
                    Text(
                        text = "Total Transition Duration: ${animDurationMs.roundToLong()} ms ($secFormatted)",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Slider(
                        value = animDurationMs,
                        onValueChange = { animDurationMs = it },
                        onValueChangeFinished = {
                            CaptureSettingsStore.setAnimationDurationMs(context, animDurationMs.roundToLong())
                        },
                        valueRange = 500f..1800f,
                        enabled = animEnabled
                    )

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        LumaVeilThemeMode.entries.forEach { mode ->
                            FilterChip(
                                selected = animThemeMode == mode,
                                onClick = {
                                    animThemeMode = mode
                                    CaptureSettingsStore.setAnimationThemeMode(context, mode)
                                },
                                label = { Text(mode.displayName) },
                                enabled = animEnabled
                            )
                        }
                    }

                    Button(
                        onClick = {
                            if (!animEnabled) {
                                animEnabled = true
                                CaptureSettingsStore.setAnimationEnabled(context, true)
                            }
                            val preferDark = when (animThemeMode) {
                                LumaVeilThemeMode.SYSTEM -> systemDark
                                LumaVeilThemeMode.DARK -> true
                                LumaVeilThemeMode.LIGHT -> false
                                LumaVeilThemeMode.ALTERNATE -> systemDark
                                LumaVeilThemeMode.RANDOM -> Random.nextBoolean()
                            }
                            onLaunchAnimationSandbox(preferDark)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(999.dp)
                    ) {
                        Text("Preview $secFormatted LumaVeil")
                    }
                }
            }

            // 4. Capture & Export Preferences
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Capture & Export", fontWeight = FontWeight.SemiBold)

                    // Exported Redaction Style (Match LumaVeil default vs Classic Black)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Exported Redaction Style",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = when (exportStyle) {
                                RedactionExportStyle.MATCH_LUMAVEIL ->
                                    "Irreversible static frosted mist synced to the session Light/Dark theme."
                                RedactionExportStyle.CLASSIC_BLACK ->
                                    "Irreversible sharp-corner pure black (#000000) bars."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            RedactionExportStyle.entries.forEach { style ->
                                FilterChip(
                                    selected = exportStyle == style,
                                    onClick = {
                                        exportStyle = style
                                        CaptureSettingsStore.setRedactionExportStyle(context, style)
                                    },
                                    label = { Text(style.displayName) }
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Save Original Copy", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                text = if (saveOriginal) {
                                    "Dual-save original (DCIM/Screenshots) + redacted (Pictures/SafeShot)"
                                } else {
                                    "Redacted only (Pictures/SafeShot)"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = saveOriginal,
                            onCheckedChange = { enabled ->
                                saveOriginal = enabled
                                CaptureSettingsStore.setSaveOriginalEnabled(context, enabled)
                            }
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Auto-Crop Status Bar", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                text = "Trims the visible top status bar on fullscreen captures; skips shared images and fullscreen apps.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = autoCropStatusBar,
                            onCheckedChange = { enabled ->
                                autoCropStatusBar = enabled
                                CaptureSettingsStore.setAutoCropStatusBar(context, enabled)
                            }
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    Text(
                        text = "Quick Settings Collapse Delay: ${tileDelay.roundToLong()} ms",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Slider(
                        value = tileDelay,
                        onValueChange = { tileDelay = it },
                        onValueChangeFinished = {
                            CaptureSettingsStore.setTileDelayMs(context, tileDelay.roundToLong())
                        },
                        valueRange = 200f..750f
                    )
                }
            }

            // 5. Trigger Setup
            Card(
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Trigger Setup", fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "1. Side + Volume Up (Recommended): Accessibility -> Installed apps -> SafeShot Capture Service -> SafeShot shortcut -> Press Side and Volume up buttons.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "2. Quick Settings Tile: Pull down Quick Panel -> Edit -> Add SafeShot.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "3. System Share (No A11y): Take a regular screenshot -> tap Share -> Redact with SafeShot.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}
