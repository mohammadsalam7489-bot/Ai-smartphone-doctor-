package com.example.data.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DailyGreetingTracker {
    private const val PREF_NAME = "ai_doctor_session"
    private const val KEY_LAST_NAMASTE_DATE = "last_namaste_date"

    private fun todayDateString(nowMs: Long = System.currentTimeMillis()): String {
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
    }

    fun canEmitNamasteToday(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val lastDate = prefs.getString(KEY_LAST_NAMASTE_DATE, null)
        return lastDate != todayDateString(nowMs)
    }

    fun markNamasteEmittedToday(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LAST_NAMASTE_DATE, todayDateString(nowMs)).apply()
    }

    fun consumeDailyNamasteToday(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!canEmitNamasteToday(context, nowMs)) return false
        markNamasteEmittedToday(context, nowMs)
        return true
    }
}

enum class ConversationIntent {
    SMALL_TALK,
    CREATOR_IDENTITY,
    DEVICE_STATUS_QUERY,
    PROBLEM_CONFIRMATION,
    CLARIFY_EXPLANATION,
    FOLLOW_UP_NOT_FIXED,
    PROBLEM_REPORT
}

enum class TelemetryMetricType {
    BATTERY,
    STORAGE,
    RAM,
    TEMPERATURE,
    NETWORK,
    OVERALL_VITALS
}

