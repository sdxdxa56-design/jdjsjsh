@file:OptIn(ExperimentalMaterial3Api::class)

package app.nasaqdeck.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import app.nasaqdeck.android.data.ResumeCheckpoint
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.diagnostics.TempDiagnosticsSheet
import app.nasaqdeck.android.firebase.ForceUpdateConfig
import app.nasaqdeck.android.firebase.ForceUpdateManager
import app.nasaqdeck.android.firebase.NasaqFirebaseMessagingService
import app.nasaqdeck.android.ui.components.DeveloperAboutDialog
import app.nasaqdeck.android.ui.components.ForceUpdateBlockerDialog
import app.nasaqdeck.android.ui.screens.*
import app.nasaqdeck.android.ui.theme.*

class MainActivity : ComponentActivity() {
    private var requestedModuleState by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedModuleState = intent?.getStringExtra("open_module")
        TempDiagnosticsInspector.log(
            "UI",
            "MainActivity started (flavor=${BuildConfig.DEFAULT_MODULE}, extra=${requestedModuleState ?: "none"})"
        )

        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                NasaqDeckTheme {
                    val context = LocalContext.current
                    val flavorModule = BuildConfig.DEFAULT_MODULE
                    val isStandaloneFlavor = flavorModule != "all"

                    var selectedTab by remember(requestedModuleState) {
                        mutableIntStateOf(
                            mapModuleKeyToTab(requestedModuleState ?: flavorModule)
                        )
                    }
                    var resumeTarget by remember { mutableStateOf<ResumeCheckpoint?>(null) }
                    var showDiagnostics by remember { mutableStateOf(false) }
                    var showDeveloperAbout by remember { mutableStateOf(false) }
                    var forceUpdateConfig by remember { mutableStateOf<ForceUpdateConfig?>(null) }

                    val notifPermLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) { granted ->
                        if (granted) {
                            NasaqFirebaseMessagingService.subscribeAllUsersTopic(context)
                        }
                    }

                    LaunchedEffect(Unit) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val hasNotif = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.POST_NOTIFICATIONS
                            ) == PackageManager.PERMISSION_GRANTED
                            if (!hasNotif) {
                                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                        ForceUpdateManager.checkForceUpdate(context) { cfg ->
                            if (cfg.required) {
                                forceUpdateConfig = cfg
                            }
                        }
                    }

                    Scaffold(
                        containerColor = NasaqObsidian,
                        topBar = {
                            TopAppBar(
                                title = {
                                    Column {
                                        Text(
                                            when (flavorModule) {
                                                "timer" -> "مؤقت نَسَق العائم"
                                                "pdf" -> "قارئ نَسَق العربي"
                                                "scanner" -> "ماسح نَسَق المباشر"
                                                "tasks" -> "منبه مهام نَسَق"
                                                "mikrotik" -> "عارض مايكروتك نَسَق"
                                                else -> "نَسَق دِك | NasaqDeck"
                                            },
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 17.sp
                                        )
                                        Text(
                                            if (isStandaloneFlavor) "أداة مستقلة من منظومة نَسَق دِك"
                                            else "مساعد الوسائط والمهام والأدوات الذكية",
                                            fontSize = 11.sp,
                                            color = NasaqMuted
                                        )
                                    }
                                },
                                actions = {
                                    if (!isStandaloneFlavor) {
                                        TextButton(
                                            onClick = { selectedTab = 5 },
                                            contentPadding = PaddingValues(horizontal = 6.dp)
                                        ) {
                                            Icon(Icons.Default.Wifi, null, tint = NasaqTeal, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("الشبكة", color = NasaqTeal, fontSize = 11.sp)
                                        }
                                        TextButton(
                                            onClick = { selectedTab = 6 },
                                            contentPadding = PaddingValues(horizontal = 6.dp)
                                        ) {
                                            Icon(Icons.Default.Apps, null, tint = NasaqGold, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(3.dp))
                                            Text("تطبيقات", color = NasaqGold, fontSize = 11.sp)
                                        }
                                    }
                                    IconButton(onClick = { showDeveloperAbout = true }) {
                                        Icon(
                                            Icons.Default.SupportAgent,
                                            contentDescription = "المطور",
                                            tint = NasaqTeal,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    if (BuildConfig.TEMP_DIAGNOSTICS_ENABLED) {
                                        IconButton(onClick = { showDiagnostics = true }) {
                                            Icon(Icons.Default.BugReport, contentDescription = "فحص", tint = NasaqGold, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                },
                                colors = TopAppBarDefaults.topAppBarColors(containerColor = NasaqSurface)
                            )
                        },
                        bottomBar = {
                            if (!isStandaloneFlavor) {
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
                                    onOpenMikrotikPortal = { selectedTab = 5 },
                                    onOpenStandaloneModules = { selectedTab = 6 }
                                )
                                4 -> PdfVoiceReaderScreen(
                                    initialPdfUri = resumeTarget?.takeIf { it.type == "pdf" }?.uriString,
                                    initialPage = resumeTarget?.takeIf { it.type == "pdf" }?.pageIndex ?: 0
                                )
                                5 -> MikrotikPortalScreen(
                                    onBack = { if (!isStandaloneFlavor) selectedTab = 3 }
                                )
                                6 -> StandaloneModulesScreen(
                                    onBack = { selectedTab = 3 },
                                    onOpenModuleDirectly = { modKey ->
                                        selectedTab = mapModuleKeyToTab(modKey)
                                    }
                                )
                                7 -> StandaloneTimerScreen()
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

                    if (showDeveloperAbout) {
                        DeveloperAboutDialog(onDismiss = { showDeveloperAbout = false })
                    }

                    forceUpdateConfig?.takeIf { it.required }?.let { cfg ->
                        ForceUpdateBlockerDialog(config = cfg)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra("open_module")?.let { requestedModuleState = it }
    }
}

private fun mapModuleKeyToTab(key: String): Int {
    return when (key) {
        "media" -> 0
        "tasks" -> 1
        "scanner" -> 2
        "shortcuts" -> 3
        "pdf" -> 4
        "mikrotik" -> 5
        "standalone" -> 6
        "timer" -> 7
        else -> 0
    }
}
