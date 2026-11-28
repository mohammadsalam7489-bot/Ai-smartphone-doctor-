package com.example.data.repair

import android.app.ActivityManager
import android.content.Context
import android.provider.Settings
import com.example.data.ai.LanguageDetector
import com.example.data.compatibility.DeviceCompatibilityEngine
import com.example.data.diagnostics.RealDeviceDiagnostics
import com.example.data.model.AutomationCapability
import com.example.data.model.DeviceVitals
import com.example.data.model.DoctorAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class AutoFixItem(
    val id: String,
    val title: String,
    val category: String,
    val isAutoFixed: Boolean,
    val statusSummary: String,
    val capability: AutomationCapability = AutomationCapability.NORMAL_API,
    val restrictionReason: String? = null,
    val solutionGuide: List<String> = emptyList(),
    val action: DoctorAction? = null
)

data class AutoFixReport(
    val initialScore: Int,
    val afterScore: Int,
    val beforeSummary: String,
    val afterSummary: String,
    val autoFixedItems: List<AutoFixItem>,
    val restrictedItems: List<AutoFixItem>,
    val bytesCleared: Long,
    val ramFreeBeforeBytes: Long,
    val ramFreeAfterBytes: Long
)

/**
 * Honest Smart Auto-Fix & System Diagnostic Engine.
 * Executes ONLY real Android API actions within app sandbox and measures actual before/after vitals.
 * Never fabricates cleared megabytes or fake health score boosts.
 */
object AutoFixEngine {

