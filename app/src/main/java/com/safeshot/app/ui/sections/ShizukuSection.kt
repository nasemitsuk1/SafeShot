package com.safeshot.app.ui.sections

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.safeshot.app.core.shizuku.ShizukuBridge
import com.safeshot.app.core.shizuku.ShizukuState
import com.safeshot.app.ui.LocalOneUiColors
import com.safeshot.app.ui.OneUiGroupCard
import com.safeshot.app.ui.OneUiSectionHeader
import com.safeshot.app.ui.OneUiTokens

@Composable
fun ShizukuSection() {
    val context = LocalContext.current
    val colors = LocalOneUiColors.current
    val shizukuState by ShizukuBridge.state.collectAsState()

    val (statusTitle, statusSubtitle, statusColor) = when (shizukuState) {
        ShizukuState.READY -> Triple(
            "Shizuku ready",
            "Shared backend for MiniFloat and Bypass Charging.",
            colors.success
        )
        ShizukuState.PERMISSION_REQUIRED -> Triple(
            "Permission required",
            "Shizuku is running · Grant access for SafeShot.",
            colors.warning
        )
        ShizukuState.NOT_RUNNING -> Triple(
            "Service not running",
            "Open Shizuku and start via Wireless Debugging.",
            colors.warning
        )
        ShizukuState.NOT_INSTALLED -> Triple(
            "Not installed",
            "Install Shizuku to unlock MiniFloat and Bypass Charging.",
            colors.textSecondary
        )
    }

    OneUiSectionHeader(title = "Shizuku")
    OneUiGroupCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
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
                    .padding(end = 12.dp)
            ) {
                Text(
                    text = statusTitle,
                    color = colors.textPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 22.sp
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = statusSubtitle,
                    color = statusColor,
                    fontSize = 13.sp,
                    lineHeight = 17.sp
                )
            }

            when (shizukuState) {
                ShizukuState.READY -> {
                    FilledTonalButton(
                        onClick = { ShizukuBridge.refresh(context) },
                        shape = RoundedCornerShape(percent = 50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.masterPill,
                            contentColor = colors.textPrimary
                        )
                    ) {
                        Text("Refresh", fontSize = 13.sp)
                    }
                }
                ShizukuState.PERMISSION_REQUIRED -> {
                    Button(
                        onClick = {
                            if (!ShizukuBridge.requestPermission()) {
                                Toast.makeText(
                                    context,
                                    "Could not request Shizuku permission",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        shape = RoundedCornerShape(percent = 50),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = Color.White
                        )
                    ) {
                        Text("Authorize", fontSize = 13.sp)
                    }
                }
                ShizukuState.NOT_RUNNING -> {
                    FilledTonalButton(
                        onClick = {
                            if (!ShizukuBridge.openShizukuApp(context)) {
                                Toast.makeText(
                                    context,
                                    "Could not open Shizuku app",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        shape = RoundedCornerShape(percent = 50),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.masterPill,
                            contentColor = colors.textPrimary
                        )
                    ) {
                        Text("Open Shizuku", fontSize = 13.sp)
                    }
                }
                ShizukuState.NOT_INSTALLED -> Unit
            }
        }
    }
}
