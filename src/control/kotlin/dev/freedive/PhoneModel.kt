package dev.freedive

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.common.StreamingCallback
import com.google.mlkit.genai.prompt.Candidate
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerationConfig
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import java.lang.reflect.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.thread

// One Gemini Nano variant: release stage and preference, as ML Kit names them.
internal class PhoneVariant(val label: String, private val release: Int, private val pref: Int) {
    fun config(): GenerationConfig = generationConfig {
        modelConfig = modelConfig {
            releaseStage = release
            preference = pref
        }
    }
}

// Tried in this order. The first AVAILABLE one is used for inference.
internal val PHONE_VARIANTS = listOf(
    PhoneVariant("STABLE/FULL", ModelReleaseStage.STABLE, ModelPreference.FULL),
    PhoneVariant("PREVIEW/FULL", ModelReleaseStage.PREVIEW, ModelPreference.FULL),
    PhoneVariant("PREVIEW/FAST", ModelReleaseStage.PREVIEW, ModelPreference.FAST),
    PhoneVariant("STABLE/FAST", ModelReleaseStage.STABLE, ModelPreference.FAST),
)

internal object PhoneChoice {
    @Volatile var variant: PhoneVariant? = null
    @Volatile var baseModel: String? = null
}

internal fun phoneVariant(): PhoneVariant = PhoneChoice.variant ?: PHONE_VARIANTS.first()

internal fun phoneClient(): GenerativeModel = Generation.getClient(phoneVariant().config())

internal const val PHONE_SETUP_MS = 20_000L
internal const val PHONE_PROBE_MS = 5_000L

// Diagnostics for testing Gemini Nano on a real phone. Shows a Toast and copies the text.
internal object PhoneReport {
    private val main by lazy { Handler(Looper.getMainLooper()) }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    fun context(): Context? = ControlService.connected?.applicationContext ?: try {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Context
    } catch (_: Exception) {
        null
    }

    fun show(text: String, copy: String? = null) {
        val context = context() ?: return
        main.post {
            try {
                if (copy != null) {
                    context.getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("Freedive Gemini Nano", copy))
                }
                Toast.makeText(context, text, Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
            }
        }
    }

