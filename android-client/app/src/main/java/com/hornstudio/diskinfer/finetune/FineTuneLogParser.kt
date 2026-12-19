package com.hornstudio.diskinfer.finetune

/** Visual severity of one terminal line. */
enum class FineTuneLogLevel { INFO, SUCCESS, WARN, ERROR }

/**
 * Values scraped from a single training log line.
 *
 * Training binaries differ in wording ("iter 10: loss 2.1" from the original
 * llama.cpp example, epoch/token-budget lines from the qvac fork), so the parser is
 * tolerant and only reports what it actually saw. Nothing is ever synthesised: a
 * missing value stays `null` and the UI keeps the previous one.
 */
data class TrainLogSample(
    val step: Int? = null,
    val totalSteps: Int? = null,
    val loss: Double? = null,
    val learningRate: Double? = null,
    val epoch: Int? = null,
    val epochTotal: Int? = null,
    val savedAdapter: String? = null,
) {
    val hasSignal: Boolean
        get() = step != null || totalSteps != null || loss != null ||
            learningRate != null || epoch != null || epochTotal != null ||
            savedAdapter != null
}

object FineTuneLogParser {

    private val STEP = Regex(
        """(?i)\b(?:iter(?:ation)?|step)\s*[:#=]?\s*(\d{1,9})\b"""
    )

    private val STEP_RANGE = Regex(
        """(?i)\b(?:iter(?:ation)?|step)\s*[:#=]?\s*(\d{1,9})\s*/\s*(\d{1,9})"""
    )

    private val LOSS = Regex(
        """(?i)\bloss\s*[:=]?\s*([-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?)"""
    )

    private val LEARNING_RATE = Regex(
        """(?i)(?:\blr\b|learning[_ ]rate)\s*[:=]?\s*([-+]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][-+]?\d+)?)"""
    )

    private val EPOCH = Regex(
        """(?i)\bepoch\s*[:#=]?\s*(\d{1,6})(?:\s*/\s*(\d{1,6}))?"""
    )

    private val TOTAL_STEPS = Regex(
        """(?i)\b(?:total[_ ]?steps?|num[_ ]?steps?|n_iter|n-iters?)\s*[:=]?\s*(\d{1,9})"""
    )

    private val STEP_PAIR = Regex(
        """(\d{1,9})\s*/\s*(\d{1,9})\s*(?:steps?|iters?|iterations?)"""
    )

    private val SAVED_ADAPTER = Regex(
        """(?i)\b(?:save|saved|saving)\b[^:]*?\b(?:lora\s+)?(?:adapter|checkpoint)\b.*?\b(?:to|in|at)\s+(.+)$"""
    )

    private val ERROR_WORDS = Regex(
        """(?i)\b(error|failed|failure|fatal|abort(?:ed)?|out of memory|oom|not found|no such file|permission denied|cannot|unable to|invalid)\b"""
    )

    private val WARN_WORDS = Regex(
        """(?i)\b(warn(?:ing)?|deprecated|unsupported)\b"""
    )

    private val SUCCESS_WORDS = Regex(
        """(?i)\b(saved|success(?:fully)?|done|finished|completed?)\b"""
    )

    fun parse(line: String): TrainLogSample? {
        if (line.isBlank()) return null
        var step: Int? = null
        var total: Int? = null
        var loss: Double? = null
        var lr: Double? = null
        var epoch: Int? = null
        var epochTotal: Int? = null
        var saved: String? = null

        STEP_RANGE.find(line)?.let { m ->
            val a = m.groupValues.getOrNull(1)?.toIntOrNull()
            val b = m.groupValues.getOrNull(2)?.toIntOrNull()
            if (a != null && b != null && b > 0 && a <= b) {
                step = a
                total = b
            }
        }
        if (step == null) {
            STEP.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { step = it }
        }
        if (total == null) {
            TOTAL_STEPS.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { total = it }
        }
        if (total == null) {
            STEP_PAIR.find(line)?.let { m ->
                val a = m.groupValues.getOrNull(1)?.toIntOrNull()
                val b = m.groupValues.getOrNull(2)?.toIntOrNull()
                if (a != null && b != null && b > 0 && a <= b) {
                    step = step ?: a
                    total = b
                }
            }
        }
        LOSS.find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 }
            ?.let { loss = it }
        LEARNING_RATE.find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 && it <= 1.0 }
            ?.let { lr = it }
        EPOCH.find(line)?.let { m ->
            epoch = m.groupValues.getOrNull(1)?.toIntOrNull()
            epochTotal = m.groupValues.getOrNull(2)?.toIntOrNull()?.takeIf { it > 0 }
        }
        SAVED_ADAPTER.find(line)?.groupValues?.getOrNull(1)?.trim()
            ?.trim('"', '\'', ' ')
            ?.takeIf { it.isNotEmpty() }
            ?.let { saved = it }

        val sample = TrainLogSample(
            step = step,
            totalSteps = total,
            loss = loss,
            learningRate = lr,
            epoch = epoch,
            epochTotal = epochTotal,
            savedAdapter = saved,
        )
        return if (sample.hasSignal) sample else null
    }

    fun levelOf(line: String): FineTuneLogLevel = when {
        ERROR_WORDS.containsMatchIn(line) -> FineTuneLogLevel.ERROR
        WARN_WORDS.containsMatchIn(line) -> FineTuneLogLevel.WARN
        SUCCESS_WORDS.containsMatchIn(line) -> FineTuneLogLevel.SUCCESS
        else -> FineTuneLogLevel.INFO
    }
}
