package com.example.data.ai

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import com.example.data.compatibility.DeviceCompatibilityEngine
import com.example.data.diagnostics.RealDeviceDiagnostics
import com.example.data.knowledge.IssueRagMatch
import com.example.data.knowledge.KnowledgeRepository
import com.example.data.knowledge.PlaybookRagRetriever
import com.example.data.knowledge.RagRetrievalOutcome
import com.example.data.model.AiServiceStatus
import com.example.data.model.AutomationCapability
import com.example.data.model.AutonomousRepairBundle
import com.example.data.model.DeviceVitals
import com.example.data.model.DoctorAction
import com.example.data.model.OemCompatibilityProfile
import com.example.data.model.RepairPlan
import com.example.data.privacy.PrivacyRedactor
import com.example.data.repair.AutonomousRepairOrchestrator
import com.example.data.repair.SafeRepairRegistry
import com.example.util.AppCheckConfigStatus
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

private const val TAG = "AiDoctorService"

data class DoctorResponse(
    val replyText: String,
    val actions: List<DoctorAction>,
    val repairPlan: RepairPlan? = null,
    val autonomousBundle: AutonomousRepairBundle? = null,
    val aiStatus: AiServiceStatus = AiServiceStatus.ONLINE_GEMINI,
    val aiStatusDetail: String? = null,
    val responseLanguage: String = LanguageDetector.LANG_ENGLISH,
    val matchedProblemId: String? = null,
    val matchedProblemTitle: String? = null,
    val matchedCategory: String? = null,
    val intentHandled: ConversationIntent = ConversationIntent.PROBLEM_REPORT,
    val creatorFacetDiscussed: String? = null
)

