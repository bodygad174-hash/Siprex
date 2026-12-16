package com.example.ai

import kotlin.math.ceil

data class PipelineTimingSample(
    val screenshotCapturedAtMs: Long = 0L,
    val questionDetectedAtMs: Long = 0L,
    val extractedAtMs: Long = 0L,
    val aiRequestStartedAtMs: Long = 0L,
    val aiResponseReceivedAtMs: Long = 0L,
    val verificationCompletedAtMs: Long = 0L,
    val solutionDisplayedAtMs: Long = 0L,
    val wrongAnswerDetectedAtMs: Long = 0L,
    val monitoringResumedAtMs: Long = 0L,
    val totalDurationMs: Long = 0L,
    val modelUsed: String = "",
    val usedFallback: Boolean = false
)

data class MetricsSnapshot(
    val sampleCount: Int,
    val averageMs: Double,
    val medianMs: Long,
    val p95Ms: Long,
    val modelUsage: Map<String, Int>,
    val fallbackCount: Int,
    val extractionFailures: Int,
    val verificationFailures: Int,
    val duplicateSkips: Int
)

/**
 * جامع قياسات أداء خفيف وآمن على الخصوصية (لا يسجل نص السؤال أو محتوى الشاشة إطلاقاً).
 */
class PipelineMetrics(
    private val maxSamples: Int = 200
) {
    private val lock = Any()
    private val durations = ArrayDeque<Long>()
    private val modelUsage = mutableMapOf<String, Int>()
    private var fallbackCount = 0
    private var extractionFailures = 0
    private var verificationFailures = 0
    private var duplicateSkips = 0
    private var lastSample: PipelineTimingSample? = null

    fun recordSample(sample: PipelineTimingSample) {
        synchronized(lock) {
            lastSample = sample
            if (sample.totalDurationMs >= 0L) {
                if (durations.size >= maxSamples) {
                    durations.removeFirst()
                }
                durations.addLast(sample.totalDurationMs)
            }
            if (sample.modelUsed.isNotBlank()) {
                modelUsage[sample.modelUsed] = (modelUsage[sample.modelUsed] ?: 0) + 1
            }
            if (sample.usedFallback) {
                fallbackCount++
            }
        }
    }

    fun recordExtractionFailure() {
        synchronized(lock) { extractionFailures++ }
    }

    fun recordVerificationFailure() {
        synchronized(lock) { verificationFailures++ }
    }

    fun recordDuplicateSkip() {
        synchronized(lock) { duplicateSkips++ }
    }

    fun snapshot(): MetricsSnapshot = synchronized(lock) {
        if (durations.isEmpty()) {
            return MetricsSnapshot(
                sampleCount = 0,
                averageMs = 0.0,
                medianMs = 0L,
                p95Ms = 0L,
                modelUsage = modelUsage.toMap(),
                fallbackCount = fallbackCount,
                extractionFailures = extractionFailures,
                verificationFailures = verificationFailures,
                duplicateSkips = duplicateSkips
            )
        }
        val sorted = durations.sorted()
        val avg = sorted.average()
        val median = if (sorted.size % 2 == 1) {
            sorted[sorted.size / 2]
        } else {
            (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2L
        }
        val p95Index = (ceil(sorted.size * 0.95).toInt() - 1).coerceIn(0, sorted.lastIndex)
        MetricsSnapshot(
            sampleCount = sorted.size,
            averageMs = avg,
            medianMs = median,
            p95Ms = sorted[p95Index],
            modelUsage = modelUsage.toMap(),
            fallbackCount = fallbackCount,
            extractionFailures = extractionFailures,
            verificationFailures = verificationFailures,
            duplicateSkips = duplicateSkips
        )
    }

    fun formatCompactSummary(): String {
        val s = snapshot()
        return "n=${s.sampleCount} avg=${s.averageMs.toLong()}ms p50=${s.medianMs}ms p95=${s.p95Ms}ms " +
            "fb=${s.fallbackCount} dup=${s.duplicateSkips} extErr=${s.extractionFailures} verErr=${s.verificationFailures}"
    }

    fun reset() {
        synchronized(lock) {
            durations.clear()
            modelUsage.clear()
            fallbackCount = 0
            extractionFailures = 0
            verificationFailures = 0
            duplicateSkips = 0
            lastSample = null
        }
    }
}
