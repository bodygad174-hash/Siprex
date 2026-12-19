package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.offline.DeviceCapabilitiesSnapshot
import com.example.offline.LoadedLocalModelInfo
import com.example.offline.OfflineDownloadStatus
import com.example.offline.OfflineModelCatalog
import com.example.offline.OfflineModelItemState

data class LocalChatMessage(
    val id: String,
    val isUser: Boolean,
    val text: String
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OfflineAiManagerScreen(
    deviceCaps: DeviceCapabilitiesSnapshot,
    modelStates: Map<String, OfflineModelItemState>,
    nativeEngineAvailable: Boolean,
    loadedModel: LoadedLocalModelInfo? = null,
    isLoadingModel: Boolean = false,
    isGenerating: Boolean = false,
    engineError: String? = null,
    chatMessages: List<LocalChatMessage> = emptyList(),
    onRefreshDeviceCaps: () -> Unit,
    onStartOrResumeDownload: (modelId: String, userConsented: Boolean, allowMetered: Boolean) -> Unit = { _, _, _ -> },
    onPauseDownload: (modelId: String) -> Unit = {},
    onCancelDownload: (modelId: String) -> Unit = {},
    onDeleteModel: (modelId: String) -> Unit = {},
    onLoadModel: (modelId: String, contextLength: Int) -> Unit = { _, _ -> },
    onUnloadModel: () -> Unit = {},
    onSendChatPrompt: (prompt: String, maxTokens: Int) -> Unit = { _, _ -> },
    onStopGeneration: () -> Unit = {},
    onClearChat: () -> Unit = {},
    onSelectLocalMode: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var selectedContextLength by remember {
        mutableIntStateOf(deviceCaps.recommendedContextLength.coerceIn(1024, 4096))
    }
    var selectedMaxTokens by remember { mutableIntStateOf(256) }
    var promptInput by remember { mutableStateOf("") }

    val bundledItem = modelStates[OfflineModelCatalog.BUNDLED_MODEL_ID]
        ?: OfflineModelItemState(
            spec = OfflineModelCatalog.bundledModel,
            status = OfflineDownloadStatus.BUNDLED_READY_TO_EXTRACT,
            isBundledAsset = true
        )

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Native llama.cpp Engine Readiness Banner
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("offline_engine_status_card"),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (nativeEngineAvailable) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                } else {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "الذكاء المحلي المدمج (بدون إنترنت)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f)
                    )
                    Surface(
                        shape = RoundedCornerShape(99.dp),
                        color = if (nativeEngineAvailable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                    ) {
                        Text(
                            text = if (nativeEngineAvailable) "llama.cpp ${OfflineModelCatalog.LLAMA_CPP_TAG}" else "غير متاح",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (nativeEngineAvailable) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onError,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
                Text(
                    text = if (nativeEngineAvailable) {
                        "النموذج مدمج داخل التطبيق مباشرةً — لا حاجة لتحميل أي ملفات خارجية أو استخدام الإنترنت للتشغيل المحلي. تبقى خدمات Gemini و OpenRouter السحابية متاحة عند الاتصال."
                    } else {
                        "المكتبة الأصلية libsiprex_llama.so غير متاحة على هذه المعمارية (يتطلب arm64-v8a). تبقى الخدمات السحابية متاحة عند توفر الإنترنت."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (loadedModel != null) {
                    val measuredText = if (loadedModel.measuredRamDeltaMb > 0L) {
                        "مقاس: ~${loadedModel.measuredRamDeltaMb} MB • متاح: ${loadedModel.availableRamAfterLoadMb} MB"
                    } else {
                        "تقديري: ~${loadedModel.estimatedRamMb} MB"
                    }
                    Text(
                        text = "محمّل حالياً: ${loadedModel.displayName} • ctx=${loadedModel.contextLength} • threads=${loadedModel.threads} • $measuredText",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (!engineError.isNullOrBlank()) {
                    Text(
                        text = engineError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = onSelectLocalMode,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("activate_local_ai_mode_button")
                    ) {
                        Text("تفعيل وضع المحلي فقط")
                    }
                    if (loadedModel != null) {
                        OutlinedButton(
                            onClick = onUnloadModel,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("offline_unload_model_button")
                        ) {
                            Text("تفريغ الذاكرة")
                        }
                    }
                }
            }
        }

        // Device Hardware Inspection & Safe Context/Generation Config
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
                            text = "فحص توافق الجهاز",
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
                    text = "التصنيف: ${deviceCaps.compatibilityTier.labelArabic}",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (deviceCaps.canRunLocalSafely) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                )
                Text(
                    text = "الذاكرة: ${deviceCaps.availableRamMb} / ${deviceCaps.totalRamMb} MB متاحة • التخزين الحر: ${deviceCaps.freeDiskMb} MB",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    text = "المعالج: ${deviceCaps.cpuCores} أنوية (${deviceCaps.primaryAbi.ifBlank { "arm64-v8a" }}) • الحرارة: ${deviceCaps.thermalLevel.labelArabic}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Text(
                    text = "حجم السياق (Context Window):",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1024, 2048, 4096).forEach { ctx ->
                        FilterChip(
                            selected = selectedContextLength == ctx,
                            onClick = { selectedContextLength = ctx },
                            label = { Text("$ctx") },
                            modifier = Modifier.testTag("offline_ctx_${ctx}_chip")
                        )
                    }
                }

                Text(
                    text = "حد التوليد الأقصى (Max Tokens):",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(128, 256, 512, 1024).forEach { maxTok ->
                        FilterChip(
                            selected = selectedMaxTokens == maxTok,
                            onClick = { selectedMaxTokens = maxTok },
                            label = { Text("$maxTok") },
                            modifier = Modifier.testTag("offline_max_tokens_${maxTok}_chip")
                        )
                    }
                }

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

        // Single Bundled Model Card (Zero separate download screen)
        BundledOfflineModelCard(
            item = bundledItem,
            isLoaded = loadedModel?.modelId == bundledItem.spec.id,
            isLoadingModel = isLoadingModel,
            nativeEngineAvailable = nativeEngineAvailable,
            estimatedRamMb = bundledItem.spec.estimateRequiredRamMb(selectedContextLength),
            onLoad = { onLoadModel(bundledItem.spec.id, selectedContextLength) },
            onUnload = onUnloadModel
        )

        // Integrated Local AI Chat Panel
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("offline_chat_card"),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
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
                        Icon(Icons.Rounded.AutoAwesome, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "محادثة مباشرة بدون إنترنت",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    if (chatMessages.isNotEmpty()) {
                        TextButton(onClick = onClearChat, modifier = Modifier.height(48.dp)) {
                            Text("مسح")
                        }
                    }
                }

                if (chatMessages.isEmpty()) {
                    Text(
                        text = if (loadedModel != null) {
                            "النموذج المدمج جاهز — اكتب سؤالاً بالعربية أو الإنجليزية أو البرمجة."
                        } else {
                            "اضغط 'تحميل النموذج المدمج' أعلاه لبدء المحادثة الفورية بدون إنترنت."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        chatMessages.forEach { msg ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = if (msg.isUser) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = (if (msg.isUser) "أنت: " else "Siprex المحلي: ") + msg.text,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (msg.isUser) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(10.dp)
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = promptInput,
                    onValueChange = { promptInput = it },
                    label = { Text("اكتب سؤالك بالعربية أو الإنجليزية أو الكود...") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("offline_chat_input"),
                    maxLines = 4
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (isGenerating) {
                        Button(
                            onClick = onStopGeneration,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("offline_stop_button")
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = "إيقاف التوليد", modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("إيقاف التوليد")
                        }
                    } else {
                        Button(
                            onClick = {
                                val text = promptInput.trim()
                                if (text.isNotEmpty()) {
                                    onSendChatPrompt(text, selectedMaxTokens)
                                    promptInput = ""
                                }
                            },
                            enabled = loadedModel != null && promptInput.isNotBlank(),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("offline_send_button")
                        ) {
                            Icon(
                                Icons.AutoMirrored.Rounded.Send,
                                contentDescription = "إرسال",
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("إرسال محلياً")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BundledOfflineModelCard(
    item: OfflineModelItemState,
    isLoaded: Boolean,
    isLoadingModel: Boolean,
    nativeEngineAvailable: Boolean,
    estimatedRamMb: Long,
    onLoad: () -> Unit,
    onUnload: () -> Unit
) {
    val spec = item.spec
    val sizeMb = spec.expectedSizeBytes / (1024L * 1024L)
    val preparedMb = item.downloadedBytes / (1024L * 1024L)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("offline_bundled_model_card"),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            if (isLoaded) 1.5.dp else 1.dp,
            if (isLoaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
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
                Surface(
                    shape = RoundedCornerShape(99.dp),
                    color = if (isLoaded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer
                ) {
                    Text(
                        text = if (isLoaded) "محمّل ويعمل" else "مدمج في التطبيق",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isLoaded) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            Text(
                text = "الحجم: $sizeMb MB • الترخيص: ${spec.license} • الرام المقدّرة للسياق المختار: ~$estimatedRamMb MB",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = spec.supportedLanguagesSummary,
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                text = "SHA-256: ${spec.sha256.take(16)}... • التراخيص: Qwen3-0.6B (Apache-2.0) • llama.cpp v1.2.0 (MIT) في THIRD_PARTY_NOTICES.txt",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (item.status == OfflineDownloadStatus.EXTRACTING ||
                item.status == OfflineDownloadStatus.VERIFYING
            ) {
                LinearProgressIndicator(
                    progress = { item.progressFraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                )
                Text(
                    text = if (item.status == OfflineDownloadStatus.VERIFYING) {
                        "جارٍ فحص SHA-256 وترويسة GGUF..."
                    } else {
                        "جارٍ تجهيز النموذج المدمج على الجهاز: $preparedMb / $sizeMb MB (${(item.progressFraction * 100).toInt()}%)"
                    },
                    style = MaterialTheme.typography.labelSmall
                )
            }

            if (item.status == OfflineDownloadStatus.READY) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                ) {
                    Row(
                        modifier = Modifier.padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "مهيّأ وموثّق على الجهاز (GGUF v${item.headerInfo?.formatVersion ?: 3}, ${item.headerInfo?.tensorCount ?: 0} tensors)" +
                                if (item.verifiedSha256) " • SHA-256 مُطابق" else "",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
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
                if (isLoaded) {
                    OutlinedButton(
                        onClick = onUnload,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("offline_unload_button_${spec.id}")
                    ) {
                        Text("تفريغ النموذج")
                    }
                } else {
                    Button(
                        onClick = onLoad,
                        enabled = nativeEngineAvailable && !isLoadingModel &&
                            item.status != OfflineDownloadStatus.EXTRACTING &&
                            item.status != OfflineDownloadStatus.VERIFYING,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("offline_load_button_${spec.id}")
                    ) {
                        if (isLoadingModel) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            Text("تحميل النموذج المدمج")
                        }
                    }
                }
            }
        }
    }
}