    suspend fun executeSmartScanAndFix(
        context: Context,
        beforeVitals: DeviceVitals,
        language: String = LanguageDetector.LANG_ENGLISH
    ): AutoFixReport = withContext(Dispatchers.IO) {
        val isHindi = language.equals(LanguageDetector.LANG_HINDI, ignoreCase = true)
        val autoFixedList = mutableListOf<AutoFixItem>()
        val restrictedList = mutableListOf<AutoFixItem>()
        val oemProfile = DeviceCompatibilityEngine.getProfile(context)

        // 1. REAL AUTO-FIX: Clear ONLY this app's cache + external cache + stale update APKs (exact measured bytes)
        val externalCache = runCatching { context.externalCacheDir }.getOrNull()
        val cacheBefore = getDirSize(context.cacheDir) + getDirSize(context.codeCacheDir) + getDirSize(externalCache)
        val clearRes = SafeRepairActions.executeActionAsync(
            context,
            SafeRepairRegistry.findAction("auto_clear_own_cache")!!,
            language = language
        )
        val cacheAfter = getDirSize(context.cacheDir) + getDirSize(context.codeCacheDir) + getDirSize(externalCache)
        val clearedBytes = (cacheBefore - cacheAfter).coerceAtLeast(0L)

        autoFixedList.add(
            AutoFixItem(
                id = "autofix_cache",
                title = if (isHindi) "ऐप कैश व पुरानी एपीके सफ़ाई" else "Internal App Cache & Stale APK Cleanup",
                category = if (isHindi) "स्टोरेज (सामान्य एपीआई)" else "Storage (Normal API)",
                isAutoFixed = true,
                capability = AutomationCapability.NORMAL_API,
                statusSummary = clearRes.message
            )
        )

        // 2. REAL AUTO-FIX: Deep Network DNS & Socket Verification
        val netRes = SafeRepairActions.executeActionAsync(
            context,
            SafeRepairRegistry.findAction("auto_refresh_network_socket")!!,
            language = language
        )
        autoFixedList.add(
            AutoFixItem(
                id = "autofix_network",
                title = if (isHindi) "डीएनएस, कैप्टिव पोर्टल व सॉकेट जाँच" else "DNS, Captive Portal & Socket Audit",
                category = if (isHindi) "कनेक्टिविटी (सामान्य एपीआई)" else "Connectivity (Normal API)",
                isAutoFixed = true,
                capability = AutomationCapability.NORMAL_API,
                statusSummary = netRes.message
            )
        )

        // 3. REAL AUTO-ACTION: Optimize Screen Timeout + Adaptive Brightness IF WRITE_SETTINGS granted
        if (beforeVitals.screenTimeoutSeconds > 60 || beforeVitals.screenTimeoutSeconds < 0) {
            val canWrite = runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
            val displayAction = SafeRepairRegistry.findAction("auto_optimize_display_power")
                ?: SafeRepairRegistry.findAction("auto_screen_timeout_safe")!!
            if (canWrite) {
                val timeoutResult = SafeRepairActions.executeActionAsync(context, displayAction, language = language)
                if (timeoutResult.isSuccess) {
                    autoFixedList.add(
                        AutoFixItem(
                            id = "autofix_timeout",
                            title = if (isHindi) "डिस्प्ले टाइमआउट व ऑटो-ब्राइटनेस अनुकूलित" else "Display Timeout & Adaptive Brightness Optimized",
                            category = if (isHindi) "डिस्प्ले (विशेष अनुमति स्वीकृत)" else "Display (Special Permission Granted)",
                            isAutoFixed = true,
                            capability = AutomationCapability.SPECIAL_PERMISSION,
                            statusSummary = timeoutResult.message
                        )
                    )
                }
            } else {
                val timeoutDisplay = if (beforeVitals.screenTimeoutSeconds >= 0) "${beforeVitals.screenTimeoutSeconds}s" else if (isHindi) "स्वतः" else "Auto"
                restrictedList.add(
                    AutoFixItem(
                        id = "restricted_display",
                        title = if (isHindi) "स्क्रीन स्लीप समय ($timeoutDisplay)" else "Screen Sleep Timeout ($timeoutDisplay)",
                        category = if (isHindi) "डिस्प्ले (विशेष अनुमति आवश्यक)" else "Display (Special Permission Required)",
                        isAutoFixed = false,
                        capability = AutomationCapability.SPECIAL_PERMISSION,
                        statusSummary = if (isHindi) {
                            "'सिस्टम सेटिंग्स बदलें' अनुमति देने पर ऐप स्वतः 30 सेकंड स्लीप समय व ऑटो-ब्राइटनेस लागू कर सकता है।"
                        } else {
                            "Granting 'Modify system settings' lets the app auto-set 30s sleep timeout & Adaptive Brightness."
                        },
                        restrictionReason = if (isHindi) {
                            "सिस्टम डिस्प्ले सेटिंग्स बदलने के लिए 'सिस्टम सेटिंग्स बदलें' (WRITE_SETTINGS) अनुमति या मैनुअल डिस्प्ले सेटिंग्स आवश्यक हैं।"
                        } else {
                            "Modifying system display settings requires 'Modify system settings' (WRITE_SETTINGS) permission or manual change in Display Settings."
                        },
                        solutionGuide = if (isHindi) {
                            listOf(
                                "'लागू करें' पर टैप करके 'सिस्टम सेटिंग्स बदलें' अनुमति दें या डिस्प्ले सेटिंग्स खोलें।",
                                "ऑटो-ब्राइटनेस चालू करें और स्क्रीन टाइमआउट 30 सेकंड पर सेट करें।"
                            )
                        } else {
                            listOf(
                                "Tap 'Apply' to grant 'Modify system settings' or open Display Settings.",
                                "Enable Adaptive Brightness and set Screen Timeout to 30 seconds."
                            )
                        },
                        action = displayAction
                    )
                )
            }
        }

        // 4. RESTRICTED CHECK: Heavy Third-Party App Cache (Android Sandbox Restriction)
        if (beforeVitals.storageVerified &&
            (beforeVitals.storageUsedPercent > 70 || beforeVitals.storageFreeBytes < 8L * 1024 * 1024 * 1024)
        ) {
            restrictedList.add(
                AutoFixItem(
                    id = "restricted_app_cache",
                    title = if (isHindi) "अन्य ऐप्स का कैश व स्टोरेज (${beforeVitals.storageUsedPercent}% उपयोग)" else "Third-Party App Cache & Storage (${beforeVitals.storageUsedPercent}% used)",
                    category = if (isHindi) "स्टोरेज (एंड्रॉइड सैंडबॉक्स)" else "Storage (Android Sandbox)",
                    isAutoFixed = false,
                    capability = AutomationCapability.MANUAL_SETTINGS,
                    statusSummary = if (isHindi) {
                        "${RealDeviceDiagnostics.formatBytes(beforeVitals.storageTotalBytes)} में से ${RealDeviceDiagnostics.formatBytes(beforeVitals.storageFreeBytes)} खाली।"
                    } else {
                        "${RealDeviceDiagnostics.formatBytes(beforeVitals.storageFreeBytes)} free of ${RealDeviceDiagnostics.formatBytes(beforeVitals.storageTotalBytes)}."
                    },
                    restrictionReason = if (isHindi) {
                        "एंड्रॉइड सैंडबॉक्स सुरक्षा के कारण कोई ऐप अन्य ऐप्स का निजी कैश सीधे नहीं पढ़ या हटा सकता।"
                    } else {
                        "Android Sandboxing forbids third-party apps from reading or deleting other apps' cache sizes silently."
                    },
                    solutionGuide = if (isHindi) {
                        listOf(
                            "सेटिंग्स मार्ग खोलें: ${oemProfile.appCacheSettingsPath}",
                            "बड़े ऐप्स चुनें (व्हाट्सऐप, यूट्यूब, इंस्टाग्राम, क्रोम)।",
                            "केवल 'Clear Cache' दबाएं (बिना बैकअप कभी 'Clear Data' न दबाएं)।"
                        )
                    } else {
                        listOf(
                            "Open ${oemProfile.appCacheSettingsPath}",
                            "Pick heavy apps (WhatsApp, YouTube, Instagram, Chrome).",
                            "Tap 'Clear Cache' ONLY (never tap 'Clear Data' without backup)."
                        )
                    },
                    action = SafeRepairRegistry.findAction("repair_storage_cleaner")
                )
            )
        }

        // 5. RESTRICTED CHECK: Thermal / Battery Saver (only evaluate verified readings)
        val highTempVerified = beforeVitals.temperatureVerified && beforeVitals.batteryTempC > 37f
        val lowBattVerified = beforeVitals.batteryVerified && beforeVitals.batteryLevel in 0..34
        if (highTempVerified || lowBattVerified || !beforeVitals.isPowerSaveMode) {
            val tempDisplay = if (beforeVitals.temperatureVerified) "${beforeVitals.batteryTempC}°C" else if (isHindi) "उपलब्ध नहीं" else "Temp Unavailable"
            val battDisplay = if (beforeVitals.batteryVerified) "${beforeVitals.batteryLevel}%" else if (isHindi) "उपलब्ध नहीं" else "Unavailable"
            val powerStr = if (beforeVitals.isPowerSaveMode) (if (isHindi) "चालू" else "ON") else (if (isHindi) "बंद" else "OFF")
            restrictedList.add(
                AutoFixItem(
                    id = "restricted_battery_saver",
                    title = if (isHindi) "बैटरी सेवर व पृष्ठभूमि सीमा ($tempDisplay)" else "Battery Saver & Background Limits ($tempDisplay)",
                    category = if (isHindi) "बैटरी और तापमान (ओएस नीति)" else "Battery & Thermal (OS Policy)",
                    isAutoFixed = false,
                    capability = AutomationCapability.MANUAL_SETTINGS,
                    statusSummary = if (isHindi) {
                        "बैटरी $battDisplay, तापमान $tempDisplay, बैटरी सेवर=$powerStr।"
                    } else {
                        "Battery $battDisplay, $tempDisplay, PowerSaver=$powerStr."
                    },
                    restrictionReason = if (isHindi) {
                        "एंड्रॉइड सामान्य ऐप्स को सिस्टम बैटरी सेवर चालू करने या अन्य ऐप्स को बंद करने से रोकता है।"
                    } else {
                        "Android restricts background apps from enabling system Battery Saver or killing other apps silently."
                    },
                    solutionGuide = if (isHindi) {
                        listOf(
                            "इस मार्ग पर जाएं: ${oemProfile.batterySettingsPath}",
                            "जल्दी बैटरी खत्म होने पर बैटरी सेवर / अनुकूली बैटरी चालू करें।",
                            "अनावश्यक भारी ऐप्स की पृष्ठभूमि गतिविधि सीमित करें।"
                        )
                    } else {
                        listOf(
                            "Navigate to: ${oemProfile.batterySettingsPath}",
                            "Enable Battery Saver / Adaptive Battery if draining fast.",
                            "Restrict background activity for unused heavy apps."
                        )
                    },
                    action = SafeRepairRegistry.findAction("repair_battery_saver")
                )
            )
        }

        // 6. RESTRICTED CHECK: High RAM Pressure (only evaluate verified readings)
        if (beforeVitals.ramVerified && (beforeVitals.ramUsedPercent > 75 || beforeVitals.isLowMemory)) {
            restrictedList.add(
                AutoFixItem(
                    id = "restricted_ram",
                    title = if (isHindi) "उच्च रैम उपयोग (${beforeVitals.ramUsedPercent}% उपयोग)" else "High RAM Usage (${beforeVitals.ramUsedPercent}% used)",
                    category = if (isHindi) "मेमोरी (ओएस प्रक्रिया अलगाव)" else "Memory (OS Process Isolation)",
                    isAutoFixed = false,
                    capability = AutomationCapability.MANUAL_SETTINGS,
                    statusSummary = if (isHindi) {
                        "${RealDeviceDiagnostics.formatBytes(beforeVitals.ramFreeBytes)} खाली (कम मेमोरी=${if (beforeVitals.isLowMemory) "हाँ" else "नहीं"})।"
                    } else {
                        "${RealDeviceDiagnostics.formatBytes(beforeVitals.ramFreeBytes)} free (LowMem=${beforeVitals.isLowMemory})."
                    },
                    restrictionReason = if (isHindi) {
                        "एंड्रॉइड प्रक्रियाओं को अलग रखता है; गैर-रूट ऐप्स अन्य ऐप्स की सेवाओं को बंद नहीं कर सकते।"
                    } else {
                        "Android isolates processes; non-root apps cannot force-stop other apps' background services."
                    },
                    solutionGuide = if (isHindi) {
                        listOf(
                            "ऐप मैनेजर खोलने के लिए नीचे टैप करें और अटके ऐप्स को Force Stop करें।",
                            "या सिस्टम मेमोरी साफ़ करने के लिए फोन को रीस्टार्ट करें।"
                        )
                    } else {
                        listOf(
                            "Tap below to open App Manager and Force Stop frozen apps.",
                            "Or restart your device to flush system memory leaks."
                        )
                    },
                    action = SafeRepairRegistry.findAction("repair_app_cache")
                )
            )
        }

        // Collect REAL After Vitals (never inflate score synthetically!)
        val afterVitals = RealDeviceDiagnostics.getDeviceVitals(context)
        val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val afterMem = ActivityManager.MemoryInfo()
        actManager?.getMemoryInfo(afterMem)

        val unavail = if (isHindi) "उपलब्ध नहीं" else "Unavailable"
        val beforeRamStr = if (beforeVitals.ramVerified) RealDeviceDiagnostics.formatBytes(beforeVitals.ramFreeBytes) else unavail
        val afterRamStr = if (afterVitals.ramVerified) RealDeviceDiagnostics.formatBytes(afterVitals.ramFreeBytes) else unavail
        val beforeSleepStr = if (beforeVitals.screenTimeoutSeconds >= 0) "${beforeVitals.screenTimeoutSeconds}s" else unavail
        val afterSleepStr = if (afterVitals.screenTimeoutSeconds >= 0) "${afterVitals.screenTimeoutSeconds}s" else unavail

        val beforeSum = if (isHindi) {
            "स्कोर ${beforeVitals.healthScore}/100 • खाली रैम $beforeRamStr • स्क्रीन समय $beforeSleepStr"
        } else {
            "Score ${beforeVitals.healthScore}/100 • RAM Free $beforeRamStr • Sleep $beforeSleepStr"
        }
        val afterSum = if (isHindi) {
            "स्कोर ${afterVitals.healthScore}/100 • खाली रैम $afterRamStr • स्क्रीन समय $afterSleepStr"
        } else {
            "Score ${afterVitals.healthScore}/100 • RAM Free $afterRamStr • Sleep $afterSleepStr"
        }

        AutoFixReport(
            initialScore = beforeVitals.healthScore,
            afterScore = afterVitals.healthScore,
            beforeSummary = beforeSum,
            afterSummary = afterSum,
            autoFixedItems = autoFixedList,
            restrictedItems = restrictedList,
            bytesCleared = clearedBytes,
            ramFreeBeforeBytes = beforeVitals.ramFreeBytes,
            ramFreeAfterBytes = afterVitals.ramFreeBytes
        )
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