data class TroubleshootingSessionContext(
    val activeProblemId: String? = null,
    val activeProblemTitle: String? = null,
    val activeCategory: String? = null,
    val lastSymptomQuery: String? = null,
    val attemptedActionIds: Set<String> = emptySet(),
    val failedActionIds: Set<String> = emptySet(),
    val succeededActionIds: Set<String> = emptySet(),
    val lastAssistantSummary: String? = null,
    val followUpStepOffset: Int = 0,
    val awaitingClarification: Boolean = false,
    val clarifyingTurnCount: Int = 0,
    val isCreatorConversationActive: Boolean = false,
    val creatorTopicsDiscussed: Set<String> = emptySet(),
    val creatorTurnCount: Int = 0,
    val lastCreatorFacet: String? = null
) {
    val hasActiveProblem: Boolean
        get() = !activeProblemId.isNullOrBlank() || !lastSymptomQuery.isNullOrBlank()

    val excludedActionIds: Set<String>
        get() = attemptedActionIds + failedActionIds

    fun toJsonString(): String = JSONObject().apply {
        put("activeProblemId", activeProblemId ?: "")
        put("activeProblemTitle", activeProblemTitle ?: "")
        put("activeCategory", activeCategory ?: "")
        put("lastSymptomQuery", lastSymptomQuery ?: "")
        put("attemptedActionIds", JSONArray(attemptedActionIds.toList()))
        put("failedActionIds", JSONArray(failedActionIds.toList()))
        put("succeededActionIds", JSONArray(succeededActionIds.toList()))
        put("lastAssistantSummary", (lastAssistantSummary ?: "").take(600))
        put("followUpStepOffset", followUpStepOffset)
        put("awaitingClarification", awaitingClarification)
        put("clarifyingTurnCount", clarifyingTurnCount)
        put("isCreatorConversationActive", isCreatorConversationActive)
        put("creatorTopicsDiscussed", JSONArray(creatorTopicsDiscussed.toList()))
        put("creatorTurnCount", creatorTurnCount)
        put("lastCreatorFacet", lastCreatorFacet ?: "")
    }.toString()

    companion object {
        fun fromJsonString(raw: String?): TroubleshootingSessionContext {
            if (raw.isNullOrBlank()) return TroubleshootingSessionContext()
            return runCatching {
                val obj = JSONObject(raw)
                TroubleshootingSessionContext(
                    activeProblemId = obj.optString("activeProblemId").takeIf { it.isNotBlank() },
                    activeProblemTitle = obj.optString("activeProblemTitle").takeIf { it.isNotBlank() },
                    activeCategory = obj.optString("activeCategory").takeIf { it.isNotBlank() },
                    lastSymptomQuery = obj.optString("lastSymptomQuery").takeIf { it.isNotBlank() },
                    attemptedActionIds = jsonArrayToSet(obj.optJSONArray("attemptedActionIds")),
                    failedActionIds = jsonArrayToSet(obj.optJSONArray("failedActionIds")),
                    succeededActionIds = jsonArrayToSet(obj.optJSONArray("succeededActionIds")),
                    lastAssistantSummary = obj.optString("lastAssistantSummary").takeIf { it.isNotBlank() },
                    followUpStepOffset = obj.optInt("followUpStepOffset", 0),
                    awaitingClarification = obj.optBoolean("awaitingClarification", false),
                    clarifyingTurnCount = obj.optInt("clarifyingTurnCount", 0),
                    isCreatorConversationActive = obj.optBoolean("isCreatorConversationActive", false),
                    creatorTopicsDiscussed = jsonArrayToSet(obj.optJSONArray("creatorTopicsDiscussed")),
                    creatorTurnCount = obj.optInt("creatorTurnCount", 0),
                    lastCreatorFacet = obj.optString("lastCreatorFacet").takeIf { it.isNotBlank() }
                )
            }.getOrDefault(TroubleshootingSessionContext())
        }

        private fun jsonArrayToSet(arr: JSONArray?): Set<String> {
            if (arr == null) return emptySet()
            return buildSet {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
        }
    }
}

object ConversationContextManager {

    private val symptomKeywords = setOf(
        "battery", "battry", "bettry", "batery", "betry",
        "charge", "charging", "drain", "heat", "heating", "overheat", "hot", "garam",
        "hang", "slow", "lag", "freeze", "stuck", "crash", "restart", "reboot",
        "wifi", "wi-fi", "internet", "network", "data", "sim", "signal", "bluetooth", "hotspot", "dns",
        "speaker", "sound", "audio", "mic", "microphone", "aawaz", "awaz", "awaaz", "volume", "earpiece",
        "screen", "display", "touch", "brightness", "flicker", "pixel", "black",
        "storage", "space", "memory", "ram", "full", "cache", "update", "app", "camera",
        "gps", "location", "sensor", "fingerprint", "face", "notification", "call",
        "बैटरी", "चार्ज", "गर्म", "हीटिंग", "हैंंग", "धीमा", "लैग", "वाई-फाई", "इंटरनेट", "नेटवर्क",
        "स्पीकर", "आवाज़", "स्क्रीन", "टच", "स्टोरेज", "मेमोरी", "रैम", "ब्लूटूथ", "कैमरा", "ऐप"
    )

    private val problemMalfunctionIndicators = setOf(
        "drain", "draining", "fast", "jaldi", "jldi", "khatam", "khtm", "kharab", "kharaab",
        "slow", "hang", "lag", "freeze", "stuck", "crash", "crashing", "restart", "reboot",
        "issue", "problem", "dikkat", "samasya", "pareshani", "error", "bug", "fail", "failing",
        "broken", "dead", "swollen", "bulge", "overheat", "heating", "hot",
        "nahi", "nhi", "not working", "doesn't", "doesnt", "won't", "wont", "unable",
        "fix", "repair", "solve", "clean", "clear", "full", "low", "drop", "dropping",
        "गर्म", "खराब", "जल्दी", "खत्म", "दिक्कत", "समस्या", "नहीं", "क्रैश", "धीमा", "भरा", "कम"
    )

    private val statusQuestionCues = setOf(
        "kitni", "kitna", "kitne", "kya", "kaisa", "kaisi", "bacha", "bache", "baki", "khali", "free",
        "percentage", "percent", "level", "status", "health", "check", "batao", "bataiye", "bata", "btay", "batay",
        "how much", "what is", "whats", "what's", "tell me", "show me", "current", "remaining",
        "कितनी", "कितना", "कितने", "क्या", "कैसी", "कैसा", "बचा", "खाली", "बताओ", "बताएं", "बताइए", "स्थिति", "प्रतिशत"
    )

    private val clarifyPhrases = listOf(
        "don't understand", "dont understand", "do not understand", "did not understand", "didn't understand",
        "explain again", "explain that again", "can you explain", "simpler", "simple words", "easier way to understand",
        "what do you mean", "confused", "samajh nahi", "samajh nhi", "samajh me nahi", "samajh mein nahi",
        "samajh na aaya", "samjhao", "dobara samjhao", "phir se batao", "aasan bhasha", "simple mein",
        "समझ नहीं", "समझ में नहीं", "फिर से बताएं", "फिर से समझाएं", "दोबारा समझाएं", "आसान भाषा", "सरल शब्दों"
    )

    private val followUpNotFixedPhrases = listOf(
        "not fixed", "still not", "didn't fix", "did not fix", "didn't work", "did not work", "does not work",
        "doesn't work", "still happening", "still having", "same issue", "same problem", "still slow",
        "another solution", "other solution", "next solution", "any other way", "easier solution", "easy solution",
        "tried it", "i tried", "maine try kiya", "maine try kia", "try kiya", "try kia", "kiya lekin", "kiya par",
        "fix nahi", "fix nhi", "nahi hua", "nhi hua", "theek nahi", "thik nahi", "theek nhi",
        "abhi bhi", "ab bhi", "kaam nahi kiya", "kam nahi kiya", "kaam nhi", "koi aur", "aur easy",
        "नहीं हुआ", "ठीक नहीं हुआ", "अभी भी", "कोई और", "आसान तरीका", "आसान उपाय", "काम नहीं", "कोशिश की"
    )

    private val pureGreetingTokens = setOf(
        "hello", "hi", "hey", "namaste", "hii", "hlo", "hola",
        "thanks", "thank", "shukriya", "dhanyawad", "dhanyavad",
        "bye", "goodbye"
    )

    private val smallTalkTokens = pureGreetingTokens + setOf(
        "ok", "okay", "cool", "great", "awesome", "nice", "alright"
    )

    private val smallTalkPhrases = listOf(
        "how are you", "how r u", "what are you doing", "what r u doing", "who are you",
        "what can you do", "good morning", "good afternoon", "good evening", "good night",
        "thank you", "thanks a lot", "thx", "kaise ho", "kya haal", "kya kar rahe", "kya kar rhe",
        "aap kaun", "kaun ho", "आप कैसे", "कैसे हैं", "क्या कर रहे", "धन्यवाद", "शुक्रिया", "नमस्ते"
    )

    fun extractRequestedMetrics(query: String): Set<TelemetryMetricType> {
        val lower = query.lowercase()
        val metrics = mutableSetOf<TelemetryMetricType>()
        if (listOf("battery", "battry", "bettry", "batery", "betry", "charging", "charge", "बैटरी", "चार्ज").any { lower.contains(it) }) {
            metrics += TelemetryMetricType.BATTERY
        }
        if (listOf("storage", "space", "disk", "स्टोरेज", "जगह").any { lower.contains(it) }) {
            metrics += TelemetryMetricType.STORAGE
        }
        if (listOf("ram", "memory", "रैम", "मेमोरी").any { lower.contains(it) }) {
            metrics += TelemetryMetricType.RAM
        }
        if (listOf("temperature", "temp", "thermal", "तापमान", "गर्मी").any { lower.contains(it) }) {
            metrics += TelemetryMetricType.TEMPERATURE
        }
        if (listOf("wifi", "wi-fi", "network", "internet", "net ", "वाई-फाई", "नेटवर्क", "इंटरनेट").any { lower.contains(it) }) {
            metrics += TelemetryMetricType.NETWORK
        }
        if (listOf("vitals", "health score", "full status", "hardware condition", "all status", "टेलीमेट्री").any { lower.contains(it) }) {
            metrics += TelemetryMetricType.OVERALL_VITALS
        }
        return metrics
    }

    fun isDeviceStatusQuery(userMessage: String): Boolean {
        val lower = userMessage.trim().lowercase()
        if (lower.isEmpty()) return false
        val tokens = lower
            .replace(Regex("[^a-z0-9\\u0900-\\u097F\\s'-]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }

        val metrics = extractRequestedMetrics(lower)
        if (metrics.isEmpty()) return false

        // Explicit full-vitals share chip/button is an analysis request unless it's a pure metric question
        if (lower.contains("inspect") || lower.contains("comprehensive") || lower.contains("diagnosis")) {
            return false
        }

        val hasMalfunctionWord = tokens.any { it in problemMalfunctionIndicators } ||
            listOf("not working", "not charging", "too fast", "too slow", "keeps stopping", "jaldi khatam").any { lower.contains(it) }
        if (hasMalfunctionWord) return false

        val hasQuestionCue = tokens.any { it in statusQuestionCues } ||
            listOf("how much", "what is", "whats", "what's", "tell me", "show me").any { lower.contains(it) } ||
            lower.endsWith("?")

        return hasQuestionCue
    }

    fun isDirectExecutionRequest(userMessage: String): Boolean {
        val lower = userMessage.trim().lowercase()
        if (lower.isEmpty()) return false
        return listOf(
            "auto-fix", "auto fix", "autofix", "run fix", "scan and fix",
            "comprehensive hardware health diagnosis", "संपूर्ण जाँच", "ऑटो-फ़िक्स", "ऑटो फिक्स",
            "audio test passed", "audio test failed",
            "vibration motor test passed", "vibration motor test failed",
            "dead pixel test complete",
            "ऑडियो परीक्षण", "वाइब्रेशन मोटर परीक्षण", "पिक्सेल परीक्षण"
        ).any { lower.contains(it) } || Regex("\\bAND-\\d{2}-\\d{3}\\b", RegexOption.IGNORE_CASE).containsMatchIn(userMessage)
    }

    fun classifyIntent(
        userMessage: String,
        sessionContext: TroubleshootingSessionContext = TroubleshootingSessionContext()
    ): ConversationIntent {
        val text = userMessage.trim()
        if (text.isEmpty()) return ConversationIntent.SMALL_TALK

        val lower = text.lowercase()
        val tokens = lower
            .replace(Regex("[^a-z0-9\\u0900-\\u097F\\s'-]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }

        val containsHardwareSymptom = tokens.any { it in symptomKeywords } ||
            symptomKeywords.any { kw -> kw.length >= 4 && lower.contains(kw) }

        if (CreatorIdentityKnowledge.isCreatorIdentityQuery(text, sessionContext, containsHardwareSymptom)) {
            return ConversationIntent.CREATOR_IDENTITY
        }

        if (isDeviceStatusQuery(text)) {
            return ConversationIntent.DEVICE_STATUS_QUERY
        }

        if (clarifyPhrases.any { lower.contains(it) }) {
            return ConversationIntent.CLARIFY_EXPLANATION
        }

        if (followUpNotFixedPhrases.any { lower.contains(it) }) {
            return ConversationIntent.FOLLOW_UP_NOT_FIXED
        }

        // Pure greetings/thanks/goodbyes always stay SMALL_TALK
        val isSmallTalkPhrase = smallTalkPhrases.any { lower.contains(it) }
        val isPureGreeting = tokens.size <= 5 && tokens.any { it in pureGreetingTokens }
        if (!containsHardwareSymptom && (isSmallTalkPhrase || isPureGreeting)) {
            return ConversationIntent.SMALL_TALK
        }

        // When we previously asked Stage-1 clarifying questions, treat the user's answer
        // (including "ok", "haan", "yes", "gaming me hota hai", "charge karte time") as PROBLEM_CONFIRMATION!
        if (sessionContext.awaitingClarification && sessionContext.hasActiveProblem) {
            return ConversationIntent.PROBLEM_CONFIRMATION
        }

        if (!containsHardwareSymptom) {
            val isShortAckOrGreeting = tokens.size <= 5 && tokens.any { it in smallTalkTokens }
            if (isShortAckOrGreeting) {
                return ConversationIntent.SMALL_TALK
            }
        }

        // If user replies concisely ("yes", "no") while an active solved/ongoing issue exists, treat as problem follow-up
        if (!containsHardwareSymptom && sessionContext.hasActiveProblem &&
            (lower == "yes" || lower == "no" || lower == "haan" || lower == "nahi" || lower == "हाँ" || lower == "नहीं")
        ) {
            return ConversationIntent.FOLLOW_UP_NOT_FIXED
        }

        return ConversationIntent.PROBLEM_REPORT
    }

    fun buildSmallTalkFallback(
        userMessage: String,
        language: String,
        deviceLabel: String
    ): String {
        return when (language) {
            LanguageDetector.LANG_HINDI ->
                "कृपया बताएं कि आपके फोन में क्या समस्या आ रही है, ताकि मैं उसकी सही जांच और समाधान कर सकूं।"
            LanguageDetector.LANG_HINGLISH ->
                "Batayein aapke phone mein kya problem aa rahi hai, taaki main sahi check karke solution de sakoon."
            else ->
                "Tell me what problem is happening on your phone so I can diagnose and repair it."
        }
    }
}
