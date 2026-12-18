package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.offline.DeviceCapabilitiesSnapshot
import com.example.offline.OfflineDownloadStatus
import com.example.offline.OfflineGgufModelSpec
import com.example.offline.OfflineModelItemState

@Composable
fun OfflineAiManagerScreen(
    deviceCaps: DeviceCapabilitiesSnapshot,
    modelStates: Map<String, OfflineModelItemState>,
    nativeEngineAvailable: Boolean,
    onRefreshDeviceCaps: () -> Unit,
    onStartOrResumeDownload: (modelId: String, userConsented: Boolean, allowMetered: Boolean) -> Unit,
    onPauseDownload: (modelId: String) -> Unit,
    onDeleteModel: (modelId: String) -> Unit,
    modifier: Modifier = Modifier
) {
    var pendingConsentSpec by remember { mutableStateOf<OfflineGgufModelSpec?>(null) }
    var allowCellularInDialog by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Honest Native GGUF Engine Readiness Banner
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("offline_engine_status_card"),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (nativeEngineAvailable) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                }
            ),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "محرك الذكاء المحلي (Offline Programming AI)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = if (nativeEngineAvailable) {
                        "المكتبة الأصلية llama.cpp JNI متاحة — يمكن تشغيل نماذج GGUF محلياً بالكامل بدون إنترنت."
                    } else {
                        "تنبيه شفاف: المكتبة الأصلية (libsiprex_llama.so) غير مدمجة في حزمة البناء الحالية؛ تنزيل وفحص GGUF وSHA-256 والتحليل السكوني تعمل بالكامل، وللتشغيل العصبي الفعلي على الجهاز يجب البناء مع Android NDK."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Device Hardware Inspection Card
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("device_capabilities_card"),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Memory, contentDescription = "مواصفات الجهاز", tint = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "فحص قدرات الجهاز",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    OutlinedButton(
                        onClick = onRefreshDeviceCaps,
                        modifier = Modifier.height(48.dp)
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "إعادة الفحص", modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("تحديث")
                    }
                }

                Text(
                    text = "الذاكرة: ${deviceCaps.availableRamMb} / ${deviceCaps.totalRamMb} MB متاحة • التخزين الحر: ${deviceCaps.freeDiskMb} MB",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "المعالج: ${deviceCaps.cpuCores} أنوية (${deviceCaps.primaryAbi.ifBlank { "arm64-v8a" }}) • الحرارة: ${deviceCaps.thermalLevel.name} • الشبكة: ${if (deviceCaps.isUnmeteredNetwork) "Wi-Fi غير محدود" else if (deviceCaps.isConnected) "بيانات محدودة" else "غير متصل"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "الخيوط المقترحة: ${deviceCaps.recommendedThreads} threads • سياق مقترح: ${deviceCaps.recommendedContextLength} tokens",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                deviceCaps.suitabilityWarning?.let { warning ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            Text(
                                text = warning,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }
            }
        }

        // GGUF Model Cards
        modelStates.values.forEach { item ->
            val isRecommended = deviceCaps.recommendedModelId == item.spec.id
            OfflineModelCard(
                item = item,
                isRecommended = isRecommended,
                onRequestDownload = {
                    allowCellularInDialog = false
                    pendingConsentSpec = item.spec
                },
                onResume = { onStartOrResumeDownload(item.spec.id, true, !deviceCaps.isUnmeteredNetwork) },
                onPause = { onPauseDownload(item.spec.id) },
                onDelete = { onDeleteModel(item.spec.id) }
            )
        }
    }

    pendingConsentSpec?.let { spec ->
        val sizeMb = spec.expectedSizeBytes / (1024L * 1024L)
        AlertDialog(
            onDismissRequest = { pendingConsentSpec = null },
            title = { Text("تأكيد تنزيل النموذج المحلي") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "سيتم تنزيل ${spec.displayName} (${sizeMb} MB) من HuggingFace إلى مجلد التطبيق الخاص.\n" +
                            "الترخيص: ${spec.license} • بصمة SHA-256 ستُفحص تلقائياً بعد الاكتمال."
                    )
                    if (!deviceCaps.isUnmeteredNetwork) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Checkbox(
                                checked = allowCellularInDialog,
                                onCheckedChange = { allowCellularInDialog = it }
                            )
                            Text(
                                text = "أوافق على التنزيل عبر بيانات الجوال (حجم كبير)",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        pendingConsentSpec = null
                        onStartOrResumeDownload(spec.id, true, allowCellularInDialog)
                    },
                    modifier = Modifier.testTag("offline_confirm_consent_button")
                ) {
                    Text("موافق، ابدأ التنزيل")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConsentSpec = null }) {
                    Text("إلغاء")
                }
            },
            modifier = Modifier.testTag("offline_consent_dialog")
        )
    }
}