class AiDoctorService(
    private val aiProxyUrl: String = BuildConfig.AI_PROXY_URL
) {

    companion object {
        /**
         * Currently supported Gemini 3.x models supporting generateContent.
         * Retired models (1.5-flash, 2.0-flash, 2.5-flash) are excluded.
         */
        val SUPPORTED_GEMINI_MODELS = listOf(
            "gemini-3.8-flash",
            "gemini-3.5-flash-lite",
            "gemini-3-flash-preview"
        )
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(35, TimeUnit.SECONDS)
            .readTimeout(65, TimeUnit.SECONDS)
            .writeTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private val diagnosisSchema by lazy {
        Schema.obj(
            properties = mapOf(
                "replyText" to Schema.string(description = "Clear diagnostic explanation and practical step-by-step fix in the exact requested language."),
                "problemTitle" to Schema.string(description = "Concise localized title for the diagnosed problem."),
                "matchedProblemId" to Schema.string(description = "Exact KB problem ID (e.g. AND-05-001) or CLARIFY-REQUIRED."),
                "confidenceLevel" to Schema.string(description = "High, Medium, or Low."),
                "confirmedEvidence" to Schema.array(
                    items = Schema.string(),
                    description = "Only telemetry readings explicitly marked [VERIFIED]. Never invent readings."
                ),
                "possibleCauses" to Schema.array(
                    items = Schema.string(),
                    description = "Probable root causes clearly framed as possibilities, not unverified facts."
                ),
                "diagnosticQuestions" to Schema.array(
                    items = Schema.string(),
                    description = "Focused clarifying or confirming questions."
                ),
                "unverifiedAssumptions" to Schema.array(
                    items = Schema.string(),
                    description = "Metrics marked [NOT COLLECTED] or sandboxed OS internals."
                ),
                "recommendedActionIds" to Schema.array(
                    items = Schema.string(),
                    description = "Valid action IDs chosen strictly from APPROVED ACTION CATALOG."
                ),
                "hardwareFaultIndicators" to Schema.array(
                    items = Schema.string(),
                    description = "Signs pointing to physical hardware fault requiring service."
                ),
                "escalationInstructions" to Schema.string(description = "Safe escalation guidance if steps do not resolve the problem."),
                "verificationMethod" to Schema.string(description = "How to verify telemetry/behavior improvement after repair.")
            ),
            optionalProperties = listOf("unverifiedAssumptions", "hardwareFaultIndicators", "verificationMethod")
        )
    }

    suspend fun diagnoseAndGuide(
        userProblem: String,
        vitals: DeviceVitals,
        screenshot: Bitmap? = null,
        conversationHistory: List<Pair<String, String>> = emptyList(),
        context: Context? = null,
        language: String = LanguageDetector.LANG_ENGLISH,
        sessionContext: TroubleshootingSessionContext = TroubleshootingSessionContext()
    ): DoctorResponse = withContext(Dispatchers.IO) {
        if (context != null) {
            runCatching { KnowledgeRepository.ensureLoadedSynchronously(context) }
        }

        val effectiveLanguage = LanguageDetector.detectResponseLanguage(userProblem, language)
        val intent = if (screenshot != null) {
            ConversationIntent.PROBLEM_REPORT
        } else {
            ConversationContextManager.classifyIntent(userProblem, sessionContext)
        }
        val deviceLabel = "${vitals.brand} ${vitals.model}".trim().ifBlank { "Android Smartphone" }
        val proxyBase = aiProxyUrl.trim().trimEnd('/')

        // 1. Handle Creator Identity ("Mohammad Slam") dynamically with conversation awareness
        if (intent == ConversationIntent.CREATOR_IDENTITY) {
            return@withContext handleCreatorIdentityTurn(
                userMessage = userProblem,
                vitals = vitals,
                deviceLabel = deviceLabel,
                conversationHistory = conversationHistory,
                effectiveLanguage = effectiveLanguage,
                proxyBase = proxyBase,
                sessionContext = sessionContext
            )
        }

        // 2. Handle normal human-like small talk gracefully without forcing robotic diagnostic forms
        if (intent == ConversationIntent.SMALL_TALK) {
            return@withContext handleSmallTalkTurn(
                userMessage = userProblem,
                vitals = vitals,
                deviceLabel = deviceLabel,
                conversationHistory = conversationHistory,
                effectiveLanguage = effectiveLanguage,
                proxyBase = proxyBase
            )
        }

        // 3. Handle single-metric telemetry questions directly & accurately (never dump whole phone condition)
        if (intent == ConversationIntent.DEVICE_STATUS_QUERY) {
            return@withContext DoctorResponse(
                replyText = LocalizedDiagnosticFormatter.buildExactRequestedTelemetryReply(
                    query = userProblem,
                    vitals = vitals,
                    language = effectiveLanguage
                ),
                actions = emptyList(),
                repairPlan = null,
                autonomousBundle = null,
                aiStatus = AiServiceStatus.ONLINE_GEMINI,
                aiStatusDetail = "Verified Live Telemetry",
                responseLanguage = effectiveLanguage,
                intentHandled = ConversationIntent.DEVICE_STATUS_QUERY
            )
        }

        val isStage1Clarify = intent == ConversationIntent.PROBLEM_REPORT &&
            screenshot == null &&
            !ConversationContextManager.isDirectExecutionRequest(userProblem)

        val vitalsSummary = runCatching {
            RealDeviceDiagnostics.formatVitalsSummary(vitals, effectiveLanguage)
        }.getOrDefault("Device: $deviceLabel, Android ${vitals.androidVersion}")

        val oemProfile = runCatching {
            DeviceCompatibilityEngine.resolveProfile(
                manufacturer = vitals.manufacturer,
                brand = vitals.brand,
                model = vitals.model,
                apiLevel = vitals.apiLevel,
                androidVersion = vitals.androidVersion
            )
        }.getOrElse { DeviceCompatibilityEngine.getProfile() }

        // For follow-up / clarify / Stage-2 confirmation turns, anchor RAG lookup to active troubleshooting symptom
        val effectiveRagQuery = when {
            intent == ConversationIntent.PROBLEM_CONFIRMATION && !sessionContext.lastSymptomQuery.isNullOrBlank() ->
                "${sessionContext.lastSymptomQuery} $userProblem".trim()
            (intent == ConversationIntent.FOLLOW_UP_NOT_FIXED || intent == ConversationIntent.CLARIFY_EXPLANATION) &&
                !sessionContext.lastSymptomQuery.isNullOrBlank() -> sessionContext.lastSymptomQuery
            (intent == ConversationIntent.FOLLOW_UP_NOT_FIXED || intent == ConversationIntent.CLARIFY_EXPLANATION) &&
                !sessionContext.activeProblemId.isNullOrBlank() -> sessionContext.activeProblemId
            else -> userProblem
        }

        val retrievalOutcome = runCatching {
            PlaybookRagRetriever.retrieveIssueOutcome(
                query = effectiveRagQuery,
                vitals = vitals,
                context = context,
                limit = 4
            )
        }.getOrElse {
            RagRetrievalOutcome(matches = emptyList(), isAmbiguous = true)
        }

        val issueMatches = retrievalOutcome.matches
        val ragContext = if (issueMatches.isNotEmpty()) {
            PlaybookRagRetriever.formatIssueRagContextForPrompt(issueMatches, oemProfile, vitals)
        } else if (retrievalOutcome.isAmbiguous) {
            "AMBIGUOUS COMPLAINT NOTICE: The user's complaint is too broad to select a specific AND-XX-YYY problem safely. Ask 2-3 focused clarifying questions FIRST before diagnosing or recommending invasive fixes.\nClarifying options: ${retrievalOutcome.clarifyingQuestions.joinToString(" | ")}"
        } else {
            val pbMatches = PlaybookRagRetriever.retrieveRelevantPlaybooks(effectiveRagQuery, vitals, limit = 3)
            PlaybookRagRetriever.formatRagContextForPrompt(pbMatches, oemProfile)
        }

        val excludedIds = sessionContext.excludedActionIds
        val validActionCatalog = SafeRepairRegistry.approvedActions
            .filter { it.id !in excludedIds }
            .ifEmpty { SafeRepairRegistry.approvedActions }
            .joinToString("\n") { action ->
                val modeLabel = if (action.capability == AutomationCapability.NORMAL_API) {
                    "AUTO IN-APP"
                } else {
                    "REQUIRES USER PERMISSION / SYSTEM SETTINGS (${action.capability.badgeLabel})"
                }
                "- ${action.id}: ${action.title} [$modeLabel, ${action.riskClass.label}]"
            }

        val oemContext = buildString {
            appendLine("Brand/OEM: ${oemProfile.oemName} (${oemProfile.osFlavor}) | ID: ${oemProfile.profileId}")
            appendLine("Android Version: ${oemProfile.androidCompatibility.versionLabel}")
            appendLine("Coverage Tier: ${oemProfile.coverageTier.code} (${oemProfile.coverageTier.label}) | Path Verified: ${oemProfile.isPathVerifiedForBuild}")
            appendLine("GMS Available: ${oemProfile.gmsAvailable}")
            append("API Restrictions: ${oemProfile.androidCompatibility.apiRestrictions.joinToString("; ")}")
        }

        val fullPrompt = buildPrompt(
            userProblem = PrivacyRedactor.redactSensitiveData(userProblem),
            vitalsSummary = PrivacyRedactor.redactSensitiveData(vitalsSummary),
            ragContext = ragContext,
            validActionCatalog = validActionCatalog,
            oemContext = oemContext,
            conversationHistory = conversationHistory.map { (r, m) -> r to PrivacyRedactor.redactSensitiveData(m) },
            effectiveLanguage = effectiveLanguage,
            hasScreenshot = screenshot != null,
            intent = intent,
            sessionContext = sessionContext,
            isStage1Clarify = isStage1Clarify
        )

        try {
            val (jsonString, modelUsed) = withTimeout(75_000L) {
                if (proxyBase.isNotBlank()) {
                    callSecureBackendProxy(
                        proxyBaseUrl = proxyBase,
                        userProblem = userProblem,
                        vitalsSummary = vitalsSummary,
                        ragContext = ragContext,
                        validActionCatalog = validActionCatalog,
                        oemContext = oemContext,
                        history = conversationHistory,
                        language = effectiveLanguage,
                        screenshot = screenshot,
                        rawPrompt = fullPrompt
                    )
                } else {
                    callFirebaseAiLogic(
                        prompt = fullPrompt,
                        screenshot = screenshot
                    )
                }
            }

            parseStructuredGeminiJson(
                jsonString = jsonString,
                vitals = vitals,
                oemProfile = oemProfile,
                topIssueMatch = issueMatches.firstOrNull(),
                language = effectiveLanguage,
                modelUsed = modelUsed,
                context = context,
                userProblem = effectiveRagQuery,
                sessionContext = sessionContext,
                intent = intent,
                isStage1Clarify = isStage1Clarify
            )
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Cloud AI request timed out after 55s", e)
            buildStructuredFallbackResponse(
                userProblem = userProblem,
                vitals = vitals,
                oemProfile = oemProfile,
                status = AiServiceStatus.TIMEOUT_FALLBACK,
                statusDetail = when (effectiveLanguage) {
                    LanguageDetector.LANG_HINDI -> "क्लाउड एआई का समय समाप्त हो गया (75 सेकंड)। कृपया पुनः प्रयास करें।"
                    LanguageDetector.LANG_HINGLISH -> "Cloud AI request time out ho gaya (75s). Neeche Verified KB steps hain, aap Retry kar sakte hain."
                    else -> "Cloud AI request timed out after 75s. Tap Retry to re-query Gemini."
                },
                context = context,
                precomputedMatches = issueMatches,
                isAmbiguousOverride = retrievalOutcome.isAmbiguous,
                clarifyingQuestionsOverride = retrievalOutcome.clarifyingQuestions,
                language = effectiveLanguage,
                sessionContext = sessionContext,
                intentOverride = intent
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            val appCheckDiag = AppCheckConfigStatus.summary()
            Log.e(TAG, "Cloud AI request failed safely [$appCheckDiag] (surfacing real error & fallback KB): ${t.localizedMessage}", t)
            val rawDetail = (t.localizedMessage ?: t::class.java.simpleName).take(220)
            buildStructuredFallbackResponse(
                userProblem = userProblem,
                vitals = vitals,
                oemProfile = oemProfile,
                status = AiServiceStatus.ERROR_FALLBACK,
                statusDetail = when (effectiveLanguage) {
                    LanguageDetector.LANG_HINDI -> "क्लाउड एआई अनुपलब्ध: $rawDetail"
                    LanguageDetector.LANG_HINGLISH -> "Cloud AI unavailable: $rawDetail"
                    else -> "Cloud AI unavailable: $rawDetail"
                },
                context = context,
                precomputedMatches = issueMatches,
                isAmbiguousOverride = retrievalOutcome.isAmbiguous,
                clarifyingQuestionsOverride = retrievalOutcome.clarifyingQuestions,
                language = effectiveLanguage,
                sessionContext = sessionContext,
                intentOverride = intent
            )
        }
    }

    private suspend fun handleSmallTalkTurn(
        userMessage: String,
        vitals: DeviceVitals,
        deviceLabel: String,
        conversationHistory: List<Pair<String, String>>,
        effectiveLanguage: String,
        proxyBase: String
    ): DoctorResponse {
        // Strict problem-focused rule: no small-talk chit-chat, no repeated greetings,
        // redirect straight to asking only for the smartphone problem.
        return DoctorResponse(
            replyText = ConversationContextManager.buildSmallTalkFallback(userMessage, effectiveLanguage, deviceLabel),
            actions = emptyList(),
            repairPlan = null,
            autonomousBundle = null,
            aiStatus = AiServiceStatus.ONLINE_GEMINI,
            aiStatusDetail = "Diagnostic Mode Ready ($deviceLabel)",
            responseLanguage = effectiveLanguage,
            intentHandled = ConversationIntent.SMALL_TALK
        )
    }

    private suspend fun handleCreatorIdentityTurn(
        userMessage: String,
        vitals: DeviceVitals,
        deviceLabel: String,
        conversationHistory: List<Pair<String, String>>,
        effectiveLanguage: String,
        proxyBase: String,
        sessionContext: TroubleshootingSessionContext
    ): DoctorResponse {
        val (dynamicFallbackText, resolvedFacet) = CreatorIdentityKnowledge.buildDynamicResponse(
            userMessage = userMessage,
            language = effectiveLanguage,
            sessionContext = sessionContext
        )

        val langRule = when (effectiveLanguage) {
            LanguageDetector.LANG_HINDI -> "Reply in 100% pure Devanagari Hindi (शुद्ध देवनागरी हिंदी). Write Mohammad Slam as मोहम्मद स्लैम. Do NOT mix English sentences or Hinglish."
            LanguageDetector.LANG_HINGLISH -> "Reply in natural conversational Hinglish (Roman Hindi-English). Do NOT switch to pure English or Devanagari Hindi."
            else -> "Reply in warm, natural, clear English with zero Hindi mixing."
        }
        val historyBlock = if (conversationHistory.isNotEmpty()) {
            "RECENT CONVERSATION:\n" + conversationHistory.takeLast(6).joinToString("\n") { (r, m) ->
                "${if (r == "user") "User" else "AI Doctor"}: $m"
            } + "\n\n"
        } else ""

        val identityBlock = CreatorIdentityKnowledge.buildPermanentSystemInstructionBlock(
            facet = resolvedFacet,
            sessionContext = sessionContext
        )
        val prompt = """
You are AI Smartphone Doctor (running on $deviceLabel, Health Score ${vitals.healthScore}/100).
$identityBlock

RESPONSE STYLE & LANGUAGE:
- $langRule
- Speak naturally, warmly, and conversationally in 2-4 sentences (do not output diagnostic forms, bulleted system checklists, or KB IDs).
- Vary your phrasing naturally for this specific user question rather than repeating canned templates.
$historyBlock
USER: $userMessage
        """.trimIndent()

        if (proxyBase.isBlank()) {
            val (cloudText, modelName) = runCatching {
                withTimeout(15_000L) { callFirebaseConversational(prompt, temperatureValue = 0.7f) }
            }.getOrDefault(null to SUPPORTED_GEMINI_MODELS.first())

            if (!cloudText.isNullOrBlank() &&
                CreatorIdentityKnowledge.passesAccuracyGuard(cloudText, resolvedFacet)
            ) {
                return DoctorResponse(
                    replyText = cloudText,
                    actions = emptyList(),
                    repairPlan = null,
                    autonomousBundle = null,
                    aiStatus = AiServiceStatus.ONLINE_GEMINI,
                    aiStatusDetail = "Cloud AI ($modelName) • Creator Identity",
                    responseLanguage = effectiveLanguage,
                    intentHandled = ConversationIntent.CREATOR_IDENTITY,
                    creatorFacetDiscussed = resolvedFacet.topicKey
                )
            }
        }

        return DoctorResponse(
            replyText = dynamicFallbackText,
            actions = emptyList(),
            repairPlan = null,
            autonomousBundle = null,
            aiStatus = AiServiceStatus.ONLINE_GEMINI,
            aiStatusDetail = "Assistant Ready • Creator Identity ($deviceLabel)",
            responseLanguage = effectiveLanguage,
            intentHandled = ConversationIntent.CREATOR_IDENTITY,
            creatorFacetDiscussed = resolvedFacet.topicKey
        )
    }

    private suspend fun callFirebaseConversational(
        prompt: String,
        temperatureValue: Float = 0.6f
    ): Pair<String?, String> {
        val config = generationConfig {
            temperature = temperatureValue
        }
        for (modelName in SUPPORTED_GEMINI_MODELS) {
            coroutineContext.ensureActive()
            try {
                val model = Firebase.ai.generativeModel(
                    modelName = modelName,
                    generationConfig = config
                )
                val response = withTimeout(10_000L) { model.generateContent(prompt) }
                val txt = response.text?.trim()
                if (!txt.isNullOrBlank()) return txt to modelName
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                val msg = t.localizedMessage ?: t::class.java.simpleName
                if (isFatalAuthOrAppCheckError(msg)) return null to modelName
            }
        }
        return null to SUPPORTED_GEMINI_MODELS.first()
    }

    private fun buildPrompt(
        userProblem: String,
        vitalsSummary: String,
        ragContext: String,
        validActionCatalog: String,
        oemContext: String,
        conversationHistory: List<Pair<String, String>>,
        effectiveLanguage: String,
        hasScreenshot: Boolean,
        intent: ConversationIntent = ConversationIntent.PROBLEM_REPORT,
        sessionContext: TroubleshootingSessionContext = TroubleshootingSessionContext(),
        isStage1Clarify: Boolean = false
    ): String {
        val languageDirective = when (effectiveLanguage) {
            LanguageDetector.LANG_HINDI -> """
                Target Language: Pure Devanagari Hindi (शुद्ध देवनागरी हिंदी).
                - Write 100% of EVERY JSON string value (replyText, problemTitle, confirmedEvidence, possibleCauses, diagnosticQuestions, unverifiedAssumptions, hardwareFaultIndicators, escalationInstructions, verificationMethod) in pure Devanagari Hindi script.
                - NEVER write English sentences, headings, bullet labels, or Hinglish. Only keep essential short technical tokens (Wi-Fi, RAM, Bluetooth, GPS, USB, 5G) where genuinely needed.
            """.trimIndent()
            LanguageDetector.LANG_HINGLISH -> """
                Target Language: Natural Hinglish (conversational Hindi-English in Latin script).
                - Write 100% of EVERY JSON string value consistently in natural Hinglish.
                - NEVER switch mid-response into pure formal English or Devanagari Hindi.
            """.trimIndent()
            else -> """
                Target Language: Pure Practical English.
                - Write 100% of EVERY JSON string value strictly in clear English with zero Hindi/Hinglish mixing.
            """.trimIndent()
        }

        val stageDirective = when {
            isStage1Clarify -> """
STAGE 1 — CLARIFY & CONFIRM FIRST (MANDATORY):
- This is the user's initial problem report. Do NOT give solutions, causes, conditions, hardware dumps, or recommendedActionIds yet!
- Set `recommendedActionIds` to an EMPTY array `[]`, and keep `replyText` short (3-4 lines max).
- Acknowledge the user's exact symptom briefly in natural words (NEVER say "Namaste"), and ask 2-3 focused numbered clarifying questions to confirm the exact root cause first.
- Do NOT recite unrelated device vitals (battery %, RAM, storage, temp, CPU) unless the user specifically asked for them.
            """.trimIndent()
            intent == ConversationIntent.PROBLEM_CONFIRMATION -> """
STAGE 2 — CONFIRMED DIAGNOSIS & TARGETED SOLUTION:
- Original symptom: "${sessionContext.lastSymptomQuery.orEmpty()}" -> User's confirmation reply: "$userProblem".
- Now present a concise, crystal-clear root cause + 2-3 practical fix steps in `replyText`, and pick only the exact relevant `recommendedActionIds` from APPROVED ACTION CATALOG.
- Do NOT dump unrelated telemetry stats (e.g., don't report battery % for a Wi-Fi problem or storage for a speaker problem).
            """.trimIndent()
            else -> ""
        }

        val sessionMemoryBlock = buildString {
            if (stageDirective.isNotBlank()) {
                appendLine(stageDirective)
                appendLine()
            }
            if (sessionContext.hasActiveProblem || sessionContext.excludedActionIds.isNotEmpty()) {
                appendLine("ACTIVE TROUBLESHOOTING CONTEXT:")
                sessionContext.activeProblemTitle?.let { appendLine("- Active Problem: $it (${sessionContext.activeProblemId ?: "custom"})") }
                sessionContext.lastSymptomQuery?.let { appendLine("- Original User Symptom: $it") }
                if (sessionContext.failedActionIds.isNotEmpty()) {
                    appendLine("- FAILED / UNRESOLVED ACTIONS (DO NOT REPEAT): ${sessionContext.failedActionIds.joinToString(", ")}")
                }
                if (sessionContext.attemptedActionIds.isNotEmpty()) {
                    appendLine("- ALREADY ATTEMPTED ACTIONS (PICK NEXT ALTERNATIVE): ${sessionContext.attemptedActionIds.joinToString(", ")}")
                }
                when (intent) {
                    ConversationIntent.FOLLOW_UP_NOT_FIXED -> {
                        appendLine("- TURN INTENT: FOLLOW-UP (User tried earlier advice and it STILL DID NOT FIX the issue). Acknowledge kindly and empathetically, NEVER repeat failed/attempted steps, and pick the next simplest effective alternative or honest Android restriction escalation.")
                    }
                    ConversationIntent.CLARIFY_EXPLANATION -> {
                        appendLine("- TURN INTENT: CLARIFY EXPLANATION (User did not understand the previous reply). Explain calmly in simple everyday words, 1 small step at a time, without technical jargon.")
                    }
                    else -> {}
                }
                appendLine()
            }
        }

        val historyPrompt = if (conversationHistory.isNotEmpty()) {
            "RECENT CONVERSATION:\n" + conversationHistory.takeLast(6).joinToString("\n") { (role, msg) ->
                "${if (role == "user") "User" else "Doctor"}: $msg"
            } + "\n\n"
        } else ""

        return """
You are AI Smartphone Assistant (created and owned by Mohammad Slam, a BCA student who built this app with zero investment to help people solve phone issues simply and honestly; Google only provides the Gemini AI model). Keep technical chats focused solely on diagnosing and fixing the phone issue without bringing up creator praise unless asked.
CORE PHILOSOPHY: Speak naturally like a caring human technician. Confirm the symptom with brief clarifying questions first before giving solutions or repair actions. Answer ONLY what the user asked — never dump unrelated phone specs or start replies with "Namaste".

STRICT RULES:
1. TELEMETRY HONESTY & RELEVANCE: NEVER invent sensor numbers, RAM values, battery levels, or overheating claims. Use ONLY readings marked [VERIFIED] AND ONLY mention metrics directly relevant to the user's question.
2. EVIDENCE VS CAUSES: Clearly distinguish confirmed telemetry evidence (`confirmedEvidence`) from suspected root causes (`possibleCauses`).
3. CLARIFY FIRST ON TURN 1: On initial problem reports, ask 2-3 clear clarifying questions first (`diagnosticQuestions` + `replyText`) and leave `recommendedActionIds` empty `[]` until the user confirms.
4. AUTONOMOUS EXECUTION OVER MANUAL LECTURES: After confirmation, choose `recommendedActionIds` ONLY from APPROVED ACTION CATALOG below (and never repeat failed actions). For OS-sandboxed steps, explain the Android restriction honestly.
5. LANGUAGE CONSISTENCY:
$languageDirective
6. SAFETY & HUMAN TONE: Never say "Namaste". Never claim a problem is repaired when only instructions or Settings links were provided. Never cite internal KB codes (like AND-05-001) or severity tags (P2/R1) inside `replyText`.

${sessionMemoryBlock}DEVICE & COMPATIBILITY PROFILE:
$oemContext

$ragContext

APPROVED ACTION CATALOG (ONLY USE THESE IDs):
$validActionCatalog

$historyPrompt
VERIFIED LIVE DEVICE TELEMETRY:
$vitalsSummary

USER MESSAGE:
$userProblem
${if (hasScreenshot) "(User attached a device screenshot — analyze visible error messages, settings screens, or battery/storage charts without exposing sensitive personal data.)" else ""}
        """.trimIndent()
    }

    /**
     * Primary Android-native Cloud AI path using Firebase AI Logic SDK + App Check.
     * Contains ZERO API keys in APK bytecode.
     */
    private suspend fun callFirebaseAiLogic(
        prompt: String,
        screenshot: Bitmap?
    ): Pair<String, String> {
        var lastError = "Unable to reach Firebase AI Logic"
        val config = generationConfig {
            responseMimeType = "application/json"
            responseSchema = diagnosisSchema
            temperature = 0.3f
        }

        for (modelName in SUPPORTED_GEMINI_MODELS) {
            coroutineContext.ensureActive()
            try {
                val model = Firebase.ai.generativeModel(
                    modelName = modelName,
                    generationConfig = config
                )
                val response = withTimeout(30_000L) {
                    if (screenshot != null) {
                        model.generateContent(
                            content {
                                text(prompt)
                                image(screenshot)
                            }
                        )
                    } else {
                        model.generateContent(prompt)
                    }
                }
                val text = response.text?.trim().orEmpty()
                if (text.isNotBlank()) {
                    return stripMarkdownJsonFences(text) to modelName
                }
                lastError = "$modelName returned empty response"
            } catch (timeout: TimeoutCancellationException) {
                coroutineContext.ensureActive()
                lastError = "$modelName timed out after 20s"
                Log.w(TAG, "Model $modelName timed out; trying fallback if available")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                val msg = t.localizedMessage ?: t::class.java.simpleName
                val diag = AppCheckConfigStatus.summary()
                lastError = "$modelName: $msg ($diag)"
                Log.w(TAG, "Firebase AI call failed for $modelName [$diag]: $msg")
                if (isFatalAuthOrAppCheckError(msg)) {
                    throw IllegalStateException(lastError, t)
                }
            }
        }
        throw IllegalStateException(lastError)
    }

    /**
     * Optional self-hosted secure backend proxy path (`/v1/diagnose`).
     * The Gemini API key lives strictly on the backend server as an environment secret.
     */
    private fun callSecureBackendProxy(
        proxyBaseUrl: String,
        userProblem: String,
        vitalsSummary: String,
        ragContext: String,
        validActionCatalog: String,
        oemContext: String,
        history: List<Pair<String, String>>,
        language: String,
        screenshot: Bitmap?,
        rawPrompt: String
    ): Pair<String, String> {
        val historyArr = JSONArray().apply {
            history.takeLast(4).forEach { (role, msg) ->
                put(JSONObject().put("role", role).put("text", msg))
            }
        }

        val screenshotBase64 = screenshot?.let { bmp ->
            val stream = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, stream)
            Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
        }

        val payload = JSONObject().apply {
            put("userProblem", PrivacyRedactor.redactSensitiveData(userProblem))
            put("vitalsSummary", PrivacyRedactor.redactSensitiveData(vitalsSummary))
            put("ragContext", ragContext)
            put("validActionCatalog", validActionCatalog)
            put("oemContext", oemContext)
            put("history", historyArr)
            put("language", language)
            put("rawPrompt", PrivacyRedactor.redactSensitiveData(rawPrompt))
            if (screenshotBase64 != null) {
                put("screenshotBase64", screenshotBase64)
            }
        }.toString()

        val mediaType = "application/json; charset=utf-8".toMediaType()
        val request = Request.Builder()
            .url("$proxyBaseUrl/v1/diagnose")
            .header("X-App-Id", BuildConfig.APPLICATION_ID)
            .post(payload.toRequestBody(mediaType))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (response.isSuccessful && rawBody.isNotBlank()) {
                val root = JSONObject(rawBody)
                val modelUsed = root.optString("modelUsed").ifBlank { SUPPORTED_GEMINI_MODELS.first() }
                val rawJson = root.optString("rawJson").ifBlank {
                    root.optJSONObject("data")?.toString().orEmpty()
                }
                if (rawJson.isNotBlank()) {
                    return stripMarkdownJsonFences(rawJson) to modelUsed
                }
                throw IllegalStateException("Proxy HTTP ${response.code}: Empty diagnostic payload")
            } else {
                val apiErr = runCatching {
                    JSONObject(rawBody).optJSONObject("error")?.optString("message")
                }.getOrNull()?.takeIf { it.isNotBlank() }
                val errText = apiErr ?: "HTTP ${response.code}"
                throw IllegalStateException(errText)
            }
        }
    }

    private fun isFatalAuthOrAppCheckError(msg: String): Boolean {
        val lower = msg.lowercase()
        return lower.contains("401") ||
            lower.contains("403") ||
            lower.contains("app check") ||
            lower.contains("appcheck") ||
            lower.contains("api key") ||
            lower.contains("permission_denied")
    }

    private fun stripMarkdownJsonFences(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        val body = if (firstNewline != -1) trimmed.substring(firstNewline + 1) else trimmed.removePrefix("```")
        return body.removeSuffix("```").trim()
    }

    internal fun parseStructuredGeminiJson(
        jsonString: String,
        vitals: DeviceVitals,
        oemProfile: OemCompatibilityProfile,
        topIssueMatch: IssueRagMatch? = null,
        fallbackPlaybookId: String? = null,
        language: String = LanguageDetector.LANG_ENGLISH,
        modelUsed: String = SUPPORTED_GEMINI_MODELS.first(),
        context: Context? = null,
        userProblem: String = "",
        sessionContext: TroubleshootingSessionContext = TroubleshootingSessionContext(),
        intent: ConversationIntent = ConversationIntent.PROBLEM_REPORT,
        isStage1Clarify: Boolean = false
    ): DoctorResponse {
        val cleanJson = stripMarkdownJsonFences(jsonString)
        val json = JSONObject(cleanJson)
        val effectiveLanguage = LanguageDetector.normalizeUiLanguage(language)

        val replyText = json.optString("replyText").ifBlank {
            when (effectiveLanguage) {
                LanguageDetector.LANG_HINDI -> "${vitals.brand} ${vitals.model} के लिए जांच पूरी हो गई है।"
                LanguageDetector.LANG_HINGLISH -> "${vitals.brand} ${vitals.model} ke liye check complete ho gaya hai."
                else -> "Diagnostic analysis completed for ${vitals.brand} ${vitals.model}."
            }
        }

        val matchedId = json.optString("matchedProblemId")
            .ifBlank { json.optString("matchedPlaybookId") }
            .ifBlank { topIssueMatch?.issue?.problemId ?: fallbackPlaybookId ?: "AND-02-001" }

        val issueRecord = KnowledgeRepository.findIssueById(matchedId) ?: topIssueMatch?.issue
        val legacyPlaybook = if (issueRecord == null) PlaybookRagRetriever.findById(matchedId) else null

        val problemTitleFromJson = json.optString("problemTitle").trim()
        val resolvedTitle = problemTitleFromJson.ifBlank {
            when (effectiveLanguage) {
                LanguageDetector.LANG_HINDI -> when {
                    matchedId == "CLARIFY-REQUIRED" -> "स्पष्टीकरण आवश्यक"
                    issueRecord != null -> LocalizedDiagnosticFormatter.buildHindiIssueSummaryTitle(issueRecord)
                    else -> "एआई निदान योजना"
                }
                LanguageDetector.LANG_HINGLISH -> when {
                    matchedId == "CLARIFY-REQUIRED" -> "Clarify Zaroori Hai"
                    issueRecord != null -> issueRecord.canonicalProblemName
                    else -> "AI Diagnostic Plan"
                }
                else -> issueRecord?.canonicalProblemName
                    ?: legacyPlaybook?.problemTitle
                    ?: if (matchedId == "CLARIFY-REQUIRED") "Clarification Needed Before Repair" else "AI Diagnostic Plan"
            }
        }

        if (isStage1Clarify) {
            val clarifyingQuestions = jsonArrayToList(json.optJSONArray("diagnosticQuestions")).ifEmpty {
                when {
                    effectiveLanguage == LanguageDetector.LANG_HINDI && issueRecord != null ->
                        LocalizedDiagnosticFormatter.localizeHindiQuestions(issueRecord)
                    issueRecord != null -> issueRecord.diagnosticQuestions
                    else -> emptyList()
                }
            }.take(3)

            val cleanClarifyText = if (replyText.contains("?") || clarifyingQuestions.isEmpty()) {
                replyText
            } else {
                "$replyText\n\n" + clarifyingQuestions.mapIndexed { i, q -> "${i + 1}. $q" }.joinToString("\n")
            }

            return DoctorResponse(
                replyText = cleanClarifyText,
                actions = emptyList(),
                repairPlan = null,
                autonomousBundle = null,
                aiStatus = AiServiceStatus.ONLINE_GEMINI,
                aiStatusDetail = "Cloud AI ($modelUsed) • Confirming Symptoms",
                responseLanguage = effectiveLanguage,
                matchedProblemId = issueRecord?.problemId ?: matchedId,
                matchedProblemTitle = resolvedTitle,
                matchedCategory = issueRecord?.categoryName,
                intentHandled = intent
            )
        }

        val actionIds = jsonArrayToList(json.optJSONArray("recommendedActionIds"))
        val rawValidated = actionIds
            .mapNotNull { SafeRepairRegistry.findAction(it) }
            .distinctBy { it.id }
            .ifEmpty {
                if (matchedId == "CLARIFY-REQUIRED") {
                    emptyList()
                } else {
                    issueRecord?.automaticActionIds?.mapNotNull { SafeRepairRegistry.findAction(it) }
                        ?: legacyPlaybook?.automaticActionIds?.mapNotNull { SafeRepairRegistry.findAction(it) }.orEmpty()
                }
            }
        val excludedIds = sessionContext.excludedActionIds
        val validatedActions = if (excludedIds.isNotEmpty() && rawValidated.isNotEmpty()) {
            val nonExcluded = rawValidated.filter { it.id !in excludedIds }
            if (nonExcluded.isNotEmpty()) {
                nonExcluded
            } else {
                listOfNotNull(
                    com.example.data.repair.RepairVerificationEngine.selectNextSafeAlternative(
                        failedOrCurrentActionId = rawValidated.first().id,
                        playbook = legacyPlaybook,
                        alreadyTriedActionIds = excludedIds,
                        issueId = issueRecord?.problemId
                    )
                )
            }
        } else {
            rawValidated
        }

        val resolvedPath = issueRecord?.let {
            DeviceCompatibilityEngine.resolveSettingsPath(it.oemSettingsKey, oemProfile).resolvedPath
        }

        val verifiedEvidence = jsonArrayToList(json.optJSONArray("confirmedEvidence")).ifEmpty {
            LocalizedDiagnosticFormatter.buildRelevantTelemetryEvidence(
                vitals = vitals,
                oemProfile = oemProfile,
                categoryNumber = issueRecord?.categoryNumber,
                language = effectiveLanguage
            )
        }

        val unverifiedAssumptions = jsonArrayToList(json.optJSONArray("unverifiedAssumptions")).ifEmpty {
            LocalizedDiagnosticFormatter.buildUnverifiedAssumptions(vitals, oemProfile, effectiveLanguage)
        }

        val possibleCauses = jsonArrayToList(json.optJSONArray("possibleCauses")).ifEmpty {
            when {
                effectiveLanguage == LanguageDetector.LANG_HINDI && issueRecord != null ->
                    LocalizedDiagnosticFormatter.localizeHindiPossibleCauses(issueRecord)
                else -> issueRecord?.possibleCauses ?: legacyPlaybook?.possibleCauses.orEmpty()
            }
        }

        val diagnosticQuestions = jsonArrayToList(json.optJSONArray("diagnosticQuestions")).ifEmpty {
            when {
                effectiveLanguage == LanguageDetector.LANG_HINDI && issueRecord != null ->
                    LocalizedDiagnosticFormatter.localizeHindiQuestions(issueRecord)
                else -> issueRecord?.diagnosticQuestions.orEmpty()
            }
        }

        val hardwareIndicators = jsonArrayToList(json.optJSONArray("hardwareFaultIndicators")).ifEmpty {
            when {
                effectiveLanguage == LanguageDetector.LANG_HINDI && issueRecord != null ->
                    LocalizedDiagnosticFormatter.localizeHindiHardwareIndicators(issueRecord)
                else -> issueRecord?.hardwareIndicators ?: legacyPlaybook?.hardwareFaultIndicators.orEmpty()
            }
        }

        val escalationText = json.optString("escalationInstructions").ifBlank {
            when (effectiveLanguage) {
                LanguageDetector.LANG_HINDI -> "यदि सुरक्षित उपायों से समस्या हल न हो, तो सेफ मोड में जांचें या अधिकृत सेवा केंद्र से संपर्क करें।"
                LanguageDetector.LANG_HINGLISH -> "Agar safe steps se issue solve na ho, toh Safe Mode mein check karein ya authorized service center par dikhayein."
                else -> issueRecord?.escalation?.joinToString(" ")
                    ?: legacyPlaybook?.escalationInstructions
                    ?: "If issue persists after safe repairs, test in Safe Mode or consult authorized OEM support."
            }
        }

        val verificationText = json.optString("verificationMethod").ifBlank {
            when (effectiveLanguage) {
                LanguageDetector.LANG_HINDI -> "सुधार के बाद लाइव टेलीमेट्री की तुलना करें और पुष्टि करें कि समस्या ठीक हुई या नहीं।"
                LanguageDetector.LANG_HINGLISH -> "Action chalane ke baad before/after telemetry compare karein aur confirm karein ki problem solve hui."
                else -> issueRecord?.verification?.joinToString(" ")
                    ?: legacyPlaybook?.verificationMethod
                    ?: "Compare before/after verified telemetry and confirm user outcome."
            }
        }

        val plan = RepairPlan(
            playbookId = matchedId,
            problemTitle = resolvedTitle,
            confidenceLevel = json.optString("confidenceLevel", "Medium"),
            confirmedEvidence = verifiedEvidence,
            possibleCauses = possibleCauses,
            diagnosticQuestions = diagnosticQuestions,
            unverifiedAssumptions = unverifiedAssumptions,
            hardwareFaultIndicators = hardwareIndicators,
            escalationInstructions = escalationText,
            verificationMethod = verificationText,
            matchedIssueId = issueRecord?.problemId,
            sourceCitation = issueRecord?.let { "${it.sourcePdf} (p.${it.sourcePage}) • ${it.verificationStatus} v${it.version}" },
            severityLabel = issueRecord?.severity,
            riskTierLabel = issueRecord?.riskTier,
            coverageTierLabel = "${oemProfile.coverageTier.code} (${oemProfile.oemName})",
            oemResolvedPath = resolvedPath,
            relatedOverlapIds = issueRecord?.relatedOverlaps.orEmpty()
        )

        val bundle = AutonomousRepairOrchestrator.buildBundle(
            context = context,
            userProblem = userProblem.ifBlank { resolvedTitle },
            vitals = vitals,
            recommendedActions = validatedActions,
            repairPlan = plan,
            oemProfile = oemProfile,
            language = effectiveLanguage
        )

        return DoctorResponse(
            replyText = replyText,
            actions = validatedActions,
            repairPlan = plan,
            autonomousBundle = bundle,
            aiStatus = AiServiceStatus.ONLINE_GEMINI,
            aiStatusDetail = "Cloud AI ($modelUsed) • Verified Telemetry + KB RAG (${oemProfile.oemName})",
            responseLanguage = effectiveLanguage,
            matchedProblemId = issueRecord?.problemId ?: matchedId,
            matchedProblemTitle = plan.problemTitle,
            matchedCategory = issueRecord?.categoryName,
            intentHandled = intent
        )
    }

    /**
     * Structured 466-Issue KB + Compatibility RAG Fallback Engine.
     * Respects Hindi / Hinglish / English language consistency, remembers tried/failed actions,
     * and responds naturally on follow-up or clarification turns.
     */
    fun buildStructuredFallbackResponse(
        userProblem: String,
        vitals: DeviceVitals,
        oemProfile: OemCompatibilityProfile = DeviceCompatibilityEngine.getProfile(),
        status: AiServiceStatus = AiServiceStatus.UNAVAILABLE_OFFLINE_FALLBACK,
        statusDetail: String = "Cloud AI offline — using verified KB v2.0 + Compatibility v3.0 RAG.",
        context: Context? = null,
        precomputedMatches: List<IssueRagMatch>? = null,
        isAmbiguousOverride: Boolean? = null,
        clarifyingQuestionsOverride: List<String>? = null,
        language: String = LanguageDetector.LANG_ENGLISH,
        sessionContext: TroubleshootingSessionContext = TroubleshootingSessionContext(),
        intentOverride: ConversationIntent? = null
    ): DoctorResponse {
        if (context != null) {
            runCatching { KnowledgeRepository.ensureLoadedSynchronously(context) }
        }
        val effectiveLanguage = LanguageDetector.detectResponseLanguage(userProblem, language)
        val intent = intentOverride ?: ConversationContextManager.classifyIntent(userProblem, sessionContext)
        val deviceLabel = "${vitals.brand} ${vitals.model}".trim().ifBlank { "Android Smartphone" }

        if (intent == ConversationIntent.CREATOR_IDENTITY) {
            val (dynamicReply, resolvedFacet) = CreatorIdentityKnowledge.buildDynamicResponse(
                userMessage = userProblem,
                language = effectiveLanguage,
                sessionContext = sessionContext
            )
            return DoctorResponse(
                replyText = dynamicReply,
                actions = emptyList(),
                repairPlan = null,
                autonomousBundle = null,
                aiStatus = AiServiceStatus.ONLINE_GEMINI,
                aiStatusDetail = "Assistant Ready • Creator Identity ($deviceLabel)",
                responseLanguage = effectiveLanguage,
                intentHandled = ConversationIntent.CREATOR_IDENTITY,
                creatorFacetDiscussed = resolvedFacet.topicKey
            )
        }

        if (intent == ConversationIntent.SMALL_TALK) {
            return DoctorResponse(
                replyText = ConversationContextManager.buildSmallTalkFallback(userProblem, effectiveLanguage, deviceLabel),
                actions = emptyList(),
                repairPlan = null,
                autonomousBundle = null,
                aiStatus = AiServiceStatus.ONLINE_GEMINI,
                aiStatusDetail = "Assistant Ready • Conversational Mode ($deviceLabel)",
                responseLanguage = effectiveLanguage,
                intentHandled = ConversationIntent.SMALL_TALK
            )
        }

        if (intent == ConversationIntent.DEVICE_STATUS_QUERY) {
            return DoctorResponse(
                replyText = LocalizedDiagnosticFormatter.buildExactRequestedTelemetryReply(
                    query = userProblem,
                    vitals = vitals,
                    language = effectiveLanguage
                ),
                actions = emptyList(),
                repairPlan = null,
                autonomousBundle = null,
                aiStatus = AiServiceStatus.ONLINE_GEMINI,
                aiStatusDetail = "Verified Live Telemetry",
                responseLanguage = effectiveLanguage,
                intentHandled = ConversationIntent.DEVICE_STATUS_QUERY
            )
        }

        val effectiveQuery = when {
            intent == ConversationIntent.PROBLEM_CONFIRMATION && !sessionContext.lastSymptomQuery.isNullOrBlank() ->
                "${sessionContext.lastSymptomQuery} $userProblem".trim()
            (intent == ConversationIntent.FOLLOW_UP_NOT_FIXED || intent == ConversationIntent.CLARIFY_EXPLANATION) &&
                !sessionContext.lastSymptomQuery.isNullOrBlank() -> sessionContext.lastSymptomQuery
            (intent == ConversationIntent.FOLLOW_UP_NOT_FIXED || intent == ConversationIntent.CLARIFY_EXPLANATION) &&
                !sessionContext.activeProblemId.isNullOrBlank() -> sessionContext.activeProblemId
            else -> userProblem
        }

        val outcome = if (precomputedMatches == null) {
            PlaybookRagRetriever.retrieveIssueOutcome(
                query = effectiveQuery,
                vitals = vitals,
                context = context,
                limit = 3
            )
        } else {
            RagRetrievalOutcome(
                matches = precomputedMatches,
                isAmbiguous = isAmbiguousOverride ?: precomputedMatches.isEmpty(),
                clarifyingQuestions = clarifyingQuestionsOverride.orEmpty()
            )
        }

        val isStage1Clarify = intent == ConversationIntent.PROBLEM_REPORT &&
            !ConversationContextManager.isDirectExecutionRequest(userProblem)

        val topIssueMatch = outcome.matches.firstOrNull()

        // STAGE 1: Initial problem report -> Ask focused clarifying questions FIRST (no solution wall, no vitals dump, no auto-fix options)
        if (isStage1Clarify || (outcome.isAmbiguous && topIssueMatch == null)) {
            return buildStage1ClarifyResponse(
                userProblem = userProblem,
                topIssueMatch = topIssueMatch,
                clarifyingQuestionsOverride = clarifyingQuestionsOverride.orEmpty().ifEmpty { outcome.clarifyingQuestions },
                effectiveLanguage = effectiveLanguage,
                status = status,
                statusDetail = statusDetail,
                intent = intent
            )
        }

        val unverified = LocalizedDiagnosticFormatter.buildUnverifiedAssumptions(vitals, oemProfile, effectiveLanguage)

        if (topIssueMatch != null) {
            val issue = topIssueMatch.issue
            val evidence = LocalizedDiagnosticFormatter.buildRelevantTelemetryEvidence(
                vitals = vitals,
                oemProfile = oemProfile,
                categoryNumber = issue.categoryNumber,
                language = effectiveLanguage
            )
            val baseActions = topIssueMatch.allowedActions.ifEmpty {
                issue.automaticActionIds.mapNotNull { SafeRepairRegistry.findAction(it) }.distinctBy { it.id }
            }
            val excludedIds = sessionContext.excludedActionIds
            val filteredActions = if (excludedIds.isNotEmpty()) {
                val remaining = baseActions.filter { it.id !in excludedIds }
                if (remaining.isNotEmpty()) {
                    remaining
                } else {
                    listOfNotNull(
                        com.example.data.repair.RepairVerificationEngine.selectNextSafeAlternative(
                            failedOrCurrentActionId = baseActions.firstOrNull()?.id ?: "",
                            playbook = null,
                            alreadyTriedActionIds = excludedIds,
                            issueId = issue.problemId
                        )
                    )
                }
            } else {
                baseActions
            }

            val allSolutionsHi = LocalizedDiagnosticFormatter.buildHindiFallbackSteps(issue, topIssueMatch.resolvedSettingsPath)
            val allSolutionsEn = issue.solutions.ifEmpty {
                listOf("Open ${topIssueMatch.resolvedSettingsPath} and verify settings safely.")
            }

            // Pick rotated/next untried step chunk on follow-up turns so user doesn't see identical instructions repeated
            val stepOffset = if (intent == ConversationIntent.FOLLOW_UP_NOT_FIXED) {
                (sessionContext.followUpStepOffset + 1).coerceAtLeast(1)
            } else {
                0
            }

            fun selectProgressedSteps(steps: List<String>): Pair<List<String>, Boolean> {
                if (steps.size <= 1 || stepOffset == 0) return steps to false
                val startIdx = (stepOffset * 2) % steps.size
                val remaining = steps.drop(stepOffset * 2)
                return if (remaining.isNotEmpty()) {
                    remaining to false
                } else {
                    listOf(steps[startIdx]) to true
                }
            }

            val reply = when {
                intent == ConversationIntent.CLARIFY_EXPLANATION -> {
                    when (effectiveLanguage) {
                        LanguageDetector.LANG_HINDI -> {
                            val hiTitle = LocalizedDiagnosticFormatter.buildHindiIssueSummaryTitle(issue)
                            val simpleSteps = allSolutionsHi.take(2)
                            """
बिल्कुल, मैं **"$hiTitle"** को आसान शब्दों में समझाता हूँ:

1. पहला आसान काम: ${simpleSteps.firstOrNull() ?: topIssueMatch.resolvedSettingsPath}
${if (simpleSteps.size > 1) "2. दूसरा कदम: ${simpleSteps[1]}" else ""}

बताएं इनमें से किस चरण पर मदद चाहिए?
                            """.trimIndent()
                        }
                        LanguageDetector.LANG_HINGLISH -> {
                            val simpleSteps = allSolutionsEn.take(2)
                            """
Bilkul! Main **"${issue.canonicalProblemName}"** ko simple language mein samjhata hoon:

1. Pehla aasan step: ${simpleSteps.firstOrNull() ?: topIssueMatch.resolvedSettingsPath}
${if (simpleSteps.size > 1) "2. Doosra step: ${simpleSteps[1]}" else ""}

Batayein, kya ab yeh step clear hua?
                            """.trimIndent()
                        }
                        else -> {
                            val simpleSteps = allSolutionsEn.take(2)
                            """
Of course! Let me explain **"${issue.canonicalProblemName}"** in simple steps:

1. Step 1: ${simpleSteps.firstOrNull() ?: topIssueMatch.resolvedSettingsPath}
${if (simpleSteps.size > 1) "2. Step 2: ${simpleSteps[1]}" else ""}

Tell me which part felt unclear and I will guide you step by step.
                            """.trimIndent()
                        }
                    }
                }
                intent == ConversationIntent.FOLLOW_UP_NOT_FIXED -> {
                    when (effectiveLanguage) {
                        LanguageDetector.LANG_HINDI -> {
                            val hiTitle = LocalizedDiagnosticFormatter.buildHindiIssueSummaryTitle(issue)
                            val (nextSteps, exhausted) = selectProgressedSteps(allSolutionsHi)
                            val nextAction = filteredActions.firstOrNull()?.let {
                                LocalizedDiagnosticFormatter.localizeAction(it, effectiveLanguage).title
                            }
                            buildString {
                                appendLine("कोई बात नहीं! इस बार हम **\"$hiTitle\"** के लिए अगला आसान तरीका आज़माते हैं:")
                                appendLine()
                                nextSteps.take(3).forEachIndexed { idx, step ->
                                    appendLine("${idx + 1}. $step")
                                }
                                if (nextAction != null) {
                                    appendLine()
                                    appendLine("• नीचे दिया नया विकल्प **$nextAction** भी चला सकते हैं।")
                                }
                                if (exhausted) {
                                    appendLine()
                                    append("• *नोट:* पिछले सॉफ्टवेयर कदमों से समाधान नहीं मिला, इसलिए सेफ मोड या अधिकृत सर्विस सेंटर में जांच सुरक्षित रहेगी।")
                                }
                            }.trim()
                        }
                        LanguageDetector.LANG_HINGLISH -> {
                            val (nextSteps, exhausted) = selectProgressedSteps(allSolutionsEn)
                            val nextAction = filteredActions.firstOrNull()?.let {
                                LocalizedDiagnosticFormatter.localizeAction(it, effectiveLanguage).title
                            }
                            buildString {
                                appendLine("Koi baat nahi! Is baar hum **\"${issue.canonicalProblemName}\"** ke liye agla easy step try karte hain:")
                                appendLine()
                                nextSteps.take(3).forEachIndexed { idx, step ->
                                    appendLine("${idx + 1}. $step")
                                }
                                if (nextAction != null) {
                                    appendLine()
                                    appendLine("• Neeche diya naya option **$nextAction** try karein.")
                                }
                                if (exhausted) {
                                    appendLine()
                                    append("• *Honest Note:* Pehle ke software steps se fix nahi hua, toh Safe Mode test ya service center inspection best rahega.")
                                }
                            }.trim()
                        }
                        else -> {
                            val (nextSteps, exhausted) = selectProgressedSteps(allSolutionsEn)
                            val nextAction = filteredActions.firstOrNull()?.title
                            buildString {
                                appendLine("No problem — since the earlier step didn't fix **\"${issue.canonicalProblemName}\"**, let's try the next practical step:")
                                appendLine()
                                nextSteps.take(3).forEachIndexed { idx, step ->
                                    appendLine("${idx + 1}. $step")
                                }
                                if (nextAction != null) {
                                    appendLine()
                                    appendLine("• Try the untried action below: **$nextAction**.")
                                }
                                if (exhausted) {
                                    appendLine()
                                    append("• *Honest Note:* Earlier software steps didn't resolve it, so Safe Mode testing or an authorized service check is recommended.")
                                }
                            }.trim()
                        }
                    }
                }
                else -> when (effectiveLanguage) {
                    LanguageDetector.LANG_HINDI -> {
                        val hiTitle = LocalizedDiagnosticFormatter.buildHindiIssueSummaryTitle(issue)
                        val hiSteps = allSolutionsHi.take(3)
                        """
पुष्टि के बाद मुख्य समाधान (**$hiTitle**):

${hiSteps.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")}

आप नीचे दिए सुरक्षित सुधार विकल्प की पुष्टि करके चला सकते हैं।
                        """.trimIndent()
                    }
                    LanguageDetector.LANG_HINGLISH -> {
                        val steps = allSolutionsEn.take(3)
                        """
Confirm hone ke baad yeh raha exact solution (**${issue.canonicalProblemName}**):

${steps.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")}

Neeche safe automatic fix ya settings option available hai — approve karke chala sakte hain.
                        """.trimIndent()
                    }
                    else -> {
                        val steps = allSolutionsEn.take(3)
                        """
Confirmed diagnosis: **${issue.canonicalProblemName}**

${steps.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")}

You can approve and run the safe repair card below, or open the guided settings step.
                        """.trimIndent()
                    }
                }
            }

            val plan = when (effectiveLanguage) {
                LanguageDetector.LANG_HINDI -> RepairPlan(
                    playbookId = issue.problemId,
                    problemTitle = LocalizedDiagnosticFormatter.buildHindiIssueSummaryTitle(issue),
                    confidenceLevel = if (topIssueMatch.score >= 20) "उच्च (सत्यापित ज्ञानकोश)" else "मध्यम (टेलीमेट्री + ज्ञानकोश)",
                    confirmedEvidence = evidence,
                    possibleCauses = LocalizedDiagnosticFormatter.localizeHindiPossibleCauses(issue),
                    diagnosticQuestions = LocalizedDiagnosticFormatter.localizeHindiQuestions(issue),
                    unverifiedAssumptions = unverified,
                    hardwareFaultIndicators = LocalizedDiagnosticFormatter.localizeHindiHardwareIndicators(issue),
                    escalationInstructions = "यदि सुरक्षित चरणों से समस्या ठीक न हो, तो सेफ मोड में जांचें या अधिकृत सेवा केंद्र से संपर्क करें।",
                    verificationMethod = "हर कार्य से पहले और बाद की टेलीमेट्री तुलना देखें तथा परिणाम की पुष्टि करें।",
                    matchedIssueId = issue.problemId,
                    sourceCitation = "${issue.sourcePdf} (पृ.${issue.sourcePage}) • v${issue.version}",
                    severityLabel = issue.severity,
                    riskTierLabel = issue.riskTier,
                    coverageTierLabel = "${oemProfile.coverageTier.code} (${oemProfile.oemName})",
                    oemResolvedPath = topIssueMatch.resolvedSettingsPath,
                    relatedOverlapIds = issue.relatedOverlaps
                )
                else -> RepairPlan(
                    playbookId = issue.problemId,
                    problemTitle = "${issue.problemId}: ${issue.canonicalProblemName}",
                    confidenceLevel = if (topIssueMatch.score >= 20) "High (Exact KB Match)" else "Medium (KB + Telemetry)",
                    confirmedEvidence = evidence,
                    possibleCauses = issue.possibleCauses,
                    diagnosticQuestions = issue.diagnosticQuestions,
                    unverifiedAssumptions = unverified,
                    hardwareFaultIndicators = issue.hardwareIndicators,
                    escalationInstructions = issue.escalation.joinToString(" "),
                    verificationMethod = issue.verification.joinToString(" "),
                    matchedIssueId = issue.problemId,
                    sourceCitation = "${issue.sourcePdf} (p.${issue.sourcePage}) • ${issue.verificationStatus} v${issue.version}",
                    severityLabel = issue.severity,
                    riskTierLabel = issue.riskTier,
                    coverageTierLabel = "${oemProfile.coverageTier.code} (${oemProfile.oemName})",
                    oemResolvedPath = topIssueMatch.resolvedSettingsPath,
                    relatedOverlapIds = issue.relatedOverlaps
                )
            }

            val bundle = AutonomousRepairOrchestrator.buildBundle(
                context = context,
                userProblem = effectiveQuery,
                vitals = vitals,
                recommendedActions = filteredActions,
                repairPlan = plan,
                oemProfile = oemProfile,
                language = effectiveLanguage
            )

            return DoctorResponse(
                replyText = reply,
                actions = filteredActions,
                repairPlan = plan,
                autonomousBundle = bundle,
                aiStatus = status,
                aiStatusDetail = statusDetail,
                responseLanguage = effectiveLanguage,
                matchedProblemId = issue.problemId,
                matchedProblemTitle = issue.canonicalProblemName,
                matchedCategory = issue.categoryName,
                intentHandled = intent
            )
        }

        val matches = PlaybookRagRetriever.retrieveRelevantPlaybooks(effectiveQuery, vitals, limit = 1)
        val topPlaybook = matches.first().playbook
        val evidence = LocalizedDiagnosticFormatter.buildRelevantTelemetryEvidence(
            vitals = vitals,
            oemProfile = oemProfile,
            categoryNumber = null,
            language = effectiveLanguage
        )
        val rawPbActions = topPlaybook.automaticActionIds.mapNotNull { SafeRepairRegistry.findAction(it) }.distinctBy { it.id }
        val excludedIds = sessionContext.excludedActionIds
        val actions = if (excludedIds.isNotEmpty()) {
            rawPbActions.filter { it.id !in excludedIds }.ifEmpty {
                listOfNotNull(
                    com.example.data.repair.RepairVerificationEngine.selectNextSafeAlternative(
                        failedOrCurrentActionId = rawPbActions.firstOrNull()?.id ?: "",
                        playbook = topPlaybook,
                        alreadyTriedActionIds = excludedIds
                    )
                )
            }
        } else {
            rawPbActions
        }
        val oemPath = topPlaybook.oemSettingsPathResolver(oemProfile)
        val reply = when (effectiveLanguage) {
            LanguageDetector.LANG_HINDI -> "**${topPlaybook.problemTitle}**\n• **सेटिंग्स पथ:** `$oemPath`\n\n" +
                topPlaybook.stepByStepSolution.take(3).mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
            LanguageDetector.LANG_HINGLISH -> "**${topPlaybook.problemTitle}**\n• **Settings Path:** `$oemPath`\n\n" +
                topPlaybook.stepByStepSolution.take(3).mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
            else -> "**${topPlaybook.problemTitle}**\n• **Settings Path:** `$oemPath`\n\n" +
                topPlaybook.stepByStepSolution.take(3).mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        }
        val plan = RepairPlan(
            playbookId = topPlaybook.id,
            problemTitle = topPlaybook.problemTitle,
            confidenceLevel = "Medium (Offline Playbook)",
            confirmedEvidence = evidence,
            possibleCauses = topPlaybook.possibleCauses,
            diagnosticQuestions = topPlaybook.diagnosticQuestions,
            unverifiedAssumptions = unverified,
            hardwareFaultIndicators = topPlaybook.hardwareFaultIndicators,
            escalationInstructions = topPlaybook.escalationInstructions,
            verificationMethod = topPlaybook.verificationMethod
        )
        val fallbackBundle = AutonomousRepairOrchestrator.buildBundle(
            context = context,
            userProblem = effectiveQuery,
            vitals = vitals,
            recommendedActions = actions,
            repairPlan = plan,
            oemProfile = oemProfile,
            language = effectiveLanguage
        )
        return DoctorResponse(
            replyText = reply,
            actions = actions,
            repairPlan = plan,
            autonomousBundle = fallbackBundle,
            aiStatus = status,
            aiStatusDetail = statusDetail,
            responseLanguage = effectiveLanguage,
            matchedProblemId = topPlaybook.id,
            matchedProblemTitle = topPlaybook.problemTitle,
            intentHandled = intent
        )
    }

    private fun buildStage1ClarifyResponse(
        userProblem: String,
        topIssueMatch: IssueRagMatch?,
        clarifyingQuestionsOverride: List<String>,
        effectiveLanguage: String,
        status: AiServiceStatus,
        statusDetail: String,
        intent: ConversationIntent
    ): DoctorResponse {
        val issue = topIssueMatch?.issue
        val questions: List<String> = when (effectiveLanguage) {
            LanguageDetector.LANG_HINDI -> {
                if (issue != null) {
                    LocalizedDiagnosticFormatter.localizeHindiQuestions(issue).take(3)
                } else {
                    listOf(
                        "यह समस्या कब से आ रही है — क्या किसी अपडेट या नए ऐप के बाद शुरू हुई?",
                        "क्या यह दिक्कत हमेशा होती है या किसी खास समय (जैसे चार्जिंग, गेमिंग या कॉल पर)?",
                        "कृपया थोड़ा और बताएं कि स्क्रीन या फोन पर ठीक क्या दिखाई देता है?"
                    )
                }
            }
            LanguageDetector.LANG_HINGLISH -> {
                when (issue?.categoryNumber) {
                    5 -> listOf(
                        "Kya battery screen off hone par bhi jaldi girti hai, ya sirf kisi specific app ya gaming ke time?",
                        "Kya aap original charger aur cable use kar rahe hain?",
                        "Yeh problem kab se aa rahi hai — kisi update ke baad se?"
                    )
                    27 -> listOf(
                        "Phone sabse zyada kab garam hota hai — charging ke time, gaming mein, ya normal use mein?",
                        "Kya aapne cover hata kar check kiya ki kis hisse mein zyada heat lag rahi hai?"
                    )
                    7, 26 -> listOf(
                        "Kya yeh dikkat sirf ek Wi-Fi par hai ya mobile data / SIM par bhi internet slow hai?",
                        "Kya usi Wi-Fi par doosre phone mein internet sahi chal raha hai?"
                    )
                    2, 4, 11 -> listOf(
                        "Kya phone poora slow/hang hota hai ya koi ek specific app baar-baar rukta hai?",
                        "Kya restart karne ke baad thodi der sahi chalta hai?"
                    )
                    8 -> listOf(
                        "Kya screen par koi purana tempered glass laga hai ya charging ke time touch galat kaam karta hai?",
                        "Screen ka koi ek hissa respond nahi kar raha ya poori display mein dikkat hai?"
                    )
                    9 -> listOf(
                        "Kya yeh awaaz ki dikkat call ke earpiece mein hai, loudspeaker mein, ya Bluetooth par?",
                        "Kya phone restart ya volume full karne par thoda fark padta hai?"
                    )
                    else -> listOf(
                        "Yeh problem kab se shuru hui — kya kisi naye app ya system update ke baad se?",
                        "Kya yeh har waqt hota hai ya kisi specific situation (charging, gaming, ya app open karne) mein?",
                        "Phone mein exact kya behavior dikhta hai, thoda detail batayein?"
                    )
                }
            }
            else -> {
                val kbQuestions = clarifyingQuestionsOverride.ifEmpty {
                    issue?.diagnosticQuestions.orEmpty()
                }.take(3)
                kbQuestions.ifEmpty {
                    listOf(
                        "When did this start, and did it begin after an update, drop, or new app install?",
                        "Does it happen all the time or only during a specific activity (such as charging, gaming, or using one app)?",
                        "Could you confirm the exact behavior you see so I diagnose the right cause first?"
                    )
                }
            }
        }

        val replyText = when (effectiveLanguage) {
            LanguageDetector.LANG_HINDI -> buildString {
                appendLine("सही समस्या की पुष्टि करने के लिए कृपया इन सवालों के जवाब दें:")
                appendLine()
                questions.forEachIndexed { idx, q ->
                    appendLine("${idx + 1}. $q")
                }
                appendLine()
                append("आपके जवाब के बाद मैं सटीक कारण और सुरक्षित समाधान बताऊंगा।")
            }.trim()

            LanguageDetector.LANG_HINGLISH -> buildString {
                appendLine("Asli problem confirm karne ke liye pehle in 2-3 sawalon ka jawab batayein:")
                appendLine()
                questions.forEachIndexed { idx, q ->
                    appendLine("${idx + 1}. $q")
                }
                appendLine()
                append("Aap confirm karenge tab main exact solution aur safe repair option doonga.")
            }.trim()

            else -> buildString {
                appendLine("Before jumping to fixes, let me confirm what's happening:")
                appendLine()
                questions.forEachIndexed { idx, q ->
                    appendLine("${idx + 1}. $q")
                }
                appendLine()
                append("Reply with those details and I'll pinpoint the exact cause and safe repair.")
            }.trim()
        }

        return DoctorResponse(
            replyText = replyText,
            actions = emptyList(),
            repairPlan = null,
            autonomousBundle = null,
            aiStatus = status,
            aiStatusDetail = statusDetail,
            responseLanguage = effectiveLanguage,
            matchedProblemId = issue?.problemId ?: "CLARIFY-REQUIRED",
            matchedProblemTitle = issue?.canonicalProblemName,
            matchedCategory = issue?.categoryName,
            intentHandled = intent
        )
    }

    private fun jsonArrayToList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { idx ->
            array.optString(idx).takeIf { it.isNotBlank() }
        }
    }
}
