package app.nasaqdeck.android.ui.screens

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.http.SslError
import android.net.wifi.WifiManager
import android.os.Build
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun MikrotikPortalScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var boundToWifi by remember { mutableStateOf(false) }
    var detectedGateway by remember { mutableStateOf<String?>(null) }
    var currentUrl by remember { mutableStateOf("http://10.0.0.1/login") }
    var urlInput by remember { mutableStateOf("http://10.0.0.1/login") }
    var cardCodeInput by remember { mutableStateOf("") }
    var loadingProgress by remember { mutableIntStateOf(0) }
    var statusText by remember { mutableStateOf("اضغط «اكتشاف وفتح صفحة الكرت» لربط الاتصال بشبكة Wi-Fi مباشرة وعرض الصفحة دون شاشة بيضاء.") }
    var pendingSslHandler by remember { mutableStateOf<SslErrorHandler?>(null) }
    var sslErrorHost by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun bindProcessWifiAndDetect(): Pair<Boolean, String?> {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        var wifiNet: Network? = null
        var gatewayIp: String? = null

        @Suppress("DEPRECATION")
        val allNetworks = cm.allNetworks
        for (net in allNetworks) {
            val caps = cm.getNetworkCapabilities(net)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                wifiNet = net
                val lp = cm.getLinkProperties(net)
                val gw = lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway
                if (gw is Inet4Address) {
                    gatewayIp = gw.hostAddress
                }
                break
            }
        }

        if (gatewayIp == null) {
            runCatching {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val gwInt = wm.dhcpInfo?.gateway ?: 0
                if (gwInt != 0) {
                    gatewayIp = "${gwInt and 0xff}.${gwInt shr 8 and 0xff}.${gwInt shr 16 and 0xff}.${gwInt shr 24 and 0xff}"
                }
            }
        }

        val ok = if (wifiNet != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cm.bindProcessToNetwork(wifiNet)
            } else {
                @Suppress("DEPRECATION")
                ConnectivityManager.setProcessDefaultNetwork(wifiNet)
            }
        } else {
            false
        }
        return ok to gatewayIp
    }

    fun unbindProcessNetwork() {
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cm.bindProcessToNetwork(null)
            } else {
                @Suppress("DEPRECATION")
                ConnectivityManager.setProcessDefaultNetwork(null)
            }
        }
    }

    fun probeAndLoadPortal() {
        scope.launch {
            statusText = "جاري ربط التطبيق بشبكة الواي فاي وكشف بوابة المايكروتك..."
            val (bound, gw) = bindProcessWifiAndDetect()
            boundToWifi = bound
            detectedGateway = gw

            TempDiagnosticsInspector.log(
                "MIKROTIK_PORTAL",
                "WiFi bind=$bound, gateway=${gw ?: "unknown"}"
            )

            val discoveredUrl = withContext(Dispatchers.IO) {
                runCatching {
                    val conn = (URL("http://connectivitycheck.gstatic.com/generate_204").openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 4500
                        readTimeout = 4500
                        setRequestProperty("Cache-Control", "no-cache")
                    }
                    val code = conn.responseCode
                    val location = conn.getHeaderField("Location")
                    conn.disconnect()
                    if (code in 300..399 && !location.isNullOrBlank()) {
                        location
                    } else if (code == 200) {
                        "http://connectivitycheck.gstatic.com/generate_204"
                    } else {
                        null
                    }
                }.getOrNull()
            }

            val target = discoveredUrl ?: if (!gw.isNullOrBlank()) "http://$gw/login" else "http://10.0.0.1/login"
            currentUrl = target
            urlInput = target
            statusText = if (discoveredUrl != null) {
                "تم اكتشاف بوابة الدخول تلقائياً: $target"
            } else if (gw != null) {
                "تم التوجيه إلى بوابة الراوتر ($gw)"
            } else {
                "تأكد من اتصالك بشبكة الواي فاي أولاً، ثم اضغط إعادة التحميل"
            }
            webViewRef?.apply {
                clearCache(true)
                loadUrl(target)
            }
        }
    }

    LaunchedEffect(Unit) {
        val (bound, gw) = bindProcessWifiAndDetect()
        boundToWifi = bound
        detectedGateway = gw
        if (!gw.isNullOrBlank()) {
            val guess = "http://$gw/login"
            currentUrl = guess
            urlInput = guess
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            unbindProcessNetwork()
            webViewRef?.destroy()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "رجوع", tint = NasaqTeal)
                }
                Column {
                    Text("عارض صفحة تسجيل دخول المايكروتك", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    Text(
                        if (boundToWifi) "متصل ببوابة Wi-Fi مباشرة${detectedGateway?.let { " ($it)" } ?: ""}"
                        else "تجاوز الشاشة البيضاء والروبوت الأخضر لإدخال الكرت",
                        color = if (boundToWifi) Color(0xFF34D399) else NasaqMuted,
                        fontSize = 11.sp
                    )
                }
            }
            Button(
                onClick = { probeAndLoadPortal() },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Icon(Icons.Default.Wifi, null, Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("اكتشاف الصفحة", fontSize = 11.sp)
            }
        }

        // Quick preset hotspot addresses
        val presets = buildList {
            detectedGateway?.let { add("http://$it/login" to "بوابة الشبكة ($it)") }
            add("http://connectivitycheck.gstatic.com/generate_204" to "كشف تلقائي")
            add("http://10.0.0.1/login" to "10.0.0.1")
            add("http://192.168.88.1/login" to "192.168.88.1")
            add("http://192.168.1.1" to "192.168.1.1")
        }.distinctBy { it.first }

        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(presets) { (url, label) ->
                FilterChip(
                    selected = currentUrl == url,
                    onClick = {
                        bindProcessWifiAndDetect()
                        currentUrl = url
                        urlInput = url
                        webViewRef?.apply {
                            clearCache(true)
                            loadUrl(url)
                        }
                    },
                    label = { Text(label, fontSize = 11.sp) }
                )
            }
        }

        // Address bar + Open / External Browser fallback
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = urlInput,
                onValueChange = { urlInput = it },
                singleLine = true,
                placeholder = { Text("http://10.0.0.1/login", fontSize = 12.sp) },
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = {
                    val fixed = if (urlInput.startsWith("http://") || urlInput.startsWith("https://")) {
                        urlInput.trim()
                    } else {
                        "http://${urlInput.trim()}"
                    }
                    bindProcessWifiAndDetect()
                    currentUrl = fixed
                    webViewRef?.loadUrl(fixed)
                }
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "فتح", tint = NasaqTeal)
            }
            IconButton(
                onClick = {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            ) {
                Icon(Icons.Default.OpenInBrowser, contentDescription = "فتح بالمتصفح", tint = NasaqGold)
            }
        }

        // Voucher card helper bar (paste / auto-fill directly into MikroTik input)
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = cardCodeInput,
                onValueChange = { cardCodeInput = it },
                label = { Text("رقم الكرت (اختياري للتعبئة السريعة)", fontSize = 11.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                enabled = cardCodeInput.isNotBlank(),
                onClick = {
                    val safeJson = JSONObject.quote(cardCodeInput.trim())
                    val js = """
                        (function(){
                          var code = $safeJson;
                          var inputs = document.querySelectorAll('input[type="text"], input[name="username"], input[name="user"], input[name="voucher"], input:not([type])');
                          if (inputs.length > 0) {
                            inputs[0].value = code;
                            inputs[0].dispatchEvent(new Event('input', {bubbles:true}));
                            inputs[0].focus();
                            return 'FILLED';
                          }
                          return 'NO_INPUT';
                        })();
                    """.trimIndent()
                    webViewRef?.evaluateJavascript(js) { res ->
                        statusText = if (res?.contains("FILLED") == true) {
                            "تم وضع رقم الكرت في خانة تسجيل الدخول ✓"
                        } else {
                            "انسخ الكرت وألصقه داخل الخانة بالصفحة أدناه."
                        }
                    }
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text("تعبئة الكرت", fontSize = 11.sp)
            }
        }

        if (loadingProgress in 1..99) {
            LinearProgressIndicator(
                progress = { loadingProgress / 100f },
                modifier = Modifier.fillMaxWidth()
            )
        }

        Text(statusText, color = NasaqGold, fontSize = 11.sp)

        if (pendingSslHandler != null) {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF2B1F0A))) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "شهادة أمان محلية في راوتر الشبكة (${sslErrorHost ?: ""})",
                        color = NasaqGold,
                        fontSize = 11.sp,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            pendingSslHandler?.proceed()
                            pendingSslHandler = null
                            sslErrorHost = null
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("فتح صفحة الشبكة", fontSize = 11.sp)
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(Color.White)
                .border(1.dp, NasaqTeal.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
        ) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            databaseEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            builtInZoomControls = true
                            displayZoomControls = false
                            cacheMode = WebSettings.LOAD_NO_CACHE
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                            userAgentString = userAgentString.replace("; wv", "")
                        }
                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadingProgress = newProgress
                            }
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                return false
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                loadingProgress = 100
                                if (!url.isNullOrBlank()) {
                                    currentUrl = url
                                    urlInput = url
                                }
                            }

                            override fun onReceivedError(
                                view: WebView?,
                                request: WebResourceRequest?,
                                error: WebResourceError?
                            ) {
                                if (request?.isForMainFrame == true) {
                                    val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                        error?.description?.toString() ?: "تعذر تحميل صفحة الشبكة"
                                    } else {
                                        "تعذر تحميل صفحة الشبكة"
                                    }
                                    statusText = "تعذر التحميل ($desc) — جرّب «اكتشاف الصفحة» أو عنوان 10.0.0.1"
                                    TempDiagnosticsInspector.logWarn("MIKROTIK_WEB", "Main frame error: $desc ($currentUrl)")
                                }
                            }

                            override fun onReceivedSslError(
                                view: WebView?,
                                handler: SslErrorHandler?,
                                error: SslError?
                            ) {
                                pendingSslHandler = handler
                                sslErrorHost = error?.url
                                statusText = "صفحة الشبكة تستخدم شهادة محلية — اضغط «فتح صفحة الشبكة» بالأعلى."
                            }
                        }
                        webViewRef = this
                        loadUrl(currentUrl)
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}
