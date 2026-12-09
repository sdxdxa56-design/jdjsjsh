package app.nasaqdeck.android.ui.screens

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.nasaqdeck.android.alarm.FullScreenAlarmActivity
import app.nasaqdeck.android.alarm.TaskAlarmScheduler
import app.nasaqdeck.android.data.DailyTaskItem
import app.nasaqdeck.android.data.NasaqStorage
import app.nasaqdeck.android.ui.theme.*
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

@Composable
fun TasksAlarmScreen() {
    val context = LocalContext.current
    var tasks by remember { mutableStateOf(NasaqStorage.loadTasks(context)) }
    var titleInput by remember { mutableStateOf("") }
    var notesInput by remember { mutableStateOf("") }

    val calendar = remember {
        Calendar.getInstance().apply { add(Calendar.MINUTE, 5) }
    }
    var selectedYear by remember { mutableIntStateOf(calendar.get(Calendar.YEAR)) }
    var selectedMonth by remember { mutableIntStateOf(calendar.get(Calendar.MONTH)) }
    var selectedDay by remember { mutableIntStateOf(calendar.get(Calendar.DAY_OF_MONTH)) }
    var selectedHour by remember { mutableIntStateOf(calendar.get(Calendar.HOUR_OF_DAY)) }
    var selectedMinute by remember { mutableIntStateOf(calendar.get(Calendar.MINUTE)) }

    val dateFormatter = remember { SimpleDateFormat("yyyy/MM/dd · hh:mm a", Locale("ar")) }

    val selectedMillis = remember(selectedYear, selectedMonth, selectedDay, selectedHour, selectedMinute) {
        Calendar.getInstance().apply {
            set(selectedYear, selectedMonth, selectedDay, selectedHour, selectedMinute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(Modifier.height(6.dp))
            Card(colors = CardDefaults.cardColors(containerColor = NasaqSurface), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Alarm, null, tint = NasaqTeal)
                        Spacer(Modifier.width(8.dp))
                        Text("إضافة مهمة بمنبه رنين المكالمات", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                    Text(
                        "عند حلول اليوم والتاريخ والوقت، يغطي التنبيه الشاشة ويرن بنغمة مكالمات الهاتف متواصلاً حتى تضغط إيقاف.",
                        color = NasaqMuted,
                        fontSize = 12.sp
                    )

                    OutlinedTextField(
                        value = titleInput,
                        onValueChange = { titleInput = it },
                        label = { Text("عنوان المهمة (مثال: سداد الفاتورة / موعد طبيب)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    OutlinedTextField(
                        value = notesInput,
                        onValueChange = { notesInput = it },
                        label = { Text("تفاصيل إضافية تظهر على شاشة الرنين") },
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                DatePickerDialog(
                                    context,
                                    { _, y, m, d ->
                                        selectedYear = y
                                        selectedMonth = m
                                        selectedDay = d
                                    },
                                    selectedYear,
                                    selectedMonth,
                                    selectedDay
                                ).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("$selectedYear/${selectedMonth + 1}/$selectedDay")
                        }

                        OutlinedButton(
                            onClick = {
                                TimePickerDialog(
                                    context,
                                    { _, h, min ->
                                        selectedHour = h
                                        selectedMinute = min
                                    },
                                    selectedHour,
                                    selectedMinute,
                                    false
                                ).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(String.format(Locale.US, "%02d:%02d", selectedHour, selectedMinute))
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val cleanTitle = titleInput.trim().ifBlank { "مهمة يومية مجدولة" }
                                val item = DailyTaskItem(
                                    id = UUID.randomUUID().toString(),
                                    title = cleanTitle,
                                    notes = notesInput.trim(),
                                    triggerAtMillis = selectedMillis,
                                    enabled = true
                                )
                                val updated = listOf(item) + tasks
                                tasks = updated
                                NasaqStorage.saveTasks(context, updated)
                                TaskAlarmScheduler.scheduleTask(context, item)
                                titleInput = ""
                                notesInput = ""
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("جدولة المنبه")
                        }

                        OutlinedButton(
                            onClick = {
                                val testIntent = Intent(context, FullScreenAlarmActivity::class.java).apply {
                                    putExtra("task_title", titleInput.ifBlank { "اختبار منبه المكالمة" })
                                    putExtra("task_notes", notesInput.ifBlank { "تجربة شاشة الرنين المتواصل" })
                                    putExtra("mode", "task_alarm")
                                }
                                context.startActivity(testIntent)
                            }
                        ) {
                            Text("تجربة الرنين")
                        }
                    }
                }
            }
        }

        if (tasks.isEmpty()) {
            item {
                Text(
                    "لا توجد مهام مجدولة بعد. أضف مهمة بالأعلى وحدد التاريخ والوقت.",
                    color = NasaqMuted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(8.dp)
                )
            }
        } else {
            items(tasks, key = { it.id }) { task ->
                Card(colors = CardDefaults.cardColors(containerColor = NasaqSurfaceAlt)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(task.title, fontWeight = FontWeight.Bold, color = Color.White)
                            if (task.notes.isNotBlank()) {
                                Text(task.notes, color = NasaqMuted, fontSize = 12.sp)
                            }
                            Text(
                                dateFormatter.format(Date(task.triggerAtMillis)),
                                color = NasaqGold,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                        IconButton(
                            onClick = {
                                TaskAlarmScheduler.cancelTask(context, task.id)
                                val updated = tasks.filterNot { it.id == task.id }
                                tasks = updated
                                NasaqStorage.saveTasks(context, updated)
                            }
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = "حذف", tint = Color(0xFFF87171))
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(20.dp)) }
    }
}
