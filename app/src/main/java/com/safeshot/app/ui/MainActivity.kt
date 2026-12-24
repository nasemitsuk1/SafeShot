package com.safeshot.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.safeshot.app.animation.AnimationSandboxGenerator
import com.safeshot.app.animation.LumaVeilThemeMode
import com.safeshot.app.animation.RedactionExportStyle
import com.safeshot.app.capture.CaptureSessionStore
import com.safeshot.app.capture.CaptureSettingsStore
import com.safeshot.app.capture.SafeShotAccessibilityService
import com.safeshot.app.detection.AlwaysHideKeyword
import com.safeshot.app.detection.AlwaysHideKeywordStore
import com.safeshot.app.detection.PrivacyDetectorRegistry
import com.safeshot.app.export.MediaStoreSafeExporter
import com.safeshot.app.model.CaptureSource
import com.safeshot.app.notification.LiveCaptureCapsuleManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToLong
import kotlin.random.Random

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PrivacyDetectorRegistry.configure(applicationContext)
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
    val oneUiColors = if (dark) DarkOneUiColors else LightOneUiColors
    val colors = if (dark) {
        darkColorScheme(
            background = oneUiColors.background,
            surface = oneUiColors.card,
            surfaceVariant = oneUiColors.masterPill,
            primary = oneUiColors.accent,
            onBackground = oneUiColors.textPrimary,
            onSurface = oneUiColors.textPrimary,
            onSurfaceVariant = oneUiColors.textSecondary
        )
    } else {
        lightColorScheme(
            background = oneUiColors.background,
            surface = oneUiColors.card,
            surfaceVariant = oneUiColors.masterPill,
            primary = oneUiColors.accent,
            onBackground = oneUiColors.textPrimary,
            onSurface = oneUiColors.textPrimary,
            onSurfaceVariant = oneUiColors.textSecondary
        )
    }
    CompositionLocalProvider(LocalOneUiColors provides oneUiColors) {
        MaterialTheme(colorScheme = colors, content = content)
    }
}

@Composable
private fun MainSetupScreen(
    onOpenAppDetails: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onSelfTestCapture: () -> Unit,
    onLaunchAnimationSandbox: (Boolean) -> Unit
) {
    MaterialTheme(
        colorScheme = MaterialTheme.colorScheme,
        typography = MaterialTheme.typography.withOneUiFont()
    ) {
        MainSetupScreenContent(
            onOpenAppDetails = onOpenAppDetails,
            onOpenAccessibilitySettings = onOpenAccessibilitySettings,
            onRequestBatteryUnrestricted = onRequestBatteryUnrestricted,
            onSelfTestCapture = onSelfTestCapture,
            onLaunchAnimationSandbox = onLaunchAnimationSandbox
        )
    }
}