    @Suppress("DEPRECATION")
    fun header(): String = buildString {
        append("Freedive ").append(BuildConfig.VERSION_NAME).append(" - diagnosi Gemini Nano\n")
        append("Telefono: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" (").append(Build.DEVICE).append(")\n")
        append("Android: ").append(Build.VERSION.RELEASE).append(" SDK ").append(Build.VERSION.SDK_INT)
            .append(" build ").append(Build.ID).append(' ').append(Build.VERSION.INCREMENTAL).append('\n')
        val context = context()
        for (pkg in listOf("com.google.android.aicore", "com.google.android.as")) {
            append(pkg).append(": ")
            append(try {
                val info = context?.packageManager?.getPackageInfo(pkg, 0)
                if (info == null) "contesto assente" else "${info.versionName} (${info.longVersionCode})"
            } catch (failure: Exception) {
                "non visibile (${failure.javaClass.simpleName})"
            })
            append('\n')
        }
    }
}

internal fun featureStatusName(status: Int): String = when (status) {
    FeatureStatus.AVAILABLE -> "AVAILABLE"
    FeatureStatus.DOWNLOADABLE -> "DOWNLOADABLE"
    FeatureStatus.DOWNLOADING -> "DOWNLOADING"
    FeatureStatus.UNAVAILABLE -> "UNAVAILABLE"
    else -> "STATUS_$status"
}

internal fun genAiErrorName(code: Int): String {
    val name = try {
        GenAiException.ErrorCode::class.java.fields.firstOrNull {
            Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType && it.getInt(null) == code
        }?.name
    } catch (_: Exception) {
        null
    }
    return if (name == null) "codice $code" else "$name($code)"
}

internal fun describeFailure(failure: Throwable): String = buildString {
    var cause: Throwable? = failure
    var depth = 0
    while (cause != null && depth < 6) {
        if (depth > 0) append(" <- ")
        append(cause.javaClass.simpleName)
        if (cause is GenAiException) append(" ").append(genAiErrorName(cause.errorCode))
        cause.message?.let { append(": ").append(it.take(300)) }
        val next = cause.cause
        cause = if (next === cause) null else next
        depth++
    }
}

// Check availability again at use time. Never start a download or switch providers.
private suspend fun <T> withPhoneModel(block: suspend (GenerativeModel) -> T): T? {
    val model = phoneClient()
    return try {
        if (model.checkStatus() == FeatureStatus.AVAILABLE) block(model) else null
    } finally {
        model.close()
    }
}

internal enum class PhoneSetup { READY, DOWNLOAD, DOWNLOADING, UNAVAILABLE }

internal fun phoneSetup(status: Int) = when (status) {
    FeatureStatus.AVAILABLE -> PhoneSetup.READY
    FeatureStatus.DOWNLOADABLE -> PhoneSetup.DOWNLOAD
    FeatureStatus.DOWNLOADING -> PhoneSetup.DOWNLOADING
    else -> PhoneSetup.UNAVAILABLE
}

// Returns the status of one variant, or null after an error. Every outcome is written to the report.
private suspend fun probePhoneVariant(variant: PhoneVariant, report: StringBuilder): Int? {
    report.append(variant.label).append(": ")
    val model = try {
        Generation.getClient(variant.config())
    } catch (failure: Exception) {
        report.append("getClient fallito: ").append(describeFailure(failure)).append('\n')
        return null
    }
    try {
        val status = withTimeoutOrNull(PHONE_PROBE_MS) { model.checkStatus() }
        if (status == null) {
            report.append("checkStatus senza risposta dopo ").append(PHONE_PROBE_MS).append(" ms\n")
            return null
        }
        report.append(featureStatusName(status))
        if (status != FeatureStatus.UNAVAILABLE) {
            val name = try {
                withTimeoutOrNull(PHONE_PROBE_MS) { model.getBaseModelName() } ?: "timeout"
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                "errore " + describeFailure(failure)
            }
            report.append(", modello=").append(name)
            if (status == FeatureStatus.AVAILABLE) PhoneChoice.baseModel = name
        }
        report.append('\n')
        return status
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: Exception) {
        report.append(describeFailure(failure)).append('\n')
        return null
    } finally {
        model.close()
    }
}

internal fun phoneModelSetup(): PhoneSetup {
    val report = StringBuilder(PhoneReport.header())
    val setup = try {
        runBlocking {
            withTimeout(PHONE_SETUP_MS) {
                var downloading: PhoneVariant? = null
                var downloadable: PhoneVariant? = null
                for (variant in PHONE_VARIANTS) {
                    when (probePhoneVariant(variant, report)) {
                        FeatureStatus.AVAILABLE -> {
                            PhoneChoice.variant = variant
                            return@withTimeout PhoneSetup.READY
                        }
                        FeatureStatus.DOWNLOADING -> if (downloading == null) downloading = variant
                        FeatureStatus.DOWNLOADABLE -> if (downloadable == null) downloadable = variant
                    }
                }
                when {
                    downloading != null -> {
                        PhoneChoice.variant = downloading
                        PhoneSetup.DOWNLOADING
                    }
                    downloadable != null -> {
                        PhoneChoice.variant = downloadable
                        PhoneSetup.DOWNLOAD
                    }
                    else -> PhoneSetup.UNAVAILABLE
                }
            }
        }
    } catch (failure: Exception) {
        report.append("Controllo interrotto: ").append(describeFailure(failure)).append('\n')
        PhoneSetup.UNAVAILABLE
    }
    report.append("Risultato: ").append(setup)
    if (setup != PhoneSetup.UNAVAILABLE) report.append(" con ").append(phoneVariant().label)
    report.append('\n')
    val text = report.toString()
    when (setup) {
        PhoneSetup.READY -> PhoneReport.show(
            "Gemini Nano pronto: ${phoneVariant().label}, modello ${PhoneChoice.baseModel ?: "?"}"
        )
        PhoneSetup.UNAVAILABLE -> PhoneReport.show(
            "Gemini Nano non disponibile. Diagnosi copiata negli appunti.\n" +
                text.lineSequence().filter { "/" in it && ":" in it }.joinToString("\n"),
            text
        )
        else -> PhoneReport.show("Gemini Nano da scaricare: ${phoneVariant().label}. Diagnosi negli appunti.", text)
    }
    return setup
}

// Start only after the user taps Download. Android may wait for Wi-Fi or charging.
internal fun downloadPhoneModel() = try {
    runBlocking {
        val model = phoneClient()
        try {
            val end = model.download().first {
                it is DownloadStatus.DownloadCompleted || it is DownloadStatus.DownloadFailed
            }
            end is DownloadStatus.DownloadCompleted && model.checkStatus() == FeatureStatus.AVAILABLE
        } finally {
            model.close()
        }
    }
} catch (failure: Exception) {
    PhoneReport.show("Download Gemini Nano fallito: " + describeFailure(failure), describeFailure(failure))
    false
}

// The download belongs to the process, not to a page. It holds no Activity or view.
internal class PhoneDownload(
    private val download: () -> Boolean = ::downloadPhoneModel,
    private val start: (() -> Unit) -> Unit = { work -> thread(isDaemon = true, name = "phone-model-download") { work() } },
) {
    @Volatile var running = false
        private set
    @Volatile var failed = false
        private set

    @Synchronized fun start(): Boolean {
        if (running) return false
        running = true
        failed = false
        start {
            failed = !try {
                download()
            } catch (_: Exception) {
                false
            }
            running = false
        }
        return true
    }

    companion object {
        val shared = PhoneDownload()
    }
}

internal const val PHONE_WATCH_MS = 2000L

// Check the status while a page shows it. Never start a download from here.
internal class PhoneSetupWatch(
    private val check: () -> PhoneSetup,
    private val download: PhoneDownload,
    private val later: (Long, () -> Unit) -> Unit,
    shown: (PhoneSetup, Boolean) -> Unit,
) {
    @Volatile private var shown: ((PhoneSetup, Boolean) -> Unit)? = shown

    fun refresh() {
        if (shown == null) return
        val running = download.running
        val checked = check()
        // ML Kit can report DOWNLOADABLE for a short time after the download starts.
        val setup = if (checked == PhoneSetup.DOWNLOAD && running) PhoneSetup.DOWNLOADING else checked
        val failed = setup == PhoneSetup.DOWNLOAD && download.failed
        shown?.invoke(setup, failed) ?: return
        if (setup == PhoneSetup.DOWNLOADING) later(PHONE_WATCH_MS) { refresh() }
    }

    fun stop() {
        shown = null
    }
}

internal fun phoneOutputBudget(limit: Int, inputTokens: Int, turn: AgentTurn?): Int {
    val requested = outputBudget(turn, phone = true)
    val minimum = if (requested == PHONE_DRAW_MAX_TOKENS) PLANNER_MAX_TOKENS else 64
    if (inputTokens < 0 || limit <= inputTokens || limit - inputTokens < minimum) {
        throw ProviderFailure(PlannerError.INPUT_LIMIT)
    }
    return minOf(requested, limit - inputTokens)
}

// Name each temporary block separately, so a test on the phone shows which one happened.
private fun phoneBlockNote(code: Int): String = when (code) {
    GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED ->
        "Gemini Nano: BACKGROUND_USE_BLOCKED, Freedive non era in primo piano"
    GenAiException.ErrorCode.BUSY -> "Gemini Nano: BUSY, AICore occupato"
    GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED ->
        "Gemini Nano: PER_APP_BATTERY_USE_QUOTA_EXCEEDED, quota batteria esaurita"
    else -> "Gemini Nano: " + genAiErrorName(code)
}

internal fun phonePlan(
    transport: ModelTransport, job: Job, goal: String, labels: List<String>, turn: AgentTurn?,
    delta: ((String) -> Unit)?
): PlannerResult {
    val messages = turn?.messages(ModelProvider.PHONE) ?: plannerMessages(goal, labels)
    val input = (0 until messages.length()).joinToString("\n") { messages.getJSONObject(it).getString("content") }
    val reply = try {
        NanoHost.foreground {
            runBlocking(job) {
                val model = transport.phone()
                val status = model.checkStatus()
                if (status != FeatureStatus.AVAILABLE) {
                    PhoneReport.show("Gemini Nano ${phoneVariant().label}: ${featureStatusName(status)}")
                    return@runBlocking null
                }
                val prompt = TextPart(input)
                val count = model.countTokens(generateContentRequest(prompt) {}).totalTokens
                val budget = phoneOutputBudget(model.getTokenLimit(), count, turn)
                val request = generateContentRequest(prompt) {
                    maxOutputTokens = budget
                    enableThinking = false
                }
                if (delta == null) model.generateContent(request)
                else model.generateContent(request, object : StreamingCallback {
                    override fun onNewText(additionalText: String) = delta(additionalText)
                })
            }
        }
    } catch (failure: ProviderFailure) {
        return PlannerResult(error = failure.reason)
    } catch (_: CancellationException) {
        return PlannerResult(error = PlannerError.CANCELLED)
    } catch (failure: GenAiException) {
        val error = when (failure.errorCode) {
            GenAiException.ErrorCode.REQUEST_TOO_LARGE -> PlannerError.INPUT_LIMIT
            GenAiException.ErrorCode.STRUCTURED_OUTPUT_MAX_TOKENS_ERROR -> PlannerError.OUTPUT_LIMIT
            GenAiException.ErrorCode.CANCELLED -> PlannerError.CANCELLED
            GenAiException.ErrorCode.BUSY, GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED,
            GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> PlannerError.TEMPORARY
            else -> PlannerError.PHONE_UNAVAILABLE
        }
        if (error == PlannerError.TEMPORARY || error == PlannerError.PHONE_UNAVAILABLE) {
            val detail = describeFailure(failure)
            PhoneReport.show(phoneBlockNote(failure.errorCode), "${phoneBlockNote(failure.errorCode)}\n$detail")
        }
        return PlannerResult(error = error)
    } catch (failure: Exception) {
        val detail = describeFailure(failure)
        PhoneReport.show("Gemini Nano errore: $detail", detail)
        null
    } ?: return PlannerResult(error = PlannerError.PHONE_UNAVAILABLE)
    val candidate = reply.candidates.singleOrNull()
    if (candidate == null || candidate.functionCalls.isNotEmpty()) {
        return PlannerResult(error = PlannerError.INVALID_REPLY)
    }
    return phoneReply(candidate.text, goal, labels, turn != null, candidate.finishReason)
}

internal fun phoneReply(
    text: String, goal: String, labels: List<String>, agent: Boolean = false,
    finishReason: Int? = Candidate.FinishReason.STOP
): PlannerResult {
    if (finishReason == Candidate.FinishReason.MAX_TOKENS) return PlannerResult(error = PlannerError.OUTPUT_LIMIT)
    if (finishReason != Candidate.FinishReason.STOP) return PlannerResult(error = PlannerError.INVALID_REPLY)
    return try {
        if (agent) PlannerResult(action = parseAgentAction(text))
        else PlannerResult(parseSteps(text, goal, labels)).checkedFor(goal, labels)
    } catch (_: Exception) {
        PlannerResult(error = PlannerError.INVALID_REPLY)
    }
}
