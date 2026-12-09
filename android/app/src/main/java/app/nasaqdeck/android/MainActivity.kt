@file:OptIn(ExperimentalMaterial3Api::class)

package app.nasaqdeck.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nasaqdeck.android.data.ResumeCheckpoint
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.diagnostics.TempDiagnosticsSheet
import app.nasaqdeck.android.ui.screens.*
import app.nasaqdeck.android.ui.theme.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TempDiagnosticsInspector.log("UI", "MainActivity started")

        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                NasaqDeckTheme {
                    var selectedTab by remember { mutableIntStateOf(0) }
                    var resumeTarget by remember { mutableStateOf<ResumeCheckpoint?>(null) }
                    var showDiagnostics by remember { mutableStateOf(false) }

                    Scaffold(
                        containerColor = NasaqObsidian,
                        topBar = {
                            TopAppBar(
                                title = {
                                    Column {
                                        Text("نَسَق دِك | NasaqDeck", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                                        Text("مساعد الوسائط والمهام والأدوات الذكية", fontSize = 11.sp, color = NasaqMuted)
                                    }
                                },
                                actions = {
                                    TextButton(onClick = { selectedTab = 5 }) {
                                        Icon(Icons.Default.Wifi, null, tint = NasaqTeal, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("الشبكة", color = NasaqTeal, fontSize = 12.sp)
                                    }
                                    if (BuildConfig.TEMP_DIAGNOSTICS_ENABLED) {
                                        TextButton(onClick = { showDiagnostics = true }) {
                                            Icon(Icons.Default.BugReport, null, tint = NasaqGold, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("فاحص مؤقت", color = NasaqGold, fontSize = 12.sp)
                                        }
                                    }
                                },
                                colors = TopAppBarDefaults.topAppBarColors(containerColor = NasaqSurface)
                            )
                        },
                        bottomBar = {
                            NavigationBar(containerColor = NasaqSurface) {
                                val items = listOf(
                                    Triple("الوسائط", Icons.Default.VideoLibrary, 0),
                                    Triple("المهام", Icons.Default.Alarm, 1),
                                    Triple("الماسح", Icons.Default.QrCodeScanner, 2),
                                    Triple("اختصارات", Icons.Default.Bolt, 3),
                                    Triple("الكتب", Icons.Default.MenuBook, 4)
                                )
                                items.forEach { (label, icon, idx) ->
                                    NavigationBarItem(
                                        selected = selectedTab == idx,
                                        onClick = {
                                            selectedTab = idx
                                            TempDiagnosticsInspector.log("NAV", "Switched to tab: $label")
                                        },
                                        icon = { Icon(icon, contentDescription = label) },
                                        label = { Text(label, fontSize = 11.sp, maxLines = 1) },
                                        colors = NavigationBarItemDefaults.colors(
                                            selectedIconColor = NasaqTeal,
                                            selectedTextColor = NasaqTeal,
                                            indicatorColor = NasaqTeal.copy(alpha = 0.16f),
                                            unselectedIconColor = NasaqMuted,
                                            unselectedTextColor = NasaqMuted
                                        )
                                    )
                                }
                            }
                        }
                    ) { innerPadding ->
                        Box(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
                            when (selectedTab) {
                                0 -> MediaGalleryScreen(
                                    initialVideoUri = resumeTarget?.takeIf { it.type == "video" }?.uriString,
                                    initialPositionMs = resumeTarget?.takeIf { it.type == "video" }?.positionMs ?: 0L
                                )
                                1 -> TasksAlarmScreen()
                                2 -> LiveScannerScreen()
                                3 -> ShortcutsAndExitScreen(
                                    onResumeCheckpoint = { cp ->
                                        resumeTarget = cp
                                        selectedTab = when (cp.type) {
                                            "video" -> 0
                                            "pdf" -> 4
                                            else -> 3
                                        }
                                    },
                                    onOpenMikrotikPortal = { selectedTab = 5 }
                                )
                                4 -> PdfVoiceReaderScreen(
                                    initialPdfUri = resumeTarget?.takeIf { it.type == "pdf" }?.uriString,
                                    initialPage = resumeTarget?.takeIf { it.type == "pdf" }?.pageIndex ?: 0
                                )
                                5 -> MikrotikPortalScreen(onBack = { selectedTab = 3 })
                            }
                        }

                        if (showDiagnostics && BuildConfig.TEMP_DIAGNOSTICS_ENABLED) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(top = 48.dp)
                            ) {
                                TempDiagnosticsSheet(onDismiss = { showDiagnostics = false })
                            }
                        }
                    }
                }
            }
        }
    }
}