@Composable
private fun MainSetupScreenContent(
    onOpenAppDetails: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onSelfTestCapture: () -> Unit,
    onLaunchAnimationSandbox: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val systemDark = isSystemInDarkTheme()
    val colors = LocalOneUiColors.current
    val scope = rememberCoroutineScope()
    val isServiceRunning by SafeShotAccessibilityService.isRunning.collectAsState()

    var batteryExempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var tileDelay by remember { mutableFloatStateOf(CaptureSettingsStore.getTileDelayMs(context).toFloat()) }
    var saveOriginal by remember { mutableStateOf(CaptureSettingsStore.getSaveOriginalEnabled(context)) }
    var exportStyle by remember { mutableStateOf(CaptureSettingsStore.getRedactionExportStyle(context)) }
    var autoCropStatusBar by remember { mutableStateOf(CaptureSettingsStore.getAutoCropStatusBar(context)) }
    var shareOnlyDefault by remember { mutableStateOf(CaptureSettingsStore.getShareOnlyDefault(context)) }
    var liveCapsuleEnabled by remember { mutableStateOf(CaptureSettingsStore.getLiveCapsuleModeEnabled(context)) }
    var hasNotifPermission by remember { mutableStateOf(LiveCaptureCapsuleManager.hasPostNotificationsPermission(context)) }
    var canPromote by remember { mutableStateOf(LiveCaptureCapsuleManager.canPostPromotedNotifications(context)) }
    var isTestingCapsule by remember { mutableStateOf(false) }
    var keywords by remember { mutableStateOf(AlwaysHideKeywordStore.getAll(context)) }
    var newKeywordText by remember { mutableStateOf("") }

    var animEnabled by remember { mutableStateOf(CaptureSettingsStore.getAnimationEnabled(context)) }
    var animDurationMs by remember { mutableFloatStateOf(CaptureSettingsStore.getAnimationDurationMs(context).toFloat()) }
    var animThemeMode by remember { mutableStateOf(CaptureSettingsStore.getAnimationThemeMode(context)) }

    var showMenu by remember { mutableStateOf(false) }
    var showExportStyleDialog by remember { mutableStateOf(false) }
    var showThemeModeDialog by remember { mutableStateOf(false) }
    var showTriggerGuideDialog by remember { mutableStateOf(false) }
    var showSetupDialog by remember { mutableStateOf(false) }
    var showKeywordsDialog by remember { mutableStateOf(false) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifPermission = LiveCaptureCapsuleManager.hasPostNotificationsPermission(context)
        canPromote = LiveCaptureCapsuleManager.canPostPromotedNotifications(context)
        if (granted) {
            liveCapsuleEnabled = true
            CaptureSettingsStore.setLiveCapsuleModeEnabled(context, true)
        } else {
            liveCapsuleEnabled = false
            CaptureSettingsStore.setLiveCapsuleModeEnabled(context, false)
            Toast.makeText(
                context,
                "Notification permission is required for 60s Live Capsule.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            MediaStoreSafeExporter.cleanupExpiredShareCache(context.applicationContext)
        }
    }

    val scrollState = rememberScrollState()
    // Calibrated to SM_S9370 One UI 9 Settings geometry (title ~148dp, first card/pill ~291dp from screen top)
    val expandedHeaderHeight = 196.dp
    val toolbarHeight = 56.dp
    val headerToPillGap = 6.dp
    val collapseRangePx = with(LocalDensity.current) { expandedHeaderHeight.toPx() }
    val collapseProgress by remember {
        derivedStateOf { (scrollState.value / collapseRangePx).coerceIn(0f, 1f) }
    }
    val toolbarOffsetPx by remember {
        derivedStateOf { (collapseRangePx - scrollState.value).coerceAtLeast(0f) }
    }
    val expandedTitleAlpha = (1f - collapseProgress * 1.6f).coerceIn(0f, 1f)
    val collapsedTitleAlpha = ((collapseProgress - 0.55f) / 0.45f).coerceIn(0f, 1f)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryExempt = isIgnoringBatteryOptimizations(context)
                hasNotifPermission = LiveCaptureCapsuleManager.hasPostNotificationsPermission(context)
                canPromote = LiveCaptureCapsuleManager.canPostPromotedNotifications(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val secFormatted = String.format(Locale.US, "%.2f s", animDurationMs / 1000f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            // One UI 9 Settings proportioned centered title block (no subtitle)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(expandedHeaderHeight)
                    .padding(top = 34.dp)
                    .alpha(expandedTitleAlpha),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Safe Shot",
                    color = colors.textPrimary,
                    fontSize = 34.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.4).sp
                )
            }

            // Reserves vertical slot for the official collapsing toolbar row (⋮ sits above the On pill)
            Spacer(modifier = Modifier.height(toolbarHeight + headerToPillGap))

            // Nice Shot style master switch pill linked to Accessibility Capture Service
            OneUiMasterSwitchBar(
                checked = isServiceRunning,
                label = if (isServiceRunning) "On" else "Off",
                subtitle = null,
                onClick = {
                    if (isServiceRunning) {
                        onOpenAccessibilitySettings()
                    } else {
                        showSetupDialog = true
                    }
                }
            )

            // Compact sideload setup prompt shown only while the service is off
            if (!isServiceRunning) {
                Spacer(modifier = Modifier.height(OneUiTokens.GroupSpacing))
                OneUiGroupCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = OneUiTokens.RowHorizontalPadding, vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Set up Accessibility Service",
                            color = colors.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "For sideloaded APKs on Android 15+: open Step 1 -> menu (⋮) -> Allow restricted settings, then enable SafeShot in Step 2.",
                            color = colors.textSecondary,
                            fontSize = 13.sp,
                            lineHeight = 18.sp
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FilledTonalButton(
                                onClick = onOpenAppDetails,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(percent = 50),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = colors.masterPill,
                                    contentColor = colors.textPrimary
                                )
                            ) {
                                Text("1. App Info", fontSize = 14.sp)
                            }
                            Button(
                                onClick = onOpenAccessibilitySettings,
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(percent = 50),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accent,
                                    contentColor = Color.White
                                )
                            ) {
                                Text("2. Accessibility", fontSize = 14.sp)
                            }
                        }
                    }
                }
            }

            // Group 1: Screenshots (Nice Shot structure)
            OneUiSectionHeader(title = "Screenshots")
            OneUiGroupCard {
                OneUiActionRow(
                    title = "Redaction style",
                    subtitle = when (exportStyle) {
                        RedactionExportStyle.MATCH_LUMAVEIL ->
                            "Static frosted mist synced to session theme."
                        RedactionExportStyle.CLASSIC_BLACK ->
                            "Sharp-corner pure black (#000000) bars."
                    },
                    valueText = exportStyle.displayName,
                    showChevron = false,
                    onClick = { showExportStyleDialog = true }
                )
                OneUiInsetDivider()
                OneUiSwitchRow(
                    title = "Save original copy",
                    subtitle = if (saveOriginal) {
                        "Keep original in DCIM/Screenshots and redacted in Pictures/SafeShot."
                    } else {
                        "Save redacted copy only in Pictures/SafeShot."
                    },
                    checked = saveOriginal,
                    onCheckedChange = { enabled ->
                        saveOriginal = enabled
                        CaptureSettingsStore.setSaveOriginalEnabled(context, enabled)
                    }
                )
                OneUiInsetDivider()
                OneUiSwitchRow(
                    title = "Auto-crop status bar",
                    subtitle = "Trim the top status bar on fullscreen captures; skips shared images.",
                    checked = autoCropStatusBar,
                    onCheckedChange = { enabled ->
                        autoCropStatusBar = enabled
                        CaptureSettingsStore.setAutoCropStatusBar(context, enabled)
                    }
                )
            }

            // Group 1b: Privacy & Quick Share
            val activeKeywordCount = keywords.count { it.enabled }
            OneUiSectionHeader(title = "Privacy & sharing")
            OneUiGroupCard {
                OneUiActionRow(
                    title = "Always-Hide Keywords",
                    subtitle = if (activeKeywordCount == 0) {
                        "No active keywords · Encrypted with Android Keystore."
                    } else {
                        "$activeKeywordCount active · Always masked on-device."
                    },
                    valueText = activeKeywordCount.toString(),
                    showChevron = true,
                    onClick = { showKeywordsDialog = true }
                )
                OneUiInsetDivider()
                OneUiSwitchRow(
                    title = "Share without saving to gallery",
                    subtitle = if (shareOnlyDefault) {
                        "Share exports to app cache only; zero MediaStore gallery writes."
                    } else {
                        "Share saves a redacted copy to Pictures/SafeShot first."
                    },
                    checked = shareOnlyDefault,
                    onCheckedChange = { enabled ->
                        shareOnlyDefault = enabled
                        CaptureSettingsStore.setShareOnlyDefault(context, enabled)
                    }
                )
                OneUiInsetDivider()
                val capsuleSubtitle = when {
                    !hasNotifPermission -> "Notification permission required for Now Bar capsule."
                    Build.VERSION.SDK_INT >= 36 && canPromote ->
                        "Promoted Live Updates active · Auto-clears in 60s."
                    Build.VERSION.SDK_INT >= 36 ->
                        "Notifications granted · Promoted ongoing disabled in system."
                    else -> "Shows 60s countdown notification without opening Editor."
                }
                OneUiSwitchRow(
                    title = "60s Now Bar Quick-Share Capsule",
                    subtitle = capsuleSubtitle,
                    checked = liveCapsuleEnabled && hasNotifPermission,
                    onCheckedChange = { enabled ->
                        if (!enabled) {
                            liveCapsuleEnabled = false
                            CaptureSettingsStore.setLiveCapsuleModeEnabled(context, false)
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !LiveCaptureCapsuleManager.hasPostNotificationsPermission(context)
                        ) {
                            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            hasNotifPermission = true
                            liveCapsuleEnabled = true
                            CaptureSettingsStore.setLiveCapsuleModeEnabled(context, true)
                        }
                    }
                )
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
                            text = "Test 60s Capsule",
                            color = colors.textPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "Posts a sample redacted capsule to Now Bar.",
                            color = colors.textSecondary,
                            fontSize = 13.sp,
                            lineHeight = 17.sp
                        )
                    }
                    FilledTonalButton(
                        enabled = !isTestingCapsule,
                        shape = RoundedCornerShape(percent = 50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.masterPill,
                            contentColor = colors.textPrimary
                        ),
                        onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !LiveCaptureCapsuleManager.hasPostNotificationsPermission(context)
                            ) {
                                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                return@FilledTonalButton
                            }
                            isTestingCapsule = true
                            scope.launch {
                                val appContext = context.applicationContext
                                val posted = withContext(Dispatchers.Default) {
                                    val sample = AnimationSandboxGenerator.buildSampleCapture(
                                        context = appContext,
                                        preferDarkSample = systemDark
                                    )
                                    val sampleBitmap = sample.bitmap ?: return@withContext false
                                    val doc = sample.initialDocument ?: return@withContext false
                                    CaptureSessionStore.update(sample, appContext)
                                    val exported = MediaStoreSafeExporter(appContext).exportToCacheForShare(
                                        original = sampleBitmap,
                                        document = doc,
                                        statusBarHeightPx = sample.statusBarHeightPx,
                                        exportStyle = exportStyle,
                                        isDarkTheme = systemDark
                                    ).getOrNull() ?: return@withContext false
                                    val shown = LiveCaptureCapsuleManager.showCountdownCapsule(
                                        context = appContext,
                                        shareFilePath = exported.file.absolutePath,
                                        shareUri = exported.uri,
                                        maskedCount = doc.items.count { it.isEnabled }
                                    )
                                    if (!shown) {
                                        MediaStoreSafeExporter.deleteShareCacheFile(exported.file)
                                    }
                                    shown
                                }
                                isTestingCapsule = false
                                Toast.makeText(
                                    context,
                                    if (posted) "60s Live Capsule posted" else "Failed to post Live Capsule",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    ) {
                        Text(if (isTestingCapsule) "Posting…" else "Test 60s Capsule", fontSize = 13.sp)
                    }
                }
            }

            // Group 2: LumaVeil transition
            OneUiSectionHeader(title = "LumaVeil transition")
            OneUiGroupCard {
                OneUiSwitchRow(
                    title = "Transition effect",
                    subtitle = "Syncs transition veil, redaction mist, brackets and toolbar.",
                    checked = animEnabled,
                    onCheckedChange = { enabled ->
                        animEnabled = enabled
                        CaptureSettingsStore.setAnimationEnabled(context, enabled)
                    }
                )
                OneUiInsetDivider()
                OneUiSliderRow(
                    title = "Duration",
                    valueLabel = "${animDurationMs.roundToLong()} ms ($secFormatted)",
                    value = animDurationMs,
                    valueRange = 500f..1800f,
                    enabled = animEnabled,
                    onValueChange = { animDurationMs = it },
                    onValueChangeFinished = {
                        CaptureSettingsStore.setAnimationDurationMs(context, animDurationMs.roundToLong())
                    }
                )
                OneUiInsetDivider()
                OneUiActionRow(
                    title = "Theme mode",
                    subtitle = "Light and dark polarity used during the transition.",
                    valueText = animThemeMode.displayName,
                    showChevron = false,
                    enabled = animEnabled,
                    onClick = { showThemeModeDialog = true }
                )
                OneUiInsetDivider()
                OneUiActionRow(
                    title = "Preview transition",
                    subtitle = "Run a $secFormatted sandbox preview in the editor.",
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
                    }
                )
            }

            // Group 3: Triggers & background
            OneUiSectionHeader(title = "Triggers & background")
            OneUiGroupCard {
                OneUiSliderRow(
                    title = "Quick Settings delay",
                    valueLabel = "${tileDelay.roundToLong()} ms",
                    value = tileDelay,
                    valueRange = 200f..750f,
                    onValueChange = { tileDelay = it },
                    onValueChangeFinished = {
                        CaptureSettingsStore.setTileDelayMs(context, tileDelay.roundToLong())
                    }
                )
                OneUiInsetDivider()
                OneUiActionRow(
                    title = "Trigger methods",
                    subtitle = "Side + Volume Up, Quick Settings tile, or System Share.",
                    onClick = { showTriggerGuideDialog = true }
                )
                OneUiInsetDivider()
                OneUiActionRow(
                    title = "Background keep-alive",
                    subtitle = if (batteryExempt) {
                        "Unrestricted · Tap to open App Info"
                    } else {
                        "Optimized · Tap to exempt from battery limits"
                    },
                    subtitleColor = if (batteryExempt) colors.success else colors.warning,
                    onClick = {
                        if (batteryExempt) {
                            onOpenAppDetails()
                        } else {
                            onRequestBatteryUnrestricted()
                        }
                    }
                )
                if (isServiceRunning) {
                    OneUiInsetDivider()
                    OneUiActionRow(
                        title = "Test capture now",
                        subtitle = "Run a 150 ms self-test capture using the active service.",
                        onClick = onSelfTestCapture
                    )
                }
            }

            Spacer(modifier = Modifier.height(72.dp))
        }

        // Solid status bar backing so scrolled cards never bleed behind status icons
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsTopHeight(WindowInsets.statusBars)
                .background(colors.background)
        )

        // Official Nice Shot / One UI collapsing toolbar row: sits right above On pill when expanded,
        // rides up smoothly and pins beneath the status bar when scrolled
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .offset { IntOffset(0, toolbarOffsetPx.roundToInt()) }
                .height(toolbarHeight)
                .background(colors.background.copy(alpha = collapsedTitleAlpha))
                .padding(start = 24.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Safe Shot",
                color = colors.textPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.alpha(collapsedTitleAlpha)
            )
            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = "More options",
                        tint = colors.textPrimary
                    )
                }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                    containerColor = colors.card
                ) {
                    if (isServiceRunning) {
                        DropdownMenuItem(
                            text = { Text("Test capture now", color = colors.textPrimary) },
                            onClick = {
                                showMenu = false
                                onSelfTestCapture()
                            }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("App info & permissions", color = colors.textPrimary) },
                        onClick = {
                            showMenu = false
                            onOpenAppDetails()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Accessibility settings", color = colors.textPrimary) },
                        onClick = {
                            showMenu = false
                            onOpenAccessibilitySettings()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Trigger methods", color = colors.textPrimary) },
                        onClick = {
                            showMenu = false
                            showTriggerGuideDialog = true
                        }
                    )
                }
            }
        }
    }

    if (showExportStyleDialog) {
        OneUiSingleChoiceDialog(
            title = "Redaction style",
            options = RedactionExportStyle.entries,
            selected = exportStyle,
            labelOf = { it.displayName },
            descriptionOf = { style ->
                when (style) {
                    RedactionExportStyle.MATCH_LUMAVEIL ->
                        "Irreversible static frosted mist synced to the session Light/Dark theme."
                    RedactionExportStyle.CLASSIC_BLACK ->
                        "Irreversible sharp-corner pure black (#000000) bars."
                }
            },
            onSelect = { style ->
                exportStyle = style
                CaptureSettingsStore.setRedactionExportStyle(context, style)
            },
            onDismiss = { showExportStyleDialog = false }
        )
    }

    if (showThemeModeDialog) {
        OneUiSingleChoiceDialog(
            title = "Theme mode",
            options = LumaVeilThemeMode.entries,
            selected = animThemeMode,
            labelOf = { it.displayName },
            onSelect = { mode ->
                animThemeMode = mode
                CaptureSettingsStore.setAnimationThemeMode(context, mode)
            },
            onDismiss = { showThemeModeDialog = false }
        )
    }

    if (showTriggerGuideDialog) {
        OneUiBottomDialog(
            title = "Trigger methods",
            dismissText = "Close",
            onDismiss = { showTriggerGuideDialog = false }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TriggerStepItem(
                    title = "1. Side + Volume Up (Recommended)",
                    detail = "Accessibility -> Installed apps -> SafeShot Capture Service -> SafeShot shortcut -> Press Side and Volume up buttons."
                )
                TriggerStepItem(
                    title = "2. Quick Settings Tile",
                    detail = "Pull down Quick Panel -> Edit -> Add SafeShot."
                )
                TriggerStepItem(
                    title = "3. System Share (No Accessibility)",
                    detail = "Take a regular screenshot -> tap Share -> Redact with SafeShot."
                )
            }
        }
    }

    if (showKeywordsDialog) {
        OneUiBottomDialog(
            title = "Always-Hide Keywords",
            dismissText = "Done",
            onDismiss = {
                newKeywordText = ""
                showKeywordsDialog = false
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Any text matching these terms is automatically masked on-device (AES-256-GCM encrypted).",
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = newKeywordText,
                        onValueChange = { newKeywordText = it },
                        placeholder = { Text("Add name, email, or secret…", fontSize = 14.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp)
                    )
                    Button(
                        onClick = {
                            val trimmed = newKeywordText.trim()
                            if (trimmed.isNotEmpty()) {
                                val added = AlwaysHideKeywordStore.add(context, trimmed)
                                keywords = AlwaysHideKeywordStore.getAll(context)
                                if (added != null) {
                                    newKeywordText = ""
                                } else {
                                    Toast.makeText(
                                        context,
                                        "Keyword already active or could not be saved",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        },
                        enabled = newKeywordText.isNotBlank(),
                        shape = RoundedCornerShape(percent = 50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = Color.White
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = "Add keyword"
                        )
                    }
                }

                if (keywords.isEmpty()) {
                    Text(
                        text = "No keywords added yet.",
                        color = colors.textSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        keywords.forEach { item: AlwaysHideKeyword ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = item.term,
                                    color = colors.textPrimary,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f)
                                )
                                Switch(
                                    checked = item.enabled,
                                    onCheckedChange = { enabled ->
                                        keywords = AlwaysHideKeywordStore.setEnabled(
                                            context = context,
                                            id = item.id,
                                            enabled = enabled
                                        )
                                    },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = colors.switchThumb,
                                        checkedTrackColor = colors.accent,
                                        uncheckedThumbColor = colors.switchThumb,
                                        uncheckedTrackColor = colors.switchTrackOff
                                    )
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                IconButton(
                                    onClick = {
                                        keywords = AlwaysHideKeywordStore.remove(context, item.id)
                                    }
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = "Delete ${item.term}",
                                        tint = colors.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showSetupDialog) {
        OneUiBottomDialog(
            title = "Enable SafeShot service",
            dismissText = "Close",
            onDismiss = { showSetupDialog = false }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "For sideloaded APKs on Android 15+, tap Step 1, open the top-right menu (⋮) -> Allow restricted settings, then tap Step 2 to enable SafeShot.",
                    color = colors.textSecondary,
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
                Text(
                    text = "Tip: Also add SafeShot under Settings -> Battery -> Background usage limits -> Never auto sleeping apps.",
                    color = colors.textSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            showSetupDialog = false
                            onOpenAppDetails()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(percent = 50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.masterPill,
                            contentColor = colors.textPrimary
                        )
                    ) {
                        Text("1. App Info", fontSize = 14.sp)
                    }
                    Button(
                        onClick = {
                            showSetupDialog = false
                            onOpenAccessibilitySettings()
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(percent = 50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = Color.White
                        )
                    ) {
                        Text("2. Accessibility", fontSize = 14.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun TriggerStepItem(title: String, detail: String) {
    val colors = LocalOneUiColors.current
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            color = colors.textPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = detail,
            color = colors.textSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp
        )
    }
}
