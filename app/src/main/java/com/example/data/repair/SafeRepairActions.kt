package com.example.data.repair

import android.app.ActivityManager
import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.example.BuildConfig
import com.example.data.ai.LanguageDetector
import com.example.data.ai.LocalizedDiagnosticFormatter
import com.example.data.diagnostics.RealDeviceDiagnostics
import com.example.data.model.ActionType
import com.example.data.model.DoctorAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetAddress
import kotlin.math.max
import kotlin.math.roundToInt

data class ActionResult(
    val isSuccess: Boolean,
    val message: String,
    val executedAutomatically: Boolean = false,
    val openedSettingsScreen: Boolean = false,
    val requiresSpecialPermissionGrant: Boolean = false,
    val requiresUserConfirmationToVerify: Boolean = true,
    val measuredDetails: List<String> = emptyList(),
    val verifiedMetricImproved: Boolean = false
)

data class ReversibleStateSnapshot(
    val actionType: ActionType,
    val audioMode: Int? = null,
    val speakerphoneOn: Boolean? = null,
    val mediaVolume: Int? = null,
    val screenTimeoutMs: Int? = null,
    val screenBrightnessMode: Int? = null
)

object SafeRepairActions {

    fun captureReversibleSnapshot(context: Context, actionType: ActionType): ReversibleStateSnapshot? {
        return when (actionType) {
            ActionType.FIX_AUDIO_ROUTING_AND_VOLUME -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
                @Suppress("DEPRECATION")
                ReversibleStateSnapshot(
                    actionType = actionType,
                    audioMode = am.mode,
                    speakerphoneOn = am.isSpeakerphoneOn,
                    mediaVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                )
            }
            ActionType.OPTIMIZE_DISPLAY_POWER_SAFE,
            ActionType.OPTIMIZE_SCREEN_TIMEOUT_SAFE -> {
                val beforeMs = runCatching {
                    Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 60_000)
                }.getOrDefault(60_000)
                val beforeMode = runCatching {
                    Settings.System.getInt(
                        context.contentResolver,
                        Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                    )
                }.getOrDefault(Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                ReversibleStateSnapshot(
                    actionType = actionType,
                    screenTimeoutMs = beforeMs,
                    screenBrightnessMode = beforeMode
                )
            }
            else -> null
        }
    }

    fun restoreReversibleSnapshot(
        context: Context,
        snapshot: ReversibleStateSnapshot,
        language: String = LanguageDetector.LANG_ENGLISH
    ): String? {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        return when (snapshot.actionType) {
            ActionType.FIX_AUDIO_ROUTING_AND_VOLUME -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
                runCatching {
                    snapshot.audioMode?.let { am.mode = it }
                    snapshot.speakerphoneOn?.let {
                        @Suppress("DEPRECATION")
                        am.isSpeakerphoneOn = it
                    }
                    snapshot.mediaVolume?.let { am.setStreamVolume(AudioManager.STREAM_MUSIC, it, 0) }
                    if (isHindi) {
                        "पिछली ऑडियो स्थिति सुरक्षित रूप से बहाल की गई (वॉल्यूम=${snapshot.mediaVolume}, मोड=${snapshot.audioMode})।"
                    } else {
                        "Restored previous audio state snapshot (vol=${snapshot.mediaVolume}, mode=${snapshot.audioMode})."
                    }
                }.getOrNull()
            }
            ActionType.OPTIMIZE_DISPLAY_POWER_SAFE,
            ActionType.OPTIMIZE_SCREEN_TIMEOUT_SAFE -> {
                runCatching {
                    if (!Settings.System.canWrite(context)) return null
                    snapshot.screenTimeoutMs?.let {
                        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, it)
                    }
                    snapshot.screenBrightnessMode?.let {
                        Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, it)
                    }
                    val sec = (snapshot.screenTimeoutMs ?: 60_000) / 1000
                    if (isHindi) {
                        "पिछली डिस्प्ले सेटिंग बहाल की गई (स्क्रीन समय=${sec}s)।"
                    } else {
                        "Restored previous display settings snapshot (timeout=${sec}s)."
                    }
                }.getOrNull()
            }
            else -> null
        }
    }

    suspend fun executeActionAsync(
        context: Context,
        action: DoctorAction,
        explicitDestructiveConfirmed: Boolean = false,
        canWriteOverride: Boolean? = null,
        language: String = LanguageDetector.LANG_ENGLISH
    ): ActionResult = withContext(Dispatchers.IO) {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        // Guard 1: Validate against SafeRepairRegistry
        if (!SafeRepairRegistry.isRegistered(action.id)) {
            return@withContext ActionResult(
                isSuccess = false,
                message = if (isHindi) {
                    "अवरुद्ध: कार्य '${action.id}' सत्यापित सुरक्षा रजिस्ट्री में नहीं है।"
                } else {
                    "Blocked: Action '${action.id}' is not in the verified SafeRepairRegistry."
                },
                requiresUserConfirmationToVerify = false
            )
        }

        // Guard 2: Destructive actions NEVER auto-execute and require explicit user confirmation
        if (action.isDestructive && !explicitDestructiveConfirmed) {
            val actionTitle = LocalizedDiagnosticFormatter.localizeAction(action, language).title
            return@withContext ActionResult(
                isSuccess = false,
                message = if (isHindi) {
                    "सुरक्षा कवच: '$actionTitle' के लिए बैकअप स्वीकृति और स्पष्ट पुष्टि आवश्यक है।"
                } else {
                    "Safety Guard: '${action.title}' requires explicit backup acknowledgment and confirmation."
                },
                requiresUserConfirmationToVerify = false
            )
        }

        when (action.actionType) {
            ActionType.CLEAR_APP_OWN_CACHE -> executeClearOwnAppCache(context, language)
            ActionType.REFRESH_NETWORK_SOCKET -> executeNetworkSocketRefresh(context, language)
            ActionType.OPTIMIZE_APP_MEMORY_AND_STATE -> executeMemoryAuditAndTrim(context, language)
            ActionType.FIX_AUDIO_ROUTING_AND_VOLUME -> executeFixAudioRoutingAndVolume(context, language)
            ActionType.AUDIT_AUDIO_ROUTING_AND_VOLUME -> executeAudioAudit(context, language)
            ActionType.AUDIT_THERMAL_AND_POWER_STATE -> executeThermalPowerAudit(context, language)
            ActionType.OPTIMIZE_DISPLAY_POWER_SAFE -> executeOptimizeDisplayPower(context, canWriteOverride, language)
            ActionType.OPTIMIZE_SCREEN_TIMEOUT_SAFE -> executeSafeScreenTimeout(context, canWriteOverride, language)
            ActionType.RUN_OWN_STORAGE_HOUSEKEEPING -> executeOwnStorageHousekeeping(context, language)
            ActionType.RUN_PRIVACY_RETENTION_CLEANUP -> executePrivacyRetentionCleanup(context, language)
            ActionType.SCHEDULE_PERIODIC_MAINTENANCE -> executeScheduleMaintenance(context, language)
            ActionType.RUN_AUDIO_TEST,
            ActionType.RUN_VIBRATION_TEST,
            ActionType.RUN_SCREEN_TEST,
            ActionType.RUN_NETWORK_TEST -> ActionResult(
                isSuccess = true,
                message = if (isHindi) "इन-ऐप हार्डवेयर परीक्षण शुरू किया गया।" else "In-app hardware diagnostic launched.",
                executedAutomatically = true,
                requiresUserConfirmationToVerify = true
            )
            else -> withContext(Dispatchers.Main) {
                executeSettingsIntent(context, action, language)
            }
        }
    }

    fun executeAction(
        context: Context,
        action: DoctorAction,
        explicitDestructiveConfirmed: Boolean = false,
        language: String = LanguageDetector.LANG_ENGLISH
    ): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        if (!SafeRepairRegistry.isRegistered(action.id)) {
            return ActionResult(
                false,
                if (isHindi) "अवरुद्ध: अपंजीकृत कार्य आईडी।" else "Blocked: Unregistered action ID."
            )
        }
        if (action.isDestructive && !explicitDestructiveConfirmed) {
            return ActionResult(
                false,
                if (isHindi) "सुरक्षा कवच: उच्च-जोखिम मार्गदर्शन के लिए स्पष्ट पुष्टि आवश्यक है।"
                else "Safety Guard: Explicit confirmation required for destructive guidance."
            )
        }
        return when (action.actionType) {
            ActionType.CLEAR_APP_OWN_CACHE -> executeClearOwnAppCache(context, language)
            ActionType.OPTIMIZE_APP_MEMORY_AND_STATE -> executeMemoryAuditAndTrim(context, language)
            ActionType.FIX_AUDIO_ROUTING_AND_VOLUME -> executeFixAudioRoutingAndVolume(context, language)
            ActionType.AUDIT_AUDIO_ROUTING_AND_VOLUME -> executeAudioAudit(context, language)
            ActionType.AUDIT_THERMAL_AND_POWER_STATE -> executeThermalPowerAudit(context, language)
            ActionType.OPTIMIZE_DISPLAY_POWER_SAFE -> executeOptimizeDisplayPower(context, language = language)
            ActionType.OPTIMIZE_SCREEN_TIMEOUT_SAFE -> executeSafeScreenTimeout(context, language = language)
            ActionType.RUN_OWN_STORAGE_HOUSEKEEPING -> executeOwnStorageHousekeeping(context, language)
            ActionType.RUN_PRIVACY_RETENTION_CLEANUP -> executePrivacyRetentionCleanup(context, language)
            ActionType.SCHEDULE_PERIODIC_MAINTENANCE -> executeScheduleMaintenance(context, language)
            ActionType.RUN_AUDIO_TEST,
            ActionType.RUN_VIBRATION_TEST,
            ActionType.RUN_SCREEN_TEST,
            ActionType.RUN_NETWORK_TEST -> ActionResult(
                isSuccess = true,
                message = if (isHindi) "इन-ऐप परीक्षण शुरू हुआ।" else "In-app diagnostic launched.",
                executedAutomatically = true
            )
            else -> executeSettingsIntent(context, action, language)
        }
    }

    private fun executeClearOwnAppCache(context: Context, language: String = LanguageDetector.LANG_ENGLISH): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        return try {
            val externalCache = runCatching { context.externalCacheDir }.getOrNull()
            val updatesDir = File(context.filesDir, "updates")

            val staleUpdateFiles = updatesDir.listFiles()?.filter { file ->
                file.isFile && (
                    file.name.endsWith(".tmp", ignoreCase = true) ||
                        (file.name.endsWith(".apk", ignoreCase = true) &&
                            !file.name.contains("-${BuildConfig.VERSION_CODE}.apk"))
                    )
            }.orEmpty()
            val staleBytesBefore = staleUpdateFiles.sumOf { it.length() }

            val cacheBefore = getDirSize(context.cacheDir) +
                getDirSize(context.codeCacheDir) +
                getDirSize(externalCache) +
                staleBytesBefore

            deleteDirContents(context.cacheDir)
            deleteDirContents(context.codeCacheDir)
            deleteDirContents(externalCache)
            staleUpdateFiles.forEach { runCatching { it.delete() } }

            val staleBytesAfter = staleUpdateFiles.filter { it.exists() }.sumOf { it.length() }
            val cacheAfter = getDirSize(context.cacheDir) +
                getDirSize(context.codeCacheDir) +
                getDirSize(externalCache) +
                staleBytesAfter

            val freed = (cacheBefore - cacheAfter).coerceAtLeast(0L)
            val beforeFmt = RealDeviceDiagnostics.formatBytes(cacheBefore)
            val afterFmt = RealDeviceDiagnostics.formatBytes(cacheAfter)
            val freedFmt = RealDeviceDiagnostics.formatBytes(freed)

            val details = if (isHindi) {
                listOf(
                    "सफ़ाई से पहले कैश व अस्थायी एपीके: $beforeFmt",
                    "सफ़ाई के बाद कैश व अस्थायी एपीके: $afterFmt",
                    "सटीक मुक्त स्थान: $freedFmt (${staleUpdateFiles.size} पुरानी अपडेट फ़ाइलें)",
                    "दायरा: केवल इस ऐप का कैश (एंड्रॉइड अन्य ऐप्स के कैश को अलग रखता है)।"
                )
            } else {
                listOf(
                    "Cache & temp APKs before: $beforeFmt",
                    "Cache & temp APKs after: $afterFmt",
                    "Exact space freed: $freedFmt (${staleUpdateFiles.size} obsolete update file(s))",
                    "Scope: Own app cache, external cache & stale update APKs (Android isolates 3rd-party app caches)."
                )
            }
            ActionResult(
                isSuccess = true,
                message = if (isHindi) {
                    "ऐप कैश और पुरानी अस्थायी फ़ाइलें साफ़ हुईं: $freedFmt मुक्त।"
                } else {
                    "Own app cache & stale update files purged: $freedFmt freed."
                },
                executedAutomatically = true,
                requiresUserConfirmationToVerify = false,
                measuredDetails = details,
                verifiedMetricImproved = freed > 0L
            )
        } catch (e: Exception) {
            ActionResult(
                false,
                if (isHindi) "कैश सफ़ाई विफल रही: ${e.localizedMessage}" else "Cache cleanup failed: ${e.localizedMessage}"
            )
        }
    }

    private suspend fun executeNetworkSocketRefresh(context: Context, language: String = LanguageDetector.LANG_ENGLISH): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val connManager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val activeNetwork = connManager?.activeNetwork
        val caps = connManager?.getNetworkCapabilities(activeNetwork)
        val hasInternet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val isCaptivePortal = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
        val linkProps = runCatching { connManager?.getLinkProperties(activeNetwork) }.getOrNull()
        val dnsServers = linkProps?.dnsServers?.joinToString { it.hostAddress ?: "?" }?.ifBlank {
            if (isHindi) "कोई नहीं" else "None"
        } ?: if (isHindi) "कोई नहीं" else "None"

        val dnsResolved = runCatching {
            val addrs = InetAddress.getAllByName("connectivitycheck.gstatic.com")
            addrs.isNotEmpty() to (addrs.firstOrNull()?.hostAddress ?: "resolved")
        }.getOrElse { false to (it.localizedMessage ?: "DNS lookup failed") }

        val primaryPing = RealDeviceDiagnostics.runNetworkPingTest("8.8.8.8", 53)
        val secondaryPing = RealDeviceDiagnostics.runNetworkPingTest("1.1.1.1", 53)

        val diagnosisNote = if (isHindi) {
            when {
                isCaptivePortal -> "कैप्टिव पोर्टल मिला (वाई-फाई राउटर लॉगिन / साइन-इन आवश्यक है)।"
                !hasInternet -> "कोई सक्रिय इंटरनेट कनेक्शन उपलब्ध नहीं है।"
                (primaryPing.isSuccess || secondaryPing.isSuccess) && !dnsResolved.first ->
                    "टीसीपी नेटवर्क पहुँच में है, लेकिन डीएनएस नाम समाधान विफल रहा (प्राइवेट डीएनएस जांचें)।"
                primaryPing.isSuccess || secondaryPing.isSuccess ->
                    "डीएनएस और टीसीपी नेटवर्क रूटिंग स्वस्थ है।"
                else -> "नेटवर्क सॉकेट हैंडशेक विफल रहा (ऑफ़लाइन या फ़ायरवॉल अवरोध)।"
            }
        } else {
            when {
                isCaptivePortal -> "Captive Portal detected (Wi-Fi router login / sign-in page required)."
                !hasInternet -> "No active internet transport detected."
                (primaryPing.isSuccess || secondaryPing.isSuccess) && !dnsResolved.first ->
                    "TCP reachable, but DNS hostname resolution failed (check Private DNS / router DNS)."
                primaryPing.isSuccess || secondaryPing.isSuccess ->
                    "DNS and TCP socket routing healthy."
                else -> "Socket handshake failed (offline, firewall, or blocked upstream)."
            }
        }

        val details = if (isHindi) {
            listOf(
                "इंटरनेट क्षमता: ${if (hasInternet) "हाँ" else "नहीं"} • ओएस सत्यापित: ${if (validated) "हाँ" else "नहीं"} • कैप्टिव पोर्टल: ${if (isCaptivePortal) "हाँ" else "नहीं"}",
                "सक्रिय डीएनएस सर्वर: $dnsServers",
                "डीएनएस जांच: ${if (dnsResolved.first) "सफल (${dnsResolved.second})" else "विफल (${dnsResolved.second})"}",
                "8.8.8.8 पिंग विलंबता: ${if (primaryPing.isSuccess) "${primaryPing.latencyMs}ms" else "विफल (${primaryPing.error})"}",
                "1.1.1.1 पिंग विलंबता: ${if (secondaryPing.isSuccess) "${secondaryPing.latencyMs}ms" else "विफल (${secondaryPing.error})"}",
                "निष्कर्ष: $diagnosisNote"
            )
        } else {
            listOf(
                "Internet Capability: $hasInternet • OS Validated: $validated • Captive Portal: $isCaptivePortal",
                "Active DNS Servers: $dnsServers",
                "DNS Resolution (connectivitycheck.gstatic.com): ${if (dnsResolved.first) "OK (${dnsResolved.second})" else "FAILED (${dnsResolved.second})"}",
                "8.8.8.8:53 RTT: ${if (primaryPing.isSuccess) "${primaryPing.latencyMs}ms" else "Failed (${primaryPing.error})"}",
                "1.1.1.1:53 RTT: ${if (secondaryPing.isSuccess) "${secondaryPing.latencyMs}ms" else "Failed (${secondaryPing.error})"}",
                "Diagnosis: $diagnosisNote"
            )
        }

        val anySuccess = primaryPing.isSuccess || secondaryPing.isSuccess
        val rtt = primaryPing.latencyMs.takeIf { primaryPing.isSuccess } ?: secondaryPing.latencyMs
        return ActionResult(
            isSuccess = anySuccess,
            message = if (anySuccess && !isCaptivePortal) {
                if (isHindi) {
                    "नेटवर्क सत्यापित (${rtt}ms पिंग • डीएनएस ${if (dnsResolved.first) "सक्रिय" else "विफल"})।"
                } else {
                    "Network verified (${rtt}ms RTT • DNS ${if (dnsResolved.first) "OK" else "FAIL"})."
                }
            } else {
                diagnosisNote
            },
            executedAutomatically = true,
            requiresUserConfirmationToVerify = !anySuccess || isCaptivePortal || !dnsResolved.first,
            measuredDetails = details,
            verifiedMetricImproved = anySuccess && dnsResolved.first && !isCaptivePortal
        )
    }

    private fun executeMemoryAuditAndTrim(context: Context, language: String = LanguageDetector.LANG_ENGLISH): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val beforeMem = ActivityManager.MemoryInfo()
        actManager?.getMemoryInfo(beforeMem)

        val rtBeforeFree = Runtime.getRuntime().freeMemory()
        System.gc()
        val rtAfterFree = Runtime.getRuntime().freeMemory()

        val afterMem = ActivityManager.MemoryInfo()
        actManager?.getMemoryInfo(afterMem)

        val exitSummary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && actManager != null) {
            runCatching {
                val exits = actManager.getHistoricalProcessExitReasons(context.packageName, 0, 2)
                if (exits.isEmpty()) {
                    if (isHindi) "इस ऐप में हाल के क्रैश: कोई नहीं" else "Own-app recent crashes: None"
                } else {
                    if (isHindi) "पिछला ऐप निकास कारण कोड=${exits.first().reason}"
                    else "Last exit reason code=${exits.first().reason} (${exits.first().description ?: "normal"})"
                }
            }.getOrDefault(if (isHindi) "ऐप क्रैश टेलीमेट्री उपलब्ध नहीं" else "Own-app crash telemetry unavailable")
        } else {
            if (isHindi) "ऐप क्रैश विवरण के लिए एंड्रॉइड 11+ आवश्यक है (अन्य ऐप्स के लॉग सुरक्षित हैं)"
            else "Own-app crash info requires Android 11+ (3rd-party crash logs sandboxed)"
        }

        val details = if (isHindi) {
            listOf(
                "सिस्टम खाली रैम: ${RealDeviceDiagnostics.formatBytes(beforeMem.availMem)} -> ${RealDeviceDiagnostics.formatBytes(afterMem.availMem)} / ${RealDeviceDiagnostics.formatBytes(afterMem.totalMem)}",
                "कम मेमोरी चेतावनी: ${if (afterMem.lowMemory) "सक्रिय" else "सामान्य"}",
                "ऐप रनटाइम मुक्त हीप: ${RealDeviceDiagnostics.formatBytes(rtBeforeFree)} -> ${RealDeviceDiagnostics.formatBytes(rtAfterFree)}",
                exitSummary,
                "एंड्रॉइड सैंडबॉक्सिंग: सुरक्षा के कारण कोई सामान्य ऐप अन्य ऐप्स को ज़बरदस्ती बंद नहीं कर सकता।"
            )
        } else {
            listOf(
                "System Free RAM: ${RealDeviceDiagnostics.formatBytes(beforeMem.availMem)} -> ${RealDeviceDiagnostics.formatBytes(afterMem.availMem)} / ${RealDeviceDiagnostics.formatBytes(afterMem.totalMem)}",
                "Low Memory Pressure Flag: ${afterMem.lowMemory}",
                "App Runtime Free Heap: ${RealDeviceDiagnostics.formatBytes(rtBeforeFree)} -> ${RealDeviceDiagnostics.formatBytes(rtAfterFree)}",
                exitSummary,
                "Android Sandboxing: Other apps' background processes cannot be silently force-stopped by user apps."
            )
        }

        val freedSystem = afterMem.availMem - beforeMem.availMem
        val heapImproved = rtAfterFree > rtBeforeFree

        return ActionResult(
            isSuccess = true,
            message = if (isHindi) {
                "मेमोरी जांच पूर्ण (${RealDeviceDiagnostics.formatBytes(afterMem.availMem)} रैम खाली, कम-मेमोरी=${if (afterMem.lowMemory) "हाँ" else "नहीं"})।"
            } else {
                "Memory audit complete (${RealDeviceDiagnostics.formatBytes(afterMem.availMem)} free RAM, LowMem=${afterMem.lowMemory})."
            },
            executedAutomatically = true,
            requiresUserConfirmationToVerify = false,
            measuredDetails = details,
            verifiedMetricImproved = freedSystem >= 1024 * 1024L || heapImproved
        )
    }

    private fun executeFixAudioRoutingAndVolume(context: Context, language: String = LanguageDetector.LANG_ENGLISH): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return ActionResult(
                false,
                if (isHindi) "ऑडियो मैनेजर सेवा उपलब्ध नहीं है।" else "AudioManager service unavailable."
            )

        val mediaMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val mediaCurBefore = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val mediaPctBefore = (mediaCurBefore * 100) / mediaMax
        val modeBefore = audioManager.mode
        val speakerBefore = audioManager.isSpeakerphoneOn
        val ringerMode = when (audioManager.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> if (isHindi) "साइलेंट" else "Silent"
            AudioManager.RINGER_MODE_VIBRATE -> if (isHindi) "वाइब्रेट" else "Vibrate"
            else -> if (isHindi) "सामान्य" else "Normal"
        }
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val isBtEnabled = runCatching { btManager?.adapter?.isEnabled == true }.getOrDefault(false)
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val dndAccess = runCatching { nm?.isNotificationPolicyAccessGranted == true }.getOrDefault(false)

        var routingChanged = false
        var volumeChanged = false
        var policyBlockNote: String? = null

        try {
            if (modeBefore == AudioManager.MODE_IN_COMMUNICATION || speakerBefore) {
                runCatching {
                    audioManager.mode = AudioManager.MODE_NORMAL
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = false
                }.onFailure {
                    policyBlockNote = if (isHindi) {
                        "ओएस नीति द्वारा ऑडियो रूटिंग रीसेट अवरुद्ध: ${it.localizedMessage}"
                    } else {
                        "Audio routing reset blocked by OS policy: ${it.localizedMessage}"
                    }
                }
            }

            if (mediaPctBefore < 35) {
                val targetVol = max(1, (mediaMax * 0.45f).roundToInt()).coerceAtMost(mediaMax)
                runCatching {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                }.onFailure {
                    policyBlockNote = if (isHindi) {
                        "डीएनडी/सिस्टम नीति द्वारा वॉल्यूम बदलाव अवरुद्ध: ${it.localizedMessage}"
                    } else {
                        "Volume adjustment blocked by OS/DND policy: ${it.localizedMessage}"
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching {
                audioManager.mode = modeBefore
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = speakerBefore
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, mediaCurBefore, 0)
            }
            return ActionResult(
                isSuccess = false,
                message = if (isHindi) {
                    "ऑडियो मरम्मत रोकी गई और पिछली स्थिति बहाल कर दी गई: ${t.localizedMessage}"
                } else {
                    "Audio repair aborted and previous audio state restored: ${t.localizedMessage}"
                },
                requiresUserConfirmationToVerify = false
            )
        }

        val mediaCurAfter = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val mediaPctAfter = (mediaCurAfter * 100) / mediaMax
        val modeAfter = audioManager.mode
        val speakerAfter = audioManager.isSpeakerphoneOn

        if (mediaCurAfter > mediaCurBefore) volumeChanged = true
        if (modeAfter != modeBefore || speakerAfter != speakerBefore) routingChanged = true

        runCatching { RealDeviceDiagnostics.playAudioDiagnosticBeep() }

        val details = buildList {
            if (isHindi) {
                add("मीडिया वॉल्यूम: $mediaPctBefore% -> $mediaPctAfter%")
                add("ऑडियो मोड: ${audioModeLabel(modeBefore)} -> ${audioModeLabel(modeAfter)} • स्पीकरफोन: $speakerBefore -> $speakerAfter")
                add("रिंगर मोड: $ringerMode (डीएनडी अनुमति: $dndAccess) • ब्लूटूथ सक्रिय: $isBtEnabled")
                if (policyBlockNote != null) add(policyBlockNote!!)
                add("587.33Hz स्पीकर सत्यापन ध्वनि बजाई गई।")
            } else {
                add("Media Volume: $mediaPctBefore% ($mediaCurBefore/$mediaMax) -> $mediaPctAfter% ($mediaCurAfter/$mediaMax)")
                add("Audio Mode: ${audioModeLabel(modeBefore)} -> ${audioModeLabel(modeAfter)} • Speakerphone: $speakerBefore -> $speakerAfter")
                add("Ringer Mode: $ringerMode (DND Policy Access: $dndAccess) • Bluetooth Active: $isBtEnabled")
                if (policyBlockNote != null) add(policyBlockNote!!)
                add("Played calibrated 587.33Hz speaker verification tone.")
            }
        }

        val summary = if (isHindi) {
            when {
                volumeChanged && routingChanged ->
                    "ऑडियो स्वतः ठीक हुआ: मीडिया वॉल्यूम ($mediaPctBefore% -> $mediaPctAfter%) बढ़ाया व रूटिंग सामान्य की।"
                volumeChanged ->
                    "ऑडियो स्वतः ठीक हुआ: मीडिया वॉल्यूम ($mediaPctBefore% -> $mediaPctAfter%) बढ़ाया व परीक्षण ध्वनि बजाई।"
                routingChanged ->
                    "ऑडियो रूटिंग सामान्य की गई और स्पीकर ध्वनि जांची गई (वॉल्यूम $mediaPctAfter%)।"
                else ->
                    "ऑडियो जांच पूर्ण (मीडिया $mediaPctAfter%, रिंगर $ringerMode) और परीक्षण ध्वनि बजाई गई।"
            }
        } else {
            when {
                volumeChanged && routingChanged ->
                    "Audio repaired automatically: raised Media Volume ($mediaPctBefore% -> $mediaPctAfter%) & reset routing to NORMAL."
                volumeChanged ->
                    "Audio repaired automatically: unmuted/raised Media Volume ($mediaPctBefore% -> $mediaPctAfter%) & played test tone."
                routingChanged ->
                    "Audio routing reset to MODE_NORMAL & verified speaker tone (Media Volume $mediaPctAfter%)."
                else ->
                    "Audio streams audited (Media $mediaPctAfter%, Ringer $ringerMode, BT=$isBtEnabled) & test tone played."
            }
        }

        return ActionResult(
            isSuccess = true,
            message = summary,
            executedAutomatically = true,
            requiresUserConfirmationToVerify = true,
            measuredDetails = details,
            verifiedMetricImproved = volumeChanged || routingChanged
        )
    }

    private fun executeAudioAudit(context: Context, language: String = LanguageDetector.LANG_ENGLISH): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return ActionResult(
                false,
                if (isHindi) "ऑडियो मैनेजर सेवा उपलब्ध नहीं है।" else "AudioManager service unavailable."
            )

        val mediaCur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val mediaMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val ringCur = audioManager.getStreamVolume(AudioManager.STREAM_RING)
        val ringMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_RING).coerceAtLeast(1)
        val callCur = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
        val callMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL).coerceAtLeast(1)
        val ringerMode = when (audioManager.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> if (isHindi) "साइलेंट" else "Silent"
            AudioManager.RINGER_MODE_VIBRATE -> if (isHindi) "वाइब्रेट" else "Vibrate"
            else -> if (isHindi) "सामान्य" else "Normal"
        }
        val mediaPct = (mediaCur * 100) / mediaMax
        val ringPct = (ringCur * 100) / ringMax
        val callPct = (callCur * 100) / callMax

        runCatching { RealDeviceDiagnostics.playAudioDiagnosticBeep() }

        val details = if (isHindi) {
            listOf(
                "मीडिया वॉल्यूम: $mediaPct% ($mediaCur/$mediaMax)",
                "रिंगटोन वॉल्यूम: $ringPct% ($ringCur/$ringMax) • मोड: $ringerMode",
                "कॉल वॉल्यूम: $callPct% ($callCur/$callMax)",
                "ऑडियो मोड: ${audioModeLabel(audioManager.mode)} • स्पीकरफोन सक्रिय: ${audioManager.isSpeakerphoneOn}",
                "587Hz स्पीकर परीक्षण ध्वनि बजाई गई।"
            )
        } else {
            listOf(
                "Media Volume: $mediaPct% ($mediaCur/$mediaMax)",
                "Ringtone Volume: $ringPct% ($ringCur/$ringMax) • Mode: $ringerMode",
                "Call Volume: $callPct% ($callCur/$callMax)",
                "Audio Mode: ${audioModeLabel(audioManager.mode)} • Speakerphone Active: ${audioManager.isSpeakerphoneOn}",
                "Played calibrated 587Hz speaker test tone."
            )
        }

        return ActionResult(
            isSuccess = true,
            message = if (isHindi) {
                "ऑडियो जांच पूर्ण (मीडिया $mediaPct%, रिंग $ringPct%, मोड: $ringerMode) व परीक्षण ध्वनि बजाई गई।"
            } else {
                "Audio audited (Media $mediaPct%, Ring $ringPct%, Mode: $ringerMode) & test tone played."
            },
            executedAutomatically = true,
            requiresUserConfirmationToVerify = true,
            measuredDetails = details
        )
    }

    private fun executeThermalPowerAudit(context: Context, language: String = LanguageDetector.LANG_ENGLISH): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isPowerSave = runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false)
        val vitals = RealDeviceDiagnostics.getDeviceVitals(context)
        val tempStr = if (vitals.temperatureVerified) {
            "${vitals.batteryTempC}°C"
        } else if (isHindi) "तापमान उपलब्ध नहीं" else "Temp Not Collected"
        val details = if (isHindi) {
            listOf(
                "बैटरी तापमान: $tempStr (${vitals.batteryHealth})",
                "थर्मल स्तर: ${vitals.thermalStatus}",
                "बैटरी सेवर मोड: ${if (isPowerSave) "चालू" else "बंद"}",
                "चार्जिंग स्थिति: ${vitals.batteryStatus} (${vitals.batteryPlugged})"
            )
        } else {
            listOf(
                "Battery Temp: $tempStr (${vitals.batteryHealth})",
                "PowerManager Thermal Status: ${vitals.thermalStatus}",
                "Battery Saver Mode: ${if (isPowerSave) "ENABLED" else "DISABLED"}",
                "Charging State: ${vitals.batteryStatus} (${vitals.batteryPlugged})"
            )
        }
        return ActionResult(
            isSuccess = true,
            message = if (isHindi) {
                "थर्मल=${vitals.thermalStatus} ($tempStr), बैटरी सेवर=${if (isPowerSave) "चालू" else "बंद"}।"
            } else {
                "Thermal=${vitals.thermalStatus} ($tempStr), BatterySaver=${if (isPowerSave) "ON" else "OFF"}."
            },
            executedAutomatically = true,
            requiresUserConfirmationToVerify = false,
            measuredDetails = details
        )
    }

    private fun executeOptimizeDisplayPower(
        context: Context,
        canWriteOverride: Boolean? = null,
        language: String = LanguageDetector.LANG_ENGLISH
    ): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val canWrite = canWriteOverride ?: runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
        if (!canWrite) {
            return openWriteSettingsPermissionPrompt(
                context,
                if (isHindi) {
                    "'सिस्टम सेटिंग्स बदलें' अनुमति स्क्रीन खोली गई है। अनुमति देकर 30s टाइमआउट और ऑटो-ब्राइटनेस के लिए पुनः चलाएं।"
                } else {
                    "Opened 'Modify system settings' permission screen. Grant it and re-run to auto-apply 30s timeout & Adaptive Brightness."
                },
                language
            )
        }

        return try {
            val beforeMs = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 60000)
            val beforeMode = Settings.System.getInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )

            val wroteTimeout = Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 30_000)
            val wroteBrightness = Settings.System.putInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            )

            val afterMs = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, beforeMs)
            val afterMode = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, beforeMode)

            val timeoutOk = wroteTimeout && afterMs == 30_000
            val brightnessOk = wroteBrightness && afterMode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            val verified = timeoutOk || brightnessOk
            val actuallyImproved = (timeoutOk && beforeMs != afterMs) ||
                (brightnessOk && beforeMode != afterMode)

            val beforeModeStr = if (beforeMode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
                if (isHindi) "ऑटो" else "AUTO"
            } else {
                if (isHindi) "मैनुअल" else "MANUAL"
            }
            val afterModeStr = if (afterMode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC) {
                if (isHindi) "ऑटो" else "AUTO"
            } else {
                if (isHindi) "मैनुअल" else "MANUAL"
            }

            ActionResult(
                isSuccess = verified,
                message = if (verified) {
                    if (isHindi) {
                        "डिस्प्ले पावर अनुकूलित: टाइमआउट ${beforeMs / 1000}s -> ${afterMs / 1000}s, ऑटो-ब्राइटनेस $beforeModeStr -> $afterModeStr।"
                    } else {
                        "Display power optimized: Timeout ${beforeMs / 1000}s -> ${afterMs / 1000}s, Adaptive Brightness $beforeModeStr -> $afterModeStr."
                    }
                } else {
                    if (isHindi) "सिस्टम ने डिस्प्ले बदलाव अस्वीकार किया। कृपया डिस्प्ले सेटिंग्स से बदलें।"
                    else "System rejected display write. Use Android Display Settings."
                },
                executedAutomatically = verified,
                requiresUserConfirmationToVerify = !verified,
                measuredDetails = if (isHindi) {
                    listOf(
                        "स्क्रीन टाइमआउट: ${beforeMs / 1000}s -> ${afterMs / 1000}s (सत्यापित=$timeoutOk)",
                        "ऑटो-ब्राइटनेस मोड: $beforeModeStr -> $afterModeStr (सत्यापित=$brightnessOk)"
                    )
                } else {
                    listOf(
                        "Screen Timeout: ${beforeMs / 1000}s -> ${afterMs / 1000}s (Verified=$timeoutOk)",
                        "Adaptive Brightness Mode: $beforeModeStr -> $afterModeStr (Verified=$brightnessOk)"
                    )
                },
                verifiedMetricImproved = actuallyImproved
            )
        } catch (e: Exception) {
            ActionResult(
                false,
                if (isHindi) "डिस्प्ले सेटिंग अनुकूलित नहीं हो सकी: ${e.localizedMessage}"
                else "Could not optimize display power settings: ${e.localizedMessage}"
            )
        }
    }

    private fun executeSafeScreenTimeout(
        context: Context,
        canWriteOverride: Boolean? = null,
        language: String = LanguageDetector.LANG_ENGLISH
    ): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val canWrite = canWriteOverride ?: runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
        if (!canWrite) {
            return openWriteSettingsPermissionPrompt(
                context,
                if (isHindi) {
                    "'सिस्टम सेटिंग्स बदलें' अनुमति स्क्रीन खोली गई है। अनुमति देकर 30s टाइमआउट के लिए पुनः टैप करें।"
                } else {
                    "Opened 'Modify system settings' permission screen. Grant it and tap again to auto-set 30s timeout."
                },
                language
            )
        }

        return try {
            val beforeMs = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 30000)
            val written = Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 30_000)
            val afterMs = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, beforeMs)
            val verified = written && afterMs == 30_000

            ActionResult(
                isSuccess = verified,
                message = if (verified) {
                    if (isHindi) {
                        "स्क्रीन स्लीप समय स्वतः सेट हुआ: ${beforeMs / 1000}s -> ${afterMs / 1000}s।"
                    } else {
                        "Screen sleep timeout updated automatically: ${beforeMs / 1000}s -> ${afterMs / 1000}s."
                    }
                } else {
                    if (isHindi) "सिस्टम ने बदलाव अस्वीकार किया (${afterMs / 1000}s बना रहा)। डिस्प्ले सेटिंग्स खोलें।"
                    else "System rejected timeout write (remained ${afterMs / 1000}s). Use Display Settings."
                },
                executedAutomatically = verified,
                requiresUserConfirmationToVerify = !verified,
                measuredDetails = if (isHindi) {
                    listOf(
                        "पहले का समय: ${beforeMs / 1000}s",
                        "बाद का समय: ${afterMs / 1000}s",
                        "बदलाव सत्यापित: $verified"
                    )
                } else {
                    listOf(
                        "Timeout before: ${beforeMs / 1000}s",
                        "Timeout after: ${afterMs / 1000}s",
                        "Write verified: $verified"
                    )
                },
                verifiedMetricImproved = verified && afterMs < beforeMs
            )
        } catch (e: Exception) {
            ActionResult(
                false,
                if (isHindi) "स्क्रीन टाइमआउट सेट नहीं हो सका: ${e.localizedMessage}"
                else "Could not update screen timeout: ${e.localizedMessage}"
            )
        }
    }

    private fun executeOwnStorageHousekeeping(context: Context, language: String = LanguageDetector.LANG_ENGLISH): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val report = com.example.data.storage.SafeStorageManager.runFullOwnAppHousekeeping(context)
        val msg = if (isHindi) {
            "मुक्त स्थान ${RealDeviceDiagnostics.formatBytes(report.bytesFreed)} • अस्थायी फ़ाइलें=${report.tempFilesRemoved} • थंबनेल ठीक=${report.thumbnailsRepaired} • डुप्लिकेट हटाए=${report.duplicatesRemoved}"
        } else {
            report.summary
        }
        return ActionResult(
            isSuccess = report.success && report.verifiedClean,
            message = msg,
            executedAutomatically = true,
            requiresUserConfirmationToVerify = !report.verifiedClean,
            measuredDetails = if (isHindi) {
                listOf(
                    "सफ़ाई से पहले: ${RealDeviceDiagnostics.formatBytes(report.breakdownBefore.reclaimableBytes)}",
                    "सफ़ाई के बाद: ${RealDeviceDiagnostics.formatBytes(report.breakdownAfter.reclaimableBytes)}",
                    "हटाई अस्थायी फ़ाइलें=${report.tempFilesRemoved}, ठीक थंबनेल=${report.thumbnailsRepaired}, डुप्लिकेट=${report.duplicatesRemoved}",
                    "सत्यापित स्वच्छ=${if (report.verifiedClean) "हाँ" else "नहीं"}"
                )
            } else {
                listOf(
                    "Before reclaimable: ${RealDeviceDiagnostics.formatBytes(report.breakdownBefore.reclaimableBytes)}",
                    "After reclaimable: ${RealDeviceDiagnostics.formatBytes(report.breakdownAfter.reclaimableBytes)}",
                    "Temp removed=${report.tempFilesRemoved}, Thumbs repaired=${report.thumbnailsRepaired}, Duplicates removed=${report.duplicatesRemoved}",
                    "Verified clean=${report.verifiedClean}"
                )
            },
            verifiedMetricImproved = report.verifiedClean && (report.bytesFreed > 0L || report.tempFilesRemoved > 0 || report.thumbnailsRepaired > 0 || report.duplicatesRemoved > 0)
        )
    }

    private fun executePrivacyRetentionCleanup(context: Context, language: String = LanguageDetector.LANG_ENGLISH): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val report = com.example.data.privacy.PrivacyRedactor.purgeExpiredDiagnosticArtifacts(context)
        return ActionResult(
            isSuccess = report.verifiedClean,
            message = if (report.verifiedClean) {
                if (isHindi) {
                    "${report.purgedFilesCount} पुरानी अस्थायी फ़ाइलें साफ़ (${RealDeviceDiagnostics.formatBytes(report.freedBytes)}); 0 शेष।"
                } else {
                    "Purged ${report.purgedFilesCount} expired artifact(s) (${RealDeviceDiagnostics.formatBytes(report.freedBytes)}); 0 expired files remain."
                }
            } else {
                if (isHindi) {
                    "सफ़ाई चली लेकिन ${report.remainingExpiredCount} पुरानी फ़ाइलें हट नहीं सकीं।"
                } else {
                    "Ran retention purge but ${report.remainingExpiredCount} artifact(s) could not be removed."
                }
            },
            executedAutomatically = true,
            requiresUserConfirmationToVerify = !report.verifiedClean,
            measuredDetails = if (isHindi) {
                listOf(
                    "हटाई गई=${report.purgedFilesCount}",
                    "मुक्त स्थान=${RealDeviceDiagnostics.formatBytes(report.freedBytes)}",
                    "शेष=${report.remainingExpiredCount}"
                )
            } else {
                listOf(
                    "Purged=${report.purgedFilesCount}",
                    "Freed=${RealDeviceDiagnostics.formatBytes(report.freedBytes)}",
                    "Remaining=${report.remainingExpiredCount}"
                )
            },
            verifiedMetricImproved = report.verifiedClean && report.purgedFilesCount > 0
        )
    }

    private fun executeScheduleMaintenance(context: Context, language: String = LanguageDetector.LANG_ENGLISH): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val ok = com.example.data.maintenance.MaintenanceWorkScheduler.schedulePeriodicMaintenance(context)
        val status = com.example.data.maintenance.MaintenanceWorkScheduler.inspectStatus(context)
        return ActionResult(
            isSuccess = ok && status.isScheduled,
            message = if (ok && status.isScheduled) {
                if (isHindi) {
                    "बैटरी-सुरक्षित WorkManager मेंटेनेंस शेड्यूल किया गया (${status.workStateName})।"
                } else {
                    "Scheduled battery-safe WorkManager maintenance (${status.workStateName})."
                }
            } else {
                if (isHindi) {
                    "WorkManager नियमित मेंटेनेंस स्थिति की पुष्टि नहीं हो सकी।"
                } else {
                    "Could not confirm WorkManager periodic maintenance status."
                }
            },
            executedAutomatically = ok,
            requiresUserConfirmationToVerify = !(ok && status.isScheduled),
            measuredDetails = if (isHindi) {
                listOf(
                    "वर्कर स्थिति=${status.workStateName}",
                    "शर्तें=${status.activeConstraintsSummary}"
                )
            } else {
                listOf(
                    "Work State=${status.workStateName}",
                    "Constraints=${status.activeConstraintsSummary}"
                )
            },
            verifiedMetricImproved = ok && status.isScheduled
        )
    }

    private fun openWriteSettingsPermissionPrompt(
        context: Context,
        launchedMsg: String,
        language: String = LanguageDetector.LANG_ENGLISH
    ): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val launched = runCatching {
            val permIntent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (permIntent.resolveActivity(context.packageManager) != null) {
                context.startActivity(permIntent)
                true
            } else {
                false
            }
        }.getOrDefault(false)

        return ActionResult(
            isSuccess = false,
            message = if (launched) {
                launchedMsg
            } else if (isHindi) {
                "विशेष अनुमति WRITE_SETTINGS स्वीकृत नहीं है। कृपया डिस्प्ले सेटिंग्स से बदलें।"
            } else {
                "Special permission WRITE_SETTINGS is not granted. Please adjust settings in Display Settings."
            },
            executedAutomatically = false,
            openedSettingsScreen = launched,
            requiresSpecialPermissionGrant = true,
            requiresUserConfirmationToVerify = true,
            measuredDetails = listOf("Settings.System.canWrite(context) = false")
        )
    }

    private fun executeSettingsIntent(
        context: Context,
        action: DoctorAction,
        language: String = LanguageDetector.LANG_ENGLISH
    ): ActionResult {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val localizedTitle = LocalizedDiagnosticFormatter.localizeAction(action, language).title
        return try {
            val primaryIntent = buildSettingsIntent(context, action.actionType)
            val resolved = primaryIntent?.takeIf {
                runCatching { it.resolveActivity(context.packageManager) != null }.getOrDefault(false)
            } ?: Intent(Settings.ACTION_SETTINGS)

            resolved.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(resolved)

            val isInAppPanel = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                resolved.action?.startsWith("android.settings.panel.action.") == true

            ActionResult(
                isSuccess = true,
                message = if (isHindi) {
                    if (isInAppPanel) "इन-ऐप एंड्रॉइड सेटिंग्स पैनल खोला गया: $localizedTitle"
                    else "एंड्रॉइड सेटिंग्स में खोला गया: $localizedTitle"
                } else {
                    if (isInAppPanel) "Opened In-App Android Settings Panel for ${action.title}."
                    else "Opened ${action.title} in Android Settings."
                },
                executedAutomatically = false,
                openedSettingsScreen = true,
                requiresUserConfirmationToVerify = true,
                measuredDetails = listOf("Intent action: ${resolved.action}")
            )
        } catch (e: Exception) {
            ActionResult(
                false,
                if (isHindi) "सेटिंग्स नहीं खुल सकी: ${e.localizedMessage}" else "Could not open Settings: ${e.localizedMessage}"
            )
        }
    }

    fun buildSettingsIntent(context: Context, actionType: ActionType): Intent? {
        return when (actionType) {
            ActionType.OPEN_BATTERY_SETTINGS -> {
                Intent(Intent.ACTION_POWER_USAGE_SUMMARY).takeIf {
                    runCatching { it.resolveActivity(context.packageManager) != null }.getOrDefault(false)
                } ?: Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            }
            ActionType.OPEN_STORAGE_SETTINGS -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
            ActionType.OPEN_APP_SETTINGS,
            ActionType.GUARDED_CLEAR_APP_DATA_GUIDE,
            ActionType.GUARDED_UNINSTALL_UNUSED_GUIDE -> Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)
            ActionType.OPEN_WIFI_SETTINGS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val panel = Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                    if (runCatching { panel.resolveActivity(context.packageManager) != null }.getOrDefault(false)) {
                        return panel
                    }
                }
                Intent(Settings.ACTION_WIFI_SETTINGS)
            }
            ActionType.OPEN_MOBILE_DATA_SETTINGS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val panel = Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                    if (runCatching { panel.resolveActivity(context.packageManager) != null }.getOrDefault(false)) {
                        return panel
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    Intent(Settings.ACTION_DATA_USAGE_SETTINGS).takeIf {
                        runCatching { it.resolveActivity(context.packageManager) != null }.getOrDefault(false)
                    } ?: Intent(Settings.ACTION_WIRELESS_SETTINGS)
                } else {
                    Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)
                }
            }
            ActionType.OPEN_DISPLAY_SETTINGS -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
            ActionType.OPEN_SOUND_SETTINGS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val panel = Intent(Settings.Panel.ACTION_VOLUME)
                    if (runCatching { panel.resolveActivity(context.packageManager) != null }.getOrDefault(false)) {
                        return panel
                    }
                }
                Intent(Settings.ACTION_SOUND_SETTINGS)
            }
            ActionType.OPEN_BLUETOOTH_SETTINGS -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
            ActionType.OPEN_NOTIFICATION_SETTINGS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    }
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                    }
                }
            }
            ActionType.OPEN_ACCESSIBILITY_SETTINGS -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            ActionType.OPEN_SYSTEM_UPDATE -> {
                Intent("android.settings.SYSTEM_UPDATE_SETTINGS").takeIf {
                    runCatching { it.resolveActivity(context.packageManager) != null }.getOrDefault(false)
                } ?: Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
            }
            ActionType.OPEN_SETTINGS_SEARCH,
            ActionType.GUARDED_RESET_NETWORK_GUIDE -> Intent(Settings.ACTION_SETTINGS)
            ActionType.OPEN_LOCATION_SETTINGS -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
            ActionType.OPEN_SECURITY_PRIVACY_SETTINGS -> Intent(Settings.ACTION_SECURITY_SETTINGS)
            ActionType.OPEN_ACCOUNTS_SYNC_SETTINGS -> Intent(Settings.ACTION_SYNC_SETTINGS)
            ActionType.OPEN_LANGUAGE_INPUT_SETTINGS -> Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
            ActionType.OPEN_DEFAULT_APPS_SETTINGS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
                } else {
                    Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)
                }
            }
            ActionType.OPEN_DATE_TIME_SETTINGS -> Intent(Settings.ACTION_DATE_SETTINGS)
            ActionType.OPEN_DEVELOPER_OPTIONS_SETTINGS -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            else -> null
        }
    }

    private fun audioModeLabel(mode: Int): String = when (mode) {
        AudioManager.MODE_NORMAL -> "NORMAL"
        AudioManager.MODE_RINGTONE -> "RINGTONE"
        AudioManager.MODE_IN_CALL -> "IN_CALL"
        AudioManager.MODE_IN_COMMUNICATION -> "IN_COMMUNICATION"
        else -> "MODE_$mode"
    }

    private fun getDirSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        var total = 0L
        dir.listFiles()?.forEach { file ->
            total += if (file.isDirectory) getDirSize(file) else file.length()
        }
        return total
    }

    private fun deleteDirContents(dir: File?) {
        if (dir == null || !dir.exists()) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) child.deleteRecursively() else child.delete()
        }
    }
}
