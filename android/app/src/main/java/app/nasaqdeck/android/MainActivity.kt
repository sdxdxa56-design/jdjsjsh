@file:OptIn(ExperimentalMaterial3Api::class)

package app.nasaqdeck.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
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
                    val lifecycleOwner = LocalLifecycleOwner.current
                    val flavorModule = BuildConfig.DEFAULT_MODULE
                    val isAdminFlavor = flavorModule == "admin"
                    val isStandaloneFlavor = flavorModule != "all"

                    var selectedTab by remember(requestedModuleState) {
                        mutableIntStateOf(
                            mapModuleKeyToTab(requestedModuleState ?: flavorModule)
                        )
                    }
                    var allPermsGranted by remember {
                        mutableStateOf(
                            isAdminFlavor || PermissionsGateHelper.canEnterApp(context)
                        )
                    }
                    var resumeTarget by remember { mutableStateOf<ResumeCheckpoint?>(null) }
                    var showDiagnostics by remember { mutableStateOf(false) }
                    var showDeveloperAbout by remember { mutableStateOf(false) }
                    var forceUpdateConfig by remember { mutableStateOf<ForceUpdateConfig?>(null) }

                    var lastForceCheckMs by remember { mutableLongStateOf(0L) }

                    // Re-check permissions & force update on resume + listen for instant FCM refresh broadcasts
                    DisposableEffect(lifecycleOwner, isAdminFlavor) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (!isAdminFlavor && event == Lifecycle.Event.ON_RESUME) {
                                allPermsGranted = PermissionsGateHelper.canEnterApp(context)
                                val now = System.currentTimeMillis()
                                if (now - lastForceCheckMs > 20_000L) {
                                    lastForceCheckMs = now
                                    ForceUpdateManager.checkForceUpdate(context, forceFresh = true) { cfg ->
                                        forceUpdateConfig = if (cfg.required) cfg else null
                                    }
                                }
                            }
                        }
                        lifecycleOwner.lifecycle.addObserver(observer)

                        val receiver = if (!isAdminFlavor) {
                            object : BroadcastReceiver() {
                                override fun onReceive(ctx: Context?, intent: Intent?) {
                                    ForceUpdateManager.checkForceUpdate(context, forceFresh = true) { cfg ->
                                        if (cfg.required) {
                                            forceUpdateConfig = cfg
                                        }
                                    }
                                }
                            }.also { r ->
                                runCatching {
                                    ContextCompat.registerReceiver(
                                        context,
                                        r,
                                        IntentFilter(ForceUpdateManager.ACTION_FORCE_UPDATE_REFRESH),
                                        ContextCompat.RECEIVER_NOT_EXPORTED
                                    )
                                }
                            }
                        } else null

                        onDispose {
                            lifecycleOwner.lifecycle.removeObserver(observer)
                            receiver?.let { r -> runCatching { context.unregisterReceiver(r) } }
                        }
                    }

                    LaunchedEffect(Unit) {
                        if (!isAdminFlavor) {
                            lastForceCheckMs = System.currentTimeMillis()
                            NasaqFirebaseMessagingService.subscribeAllUsersTopic(context)
                            ForceUpdateManager.checkForceUpdate(context, forceFresh = true) { cfg ->
                                if (cfg.required) {
                                    forceUpdateConfig = cfg
                                }
                            }
                        }
                    }

                    if (!isAdminFlavor && !allPermsGranted) {
                        PermissionsGateScreen(
                            onAllPermissionsVerified = {
                                allPermsGranted = PermissionsGateHelper.canEnterApp(context)
                                if (allPermsGranted) {
                                    NasaqFirebaseMessagingService.subscribeAllUsersTopic(context)
                                }
                            }
                        )
                    } else {
                        Scaffold(
                            containerColor = NasaqObsidian,
                            topBar = {
                                if (selectedTab != 10 && selectedTab != 11 && selectedTab != 12 && selectedTab != 13 && selectedTab != 14) {
                                TopAppBar(
                                    title = {
                                        Column {
                                            Text(
                                                when (flavorModule) {
                                                    "admin" -> "إدارة نَسَق دِك | NasaqAdmin"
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
                                                when {
                                                    isAdminFlavor -> "تطبيق المطور المستقل (الإشعارات والتحديث الإجباري)"
                                                    isStandaloneFlavor -> "أداة مستقلة من منظومة نَسَق دِك"
                                                    BuildConfig.IS_PRO_EDITION -> "مساعد الوسائط والمهام والذكاء العائم Pro"
                                                    else -> "مساعد الوسائط والمهام والأدوات الذكية"
                                                },
                                                fontSize = 11.sp,
                                                color = NasaqMuted
                                            )
                                        }
                                    },
                                    actions = {
                                        if (!isStandaloneFlavor) {
                                            if (BuildConfig.IS_PRO_EDITION) {
                                                TextButton(
                                                    onClick = { selectedTab = 10 },
                                                    contentPadding = PaddingValues(horizontal = 5.dp)
                                                ) {
                                                    Icon(Icons.Default.Language, null, tint = Color(0xFF38BDF8), modifier = Modifier.size(16.dp))
                                                    Spacer(Modifier.width(2.dp))
                                                    Text("المتصفح", color = Color(0xFF38BDF8), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                                }
                                                TextButton(
                                                    onClick = { selectedTab = 9 },
                                                    contentPadding = PaddingValues(horizontal = 5.dp)
                                                ) {
                                                    Icon(Icons.Default.AutoAwesome, null, tint = NasaqGold, modifier = Modifier.size(16.dp))
                                                    Spacer(Modifier.width(2.dp))
                                                    Text("الذكي", color = NasaqGold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                                }
                                            }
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
                                        if (!isAdminFlavor) {
                                            IconButton(onClick = { selectedTab = 12 }) {
                                                Icon(
                                                    Icons.Default.AccountCircle,
                                                    contentDescription = "الحساب والمزامنة",
                                                    tint = NasaqGold,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                            IconButton(onClick = { showDeveloperAbout = true }) {
                                                Icon(
                                                    Icons.Default.SupportAgent,
                                                    contentDescription = "المطور",
                                                    tint = NasaqTeal,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            }
                                        }
                                        if (BuildConfig.TEMP_DIAGNOSTICS_ENABLED) {
                                            IconButton(onClick = { showDiagnostics = true }) {
                                                Icon(Icons.Default.BugReport, contentDescription = "فحص", tint = NasaqGold, modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    },
                                    colors = TopAppBarDefaults.topAppBarColors(containerColor = NasaqSurface)
                                )
                                }
                            },
                            bottomBar = {
                                if (!isStandaloneFlavor && selectedTab != 10 && selectedTab != 11 && selectedTab != 12 && selectedTab != 13 && selectedTab != 14) {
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
                                        onOpenStandaloneModules = { selectedTab = 6 },
                                        onOpenProAi = { selectedTab = 9 },
                                        onOpenNetworkMode = { selectedTab = 11 },
                                        onOpenAccountSync = { selectedTab = 12 },
                                        onOpenSourceStudy = { selectedTab = 13 },
                                        onOpenVoiceMemo = { selectedTab = 14 }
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
                                    8 -> if (isAdminFlavor) AdminControlScreen() else MediaGalleryScreen()
                                    9 -> if (BuildConfig.IS_PRO_EDITION) {
                                        ProAiAssistantScreen(onOpenAiBrowser = { selectedTab = 10 })
                                    } else MediaGalleryScreen()
                                    10 -> if (BuildConfig.IS_PRO_EDITION) ProAiBrowserScreen(
                                        onCloseBrowser = { selectedTab = 9 },
                                        onOpenSourceStudy = { selectedTab = 13 }
                                    ) else MediaGalleryScreen()
                                    11 -> NetworkModeScreen(onBack = { selectedTab = 3 })
                                    12 -> AccountSyncScreen(onBack = { selectedTab = 3 })
                                    13 -> SourceStudyScreen(onBack = { selectedTab = 3 })
                                    14 -> VoiceMemoScreen(onBack = { selectedTab = 3 })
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

                    if (showDeveloperAbout && !isAdminFlavor) {
                        DeveloperAboutDialog(onDismiss = { showDeveloperAbout = false })
                    }

                    if (!isAdminFlavor) {
                        forceUpdateConfig?.takeIf { it.required }?.let { cfg ->
                            ForceUpdateBlockerDialog(config = cfg)
                        }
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
        "admin" -> 8
        "pro_ai" -> 9
        "pro_browser" -> 10
        "network_mode" -> 11
        "account_sync" -> 12
        "source_study" -> 13
        "voice_memo" -> 14
        else -> 0
    }
}
