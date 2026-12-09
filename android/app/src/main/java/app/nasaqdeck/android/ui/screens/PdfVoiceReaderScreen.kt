package app.nasaqdeck.android.ui.screens

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.speech.tts.TextToSpeech
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.data.ResumeCheckpoint
import app.nasaqdeck.android.diagnostics.TempDiagnosticsInspector
import app.nasaqdeck.android.ui.theme.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun PdfVoiceReaderScreen(initialPdfUri: String? = null, initialPage: Int = 0) {
    val context = LocalContext.current
    var pdfUri by remember { mutableStateOf(initialPdfUri?.let { Uri.parse(it) }) }
    var currentPage by remember { mutableIntStateOf(initialPage) }
    var pageCount by remember { mutableIntStateOf(0) }
    var pageBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var pageText by remember { mutableStateOf("") }
    var speechRate by remember { mutableFloatStateOf(1.0f) }
    var isSpeaking by remember { mutableStateOf(false) }
    var ttsReady by remember { mutableStateOf(false) }

    val tts = remember {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                engine?.language = Locale("ar")
            }
        }
        engine
    }

    DisposableEffect(Unit) {
        onDispose {
            tts.stop()
            tts.shutdown()
        }
    }

    val pdfPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            pdfUri = uri
            currentPage = NasaqStorage.loadPdfPage(context, uri.toString())
        }
    }

    LaunchedEffect(pdfUri, currentPage) {
        val uri = pdfUri ?: return@LaunchedEffect
        withContext(Dispatchers.IO) {
            runCatching {
                val pfd: ParcelFileDescriptor? = context.contentResolver.openFileDescriptor(uri, "r")
                pfd?.use { descriptor ->
                    PdfRenderer(descriptor).use { renderer ->
                        pageCount = renderer.pageCount
                        val safePage = currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                        renderer.openPage(safePage).use { page ->
                            val bmp = Bitmap.createBitmap(page.width * 2, page.height * 2, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            pageBitmap = bmp
                        }
                    }
                }

                context.contentResolver.openInputStream(uri)?.use { stream ->
                    PDDocument.load(stream).use { doc ->
                        val stripper = PDFTextStripper().apply {
                            startPage = currentPage + 1
                            endPage = currentPage + 1
                        }
                        pageText = stripper.getText(doc).trim()
                    }
                }

                NasaqStorage.savePdfPage(context, uri.toString(), currentPage)
                NasaqStorage.saveCheckpoint(
                    context,
                    ResumeCheckpoint("pdf", uri.lastPathSegment ?: "كتاب PDF", uri.toString(), 0L, currentPage)
                )
            }.onFailure { err ->
                TempDiagnosticsInspector.logError("PDF_READER", "Error rendering/extracting PDF", err)
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("قارئ كتب PDF بدون إنترنت", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("يرفع الكتاب محلياً ويقرأه بصوت واضح (TTS)", color = NasaqMuted, fontSize = 12.sp)
                }
                Button(onClick = { pdfPicker.launch(arrayOf("application/pdf")) }) {
                    Icon(Icons.Default.MenuBook, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("رفع PDF")
                }
            }
        }

        if (pdfUri == null) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface)) {
                    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Default.MenuBook, null, tint = NasaqGold, modifier = Modifier.size(44.dp))
                        Spacer(Modifier.height(10.dp))
                        Text("اختر أي كتاب PDF من جهازك لقراءته صوتياً بدون إنترنت.", color = NasaqMuted)
                    }
                }
            }
        } else {
            item {
                pageBitmap?.let { bmp ->
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "صفحة PDF",
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 240.dp, max = 380.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White)
                    )
                }
            }

            item {
                Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface)) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(
                                enabled = currentPage > 0,
                                onClick = { currentPage-- }
                            ) { Icon(Icons.Default.SkipPrevious, "الصفحة السابقة") }

                            Text(
                                "صفحة ${currentPage + 1} من ${pageCount.coerceAtLeast(1)}",
                                fontWeight = FontWeight.Bold
                            )

                            IconButton(
                                enabled = currentPage + 1 < pageCount,
                                onClick = { currentPage++ }
                            ) { Icon(Icons.Default.SkipNext, "الصفحة التالية") }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = ttsReady && pageText.isNotBlank(),
                                onClick = {
                                    val hasArabic = pageText.any { it in '\u0600'..'\u06FF' }
                                    tts.language = if (hasArabic) Locale("ar") else Locale.US
                                    tts.setSpeechRate(speechRate)
                                    tts.speak(pageText.take(3800), TextToSpeech.QUEUE_FLUSH, null, "pdf_page_$currentPage")
                                    isSpeaking = true
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.VolumeUp, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("قراءة الصفحة صوتياً")
                            }

                            OutlinedButton(
                                onClick = {
                                    tts.stop()
                                    isSpeaking = false
                                }
                            ) {
                                Icon(Icons.Default.Stop, null, Modifier.size(18.dp))
                                Text("إيقاف")
                            }
                        }

                        Text("سرعة القراءة: ${String.format(Locale.US, "%.2fx", speechRate)}", fontSize = 12.sp, color = NasaqMuted)
                        Slider(
                            value = speechRate,
                            onValueChange = { speechRate = it },
                            valueRange = 0.65f..1.75f
                        )
                    }
                }
            }
        }
    }
}