@Composable
private fun OfflineModelCard(
    item: OfflineModelItemState,
    isRecommended: Boolean,
    onRequestDownload: () -> Unit,
    onResume: () -> Unit,
    onPause: () -> Unit,
    onDelete: () -> Unit
) {
    val spec = item.spec
    val sizeMb = spec.expectedSizeBytes / (1024L * 1024L)
    val downloadedMb = item.downloadedBytes / (1024L * 1024L)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("offline_model_card_${spec.id}"),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            if (isRecommended) 1.5.dp else 1.dp,
            if (isRecommended) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = spec.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                if (isRecommended) {
                    Surface(
                        shape = RoundedCornerShape(99.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = "مُوصى به لجهازك",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Text(
                text = "الحجم: ~$sizeMb MB • الترخيص: ${spec.license} • الرام المطلوبة: ${spec.minRecommendedRamMb} MB+",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = spec.supportedLanguagesSummary,
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = "SHA-256: ${spec.sha256.take(16)}...",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (item.status == OfflineDownloadStatus.DOWNLOADING ||
                item.status == OfflineDownloadStatus.PAUSED ||
                item.status == OfflineDownloadStatus.VERIFYING
            ) {
                LinearProgressIndicator(
                    progress = { item.progressFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                )
                Text(
                    text = "${downloadedMb} / ${sizeMb} MB (${(item.progressFraction * 100).toInt()}%) • ${item.status.name}",
                    style = MaterialTheme.typography.labelSmall
                )
            }

            if (item.status == OfflineDownloadStatus.READY) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                ) {
                    Text(
                        text = "جاهز على الجهاز • ترويسة GGUF صالحة (v${item.headerInfo?.formatVersion ?: 3}, ${item.headerInfo?.tensorCount ?: 0} tensors) • SHA-256 مُطابق",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(8.dp)
                    )
                }
            }

            if (!item.errorMessage.isNullOrBlank()) {
                Text(
                    text = item.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (item.status) {
                    OfflineDownloadStatus.NOT_INSTALLED,
                    OfflineDownloadStatus.FAILED,
                    OfflineDownloadStatus.WIFI_REQUIRED,
                    OfflineDownloadStatus.INSUFFICIENT_STORAGE -> {
                        Button(
                            onClick = onRequestDownload,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("offline_download_button_${spec.id}")
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("تنزيل النموذج")
                        }
                    }
                    OfflineDownloadStatus.DOWNLOADING -> {
                        OutlinedButton(
                            onClick = onPause,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("offline_pause_button_${spec.id}")
                        ) {
                            Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("إيقاف مؤقت")
                        }
                    }
                    OfflineDownloadStatus.PAUSED -> {
                        Button(
                            onClick = onResume,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("offline_resume_button_${spec.id}")
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("استئناف")
                        }
                    }
                    OfflineDownloadStatus.VERIFYING -> {
                        OutlinedButton(
                            onClick = {},
                            enabled = false,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Text("جارٍ فحص SHA-256 و GGUF...")
                        }
                    }
                    OfflineDownloadStatus.READY -> {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }

                if (item.downloadedBytes > 0L || item.status == OfflineDownloadStatus.READY || item.status == OfflineDownloadStatus.PAUSED) {
                    OutlinedButton(
                        onClick = onDelete,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("offline_delete_button_${spec.id}")
                    ) {
                        Icon(Icons.Rounded.Delete, contentDescription = "حذف النموذج", modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("حذف")
                    }
                }
            }
        }
    }
}
