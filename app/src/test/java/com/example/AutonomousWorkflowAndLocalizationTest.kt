package com.example

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.ai.AiDoctorService
import com.example.data.ai.ConversationIntent
import com.example.data.ai.LanguageDetector
import com.example.data.ai.LocalizedDiagnosticFormatter
import com.example.data.ai.TroubleshootingSessionContext
import com.example.data.diagnostics.RealDeviceDiagnostics
import com.example.data.model.ActionType
import com.example.data.model.LiveExecutionTracker
import com.example.data.model.LiveRepairStage
import com.example.data.model.LiveRepairVerdict
import com.example.data.model.LiveStageState
import com.example.data.model.SenderType
import com.example.data.repair.AutoFixEngine
import com.example.data.repair.BlueprintRepairCatalog
import com.example.data.repair.BlueprintRiskLevel
import com.example.data.repair.CapabilityScope
import com.example.data.repair.PipelineExecutionParams
import com.example.data.repair.RepairDefinition
import com.example.data.repair.RepairPipelineEngine
import com.example.data.repair.RepairPipelineStatus
import com.example.data.repair.RepairVerificationEngine
import com.example.data.repair.SafeRepairActions
import com.example.data.security.ScanVerdict
import com.example.data.security.UrlSafetyReport
import com.example.ui.DoctorViewModel
import com.example.ui.LiveExecutionProgressCard
import com.example.ui.ManualGuidesScreen
import com.example.ui.i18n.AppStrings
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutonomousWorkflowAndLocalizationTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        File(app.applicationInfo.dataDir, "databases").mkdirs()
        app.getSharedPreferences("ai_doctor_session", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun welcomeAndSmallTalkNeverEmitNamasteAcrossResetsAndLanguageSwitches() {
        val vm = DoctorViewModel(app).apply {
            aiService = AiDoctorService(aiProxyUrl = "")
        }

        val firstWelcome = vm.messages.value.first().text
        assertFalse("Initial welcome must NEVER include Namaste", firstWelcome.contains("Namaste", ignoreCase = true))
        assertFalse("Initial welcome must NEVER include नमस्ते", firstWelcome.contains("नमस्ते"))
        assertTrue("Welcome should ask about smartphone issue cleanly", firstWelcome.contains("smartphone issue", ignoreCase = true))

        vm.resetChat()
        val secondWelcome = vm.messages.value.first().text
        assertFalse("Second welcome after resetChat must NOT say Namaste", secondWelcome.contains("Namaste", ignoreCase = true))

        vm.setLanguage("Hindi")
        val hindiWelcome = vm.messages.value.first().text
        assertFalse("Hindi welcome must NOT say नमस्ते", hindiWelcome.contains("नमस्ते"))
        assertTrue("Hindi welcome should ask in Hindi", hindiWelcome.contains("समस्या"))
    }

    @Test
    fun smallTalkRedirectsStrictlyToPhoneProblemWithoutBanter() = runBlocking {
        val service = AiDoctorService(aiProxyUrl = "")
        val vitals = RealDeviceDiagnostics.getDeviceVitals(app)

        val enSmallTalk = service.diagnoseAndGuide(
            userProblem = "Hi how are you doing today?",
            vitals = vitals,
            context = app,
            language = LanguageDetector.LANG_ENGLISH
        )
        assertEquals(ConversationIntent.SMALL_TALK, enSmallTalk.intentHandled)
        assertTrue(enSmallTalk.actions.isEmpty())
        assertFalse(enSmallTalk.replyText.contains("Namaste", ignoreCase = true))
        assertTrue(enSmallTalk.replyText.contains("problem", ignoreCase = true))
        assertTrue(enSmallTalk.replyText.contains("diagnose and repair", ignoreCase = true))

        val hiSmallTalk = service.diagnoseAndGuide(
            userProblem = "आप कैसे हैं?",
            vitals = vitals,
            context = app,
            language = LanguageDetector.LANG_HINDI
        )
        assertEquals(ConversationIntent.SMALL_TALK, hiSmallTalk.intentHandled)
        assertFalse(hiSmallTalk.replyText.contains("नमस्ते"))
        assertTrue(hiSmallTalk.replyText.contains("समस्या"))
    }

    @Test
    fun untestedWorkflowHandlerIsStrictlyGatedAsUnsupportedInPipelineEngine() {
        val experimentalDef = RepairDefinition(
            issueId = "BP-EXP-999",
            categoryNumber = 10,
            categoryName = "Experimental",
            complaintExamples = listOf("experimental untested calibration"),
            capabilityScope = CapabilityScope.OWN_APP,
            preconditionChecks = listOf("Check pre-state"),
            risk = BlueprintRiskLevel.SAFE_REVERSIBLE,
            actionHandlerId = "handler_untested_experimental",
            verificationChecks = listOf("Verify outcome"),
            successMessageKey = "exp_ok",
            failureMessageKey = "exp_fail",
            privacyDataCollected = "None"
        )

        assertFalse(RepairPipelineEngine.isWorkflowAutonomousVerified(experimentalDef))

        val report = RepairPipelineEngine.executePipeline(
            context = app,
            queryOrIssueId = "experimental untested calibration",
            params = PipelineExecutionParams(consentConfirmed = true),
            catalog = BlueprintRepairCatalog.allDefinitions + experimentalDef
        )

        assertEquals(RepairPipelineStatus.UNSUPPORTED, report.status)
        assertTrue(report.trace.any { it.stageNumber == 3 && !it.passed })
    }

    @Test
    fun reversibleSnapshotCapturesAndRestoresAudioAndDisplayAndSelectsStrategy2() {
        val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.mode = AudioManager.MODE_NORMAL
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 4, 0)

        val audioSnap = SafeRepairActions.captureReversibleSnapshot(app, ActionType.FIX_AUDIO_ROUTING_AND_VOLUME)
        assertNotNull(audioSnap)

        // Mutate audio state as if a primary repair modified it
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 9, 0)

        val restoredMsg = SafeRepairActions.restoreReversibleSnapshot(app, audioSnap!!, LanguageDetector.LANG_ENGLISH)
        assertNotNull(restoredMsg)
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
        assertEquals(4, audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))

        // Verify Strategy #2 alternative selection when Strategy #1 action fails / yields no shift
        val altAction = RepairVerificationEngine.selectNextSafeAlternative(
            failedOrCurrentActionId = "auto_clear_own_cache",
            playbook = null,
            alreadyTriedActionIds = setOf("auto_clear_own_cache"),
            issueId = "battery_drain"
        )
        assertNotNull("Expected safe alternative Strategy #2 candidate", altAction)
        assertTrue(altAction!!.id != "auto_clear_own_cache")
    }

    @Test
    fun autonomousViewModelExecutionPublishesLiveTrackerCompletedAndPersistsAudit() = runBlocking {
        File(app.cacheDir, "live_tracker_test.tmp").writeBytes(ByteArray(2048) { 7 })
        val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)

        val viewModel = DoctorViewModel(app).apply {
            aiService = AiDoctorService(aiProxyUrl = "")
        }

        // Turn 1: Initial report asks clarifying questions first (no premature solution or Auto-Fix bundle)
        viewModel.sendUserMessage("Speaker sound is not coming and phone is slow")
        waitForViewModelIdle(viewModel)

        val stage1Msg = viewModel.messages.value.last { it.sender == SenderType.DOCTOR }
        assertTrue("Turn 1 should clarify first before showing Auto-Fix bundle", stage1Msg.autonomousBundle == null)
        assertTrue("Turn 1 should not show action buttons yet", stage1Msg.actions.isEmpty())
        assertTrue("Turn 1 should ask clarifying question(s)", stage1Msg.text.contains("?"))
        assertTrue(viewModel.sessionContext.value.awaitingClarification)

        // Turn 2: User confirms details -> Stage 2 presents confirmed solution + autonomous bundle
        viewModel.sendUserMessage("Yes, loudspeaker has no sound and phone lags when opening apps")
        waitForViewModelIdle(viewModel)

        val aiMsg = viewModel.messages.value.last { it.sender == SenderType.DOCTOR }
        assertNotNull(aiMsg.autonomousBundle)
        assertFalse(viewModel.sessionContext.value.awaitingClarification)

        viewModel.requestAutonomousExecution(aiMsg.id)
        viewModel.confirmAndExecuteAutonomousPlan(app, canWriteOverride = true)
        waitForAutonomousComplete(viewModel, aiMsg.id)

        val tracker = viewModel.liveExecutionTracker.value
        assertNotNull(tracker)
        assertEquals(LiveRepairVerdict.COMPLETED, tracker!!.verdict)
        assertFalse("Clean COMPLETED repair must hide guided fallback", tracker.showGuidedFallback)
        assertEquals(5, tracker.stages.size)

        val history = waitForHistoryNonEmpty(viewModel)
        assertTrue(history.any { it.category == "AUTONOMOUS REPAIR" })
    }

    @Test
    fun singleMetricDeviceStatusQueriesAnswerOnlyRequestedMetricWithoutFullHardwareDump() = runBlocking {
        val service = AiDoctorService(aiProxyUrl = "")
        val vitals = RealDeviceDiagnostics.getDeviceVitals(app).copy(
            batteryVerified = true,
            batteryLevel = 67,
            batteryStatus = "Discharging",
            batteryHealth = "Good",
            temperatureVerified = true,
            batteryTempC = 34.5f,
            thermalStatus = "Normal",
            storageVerified = true,
            storageTotalBytes = 128_000_000_000L,
            storageFreeBytes = 42_000_000_000L,
            storageUsedPercent = 67,
            ramVerified = true,
            ramTotalBytes = 8_000_000_000L,
            ramFreeBytes = 3_200_000_000L,
            ramUsedPercent = 60,
            healthScore = 88
        )

        val hinglishBattery = service.diagnoseAndGuide(
            userProblem = "meri bettry kitni hai",
            vitals = vitals,
            context = app,
            language = LanguageDetector.LANG_ENGLISH
        )
        assertEquals(ConversationIntent.DEVICE_STATUS_QUERY, hinglishBattery.intentHandled)
        assertTrue(hinglishBattery.actions.isEmpty())
        assertTrue(hinglishBattery.repairPlan == null)
        assertTrue(hinglishBattery.autonomousBundle == null)
        assertTrue("Must mention battery %", hinglishBattery.replyText.contains("67%"))
        assertFalse("Must NOT dump RAM", hinglishBattery.replyText.contains("RAM", ignoreCase = true))
        assertFalse("Must NOT dump Storage", hinglishBattery.replyText.contains("Storage", ignoreCase = true))
        assertFalse("Must NOT dump Health Score", hinglishBattery.replyText.contains("Health Score", ignoreCase = true))

        val storageResp = service.diagnoseAndGuide(
            userProblem = "storage kitna bacha hai",
            vitals = vitals,
            context = app,
            language = LanguageDetector.LANG_ENGLISH
        )
        assertEquals(ConversationIntent.DEVICE_STATUS_QUERY, storageResp.intentHandled)
        assertTrue(storageResp.actions.isEmpty())
        assertFalse("Storage query must NOT mention battery", storageResp.replyText.contains("battery", ignoreCase = true))
        assertFalse("Storage query must NOT dump RAM", storageResp.replyText.contains("RAM", ignoreCase = true))

        val tempResp = service.diagnoseAndGuide(
            userProblem = "What is my phone temperature right now?",
            vitals = vitals,
            context = app,
            language = LanguageDetector.LANG_ENGLISH
        )
        assertEquals(ConversationIntent.DEVICE_STATUS_QUERY, tempResp.intentHandled)
        assertTrue(tempResp.replyText.contains("34.5"))
        assertFalse("Temp query must NOT dump Storage", tempResp.replyText.contains("Storage", ignoreCase = true))
    }

    @Test
    fun twoStageClarifyFirstThenConfirmedSolutionWorksAcrossHinglishAndHindi() {
        val service = AiDoctorService(aiProxyUrl = "")
        val vitals = RealDeviceDiagnostics.getDeviceVitals(app)

        // Hinglish Turn 1 -> Stage 1 clarify only
        val stage1Hinglish = service.buildStructuredFallbackResponse(
            userProblem = "Mera phone garam ho raha hai",
            vitals = vitals,
            context = app,
            language = LanguageDetector.LANG_ENGLISH,
            sessionContext = TroubleshootingSessionContext()
        )
        assertEquals(ConversationIntent.PROBLEM_REPORT, stage1Hinglish.intentHandled)
        assertTrue(stage1Hinglish.actions.isEmpty())
        assertTrue(stage1Hinglish.repairPlan == null)
        assertTrue(stage1Hinglish.autonomousBundle == null)
        assertFalse(stage1Hinglish.replyText.contains("Notice", ignoreCase = true))
        assertFalse(stage1Hinglish.replyText.contains("Namaste", ignoreCase = true))
        assertTrue(stage1Hinglish.replyText.contains("?"))

        // Hinglish Turn 2 -> Confirmation yields Stage 2 solution
        val sessionAfterTurn1 = TroubleshootingSessionContext(
            activeProblemId = stage1Hinglish.matchedProblemId,
            activeProblemTitle = stage1Hinglish.matchedProblemTitle,
            activeCategory = stage1Hinglish.matchedCategory,
            lastSymptomQuery = "Mera phone garam ho raha hai",
            awaitingClarification = true,
            clarifyingTurnCount = 1
        )
        val stage2Hinglish = service.buildStructuredFallbackResponse(
            userProblem = "Gaming karte time zyada garam hota hai",
            vitals = vitals,
            context = app,
            language = LanguageDetector.LANG_ENGLISH,
            sessionContext = sessionAfterTurn1
        )
        assertEquals(ConversationIntent.PROBLEM_CONFIRMATION, stage2Hinglish.intentHandled)
        assertNotNull(stage2Hinglish.repairPlan)
        assertNotNull(stage2Hinglish.autonomousBundle)
        assertTrue(stage2Hinglish.actions.isNotEmpty())
        assertTrue("Confirmed evidence should be compact & subsystem-scoped", stage2Hinglish.repairPlan!!.confirmedEvidence.size <= 2)

        // Hindi Turn 1 -> Stage 1 clarify only
        val stage1Hindi = service.buildStructuredFallbackResponse(
            userProblem = "मेरी बैटरी बहुत जल्दी खत्म हो रही है",
            vitals = vitals,
            context = app,
            language = LanguageDetector.LANG_HINDI,
            sessionContext = TroubleshootingSessionContext()
        )
        assertEquals(ConversationIntent.PROBLEM_REPORT, stage1Hindi.intentHandled)
        assertTrue(stage1Hindi.actions.isEmpty())
        assertTrue(stage1Hindi.repairPlan == null)
        assertFalse(stage1Hindi.replyText.contains("नमस्ते"))
        assertTrue(stage1Hindi.replyText.contains("?"))
    }

    @Test
    fun liveExecutionProgressCardShowsAndHidesGuidedFallbackByVerdict() {
        val completedTracker = LiveExecutionTracker(
            workflowId = "wf_ok",
            title = "Audio & Cache Fix",
            stages = listOf(
                LiveRepairStage("diagnose", "1. Telemetry Diagnose", "OK", LiveStageState.COMPLETED),
                LiveRepairStage("gate", "2. Gate", "1 auto", LiveStageState.COMPLETED),
                LiveRepairStage("strategy1", "3. Strategy #1", "Done", LiveStageState.COMPLETED),
                LiveRepairStage("verify", "4. Verify", "Verified", LiveStageState.COMPLETED),
                LiveRepairStage("recovery", "5. Recovery", "Standby", LiveStageState.SKIPPED)
            ),
            verdict = LiveRepairVerdict.COMPLETED,
            showGuidedFallback = false
        )
        val restrictedTracker = completedTracker.copy(
            workflowId = "wf_restricted",
            verdict = LiveRepairVerdict.OS_RESTRICTED,
            rollbackApplied = true,
            rollbackSummary = "Restored previous audio snapshot.",
            showGuidedFallback = true,
            guidedSummary = "Open Battery Saver Settings manually"
        )

        composeTestRule.setContent {
            MyApplicationTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    LiveExecutionProgressCard(
                        messageId = "done_msg",
                        tracker = completedTracker,
                        strings = AppStrings.English
                    )
                    LiveExecutionProgressCard(
                        messageId = "os_msg",
                        tracker = restrictedTracker,
                        strings = AppStrings.English
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("live_progress_card_done_msg").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("live_verdict_badge_done_msg").assertIsDisplayed()
        composeTestRule.onNodeWithTag("live_guided_fallback_done_msg").assertDoesNotExist()

        composeTestRule.onNodeWithTag("live_progress_card_os_msg").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithTag("live_verdict_badge_os_msg").assertIsDisplayed()
        composeTestRule.onNodeWithTag("live_guided_fallback_os_msg").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun englishDefaultAndCompleteHindiToggleParityAcrossGuidesAutoFixAndFormatters() = runBlocking {
        val viewModel = DoctorViewModel(app).apply {
            aiService = AiDoctorService(aiProxyUrl = "")
        }
        assertEquals("English", viewModel.currentLanguage.value)

        composeTestRule.setContent {
            MyApplicationTheme {
                ManualGuidesScreen(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        // Default English header reads "Guides"
        composeTestRule.onNodeWithText("Guides").assertIsDisplayed()

        // Toggle to Hindi -> header immediately updates to "गाइड्स"
        composeTestRule.runOnUiThread {
            viewModel.setLanguage("Hindi")
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("गाइड्स").assertIsDisplayed()

        // AutoFixEngine output fully localized into Hindi
        val vitals = RealDeviceDiagnostics.getDeviceVitals(app)
        val hiReport = AutoFixEngine.executeSmartScanAndFix(app, vitals, LanguageDetector.LANG_HINDI)
        assertTrue(hiReport.autoFixedItems.isNotEmpty())
        assertTrue(
            "Expected Devanagari title in Hindi AutoFixReport",
            Regex("[\\u0900-\\u097F]").containsMatchIn(hiReport.autoFixedItems.first().title)
        )
        assertTrue(
            "Expected Devanagari summary in Hindi AutoFixReport",
            Regex("[\\u0900-\\u097F]").containsMatchIn(hiReport.beforeSummary)
        )

        // LocalizedDiagnosticFormatter translates scanner verdict & URL safety summary cleanly to Hindi
        val verdictText = LocalizedDiagnosticFormatter.localizeScannerVerdict(
            ScanVerdict.SUSPICIOUS_UNKNOWN,
            LanguageDetector.LANG_HINDI
        )
        assertTrue(Regex("[\\u0900-\\u097F]").containsMatchIn(verdictText))
        assertTrue(verdictText.contains("संदिग्ध"))

        val urlSummary = LocalizedDiagnosticFormatter.localizeUrlSafetySummary(
            UrlSafetyReport(
                normalizedHost = "xn--pple-43d.com",
                isSuspicious = true,
                reasons = listOf("Punycode lookalike domain detected")
            ),
            LanguageDetector.LANG_HINDI
        )
        assertTrue(Regex("[\\u0900-\\u097F]").containsMatchIn(urlSummary))
        assertTrue(urlSummary.contains("डोमेन="))
    }

    private fun waitForViewModelIdle(viewModel: DoctorViewModel) {
        var elapsed = 0L
        while (viewModel.isAnalyzing.value && elapsed < 15_000L) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(40)
            elapsed += 40
        }
        ShadowLooper.idleMainLooper()
        assertFalse(viewModel.isAnalyzing.value)
    }

    private fun waitForAutonomousComplete(viewModel: DoctorViewModel, messageId: String) {
        var elapsed = 0L
        while (elapsed < 15_000L) {
            ShadowLooper.idleMainLooper()
            val bundle = viewModel.messages.value.firstOrNull { it.id == messageId }?.autonomousBundle
            if (bundle != null && bundle.isApprovedAndExecuted && !bundle.isExecuting) break
            Thread.sleep(50)
            elapsed += 50
        }
        ShadowLooper.idleMainLooper()
        val doneBundle = viewModel.messages.value.first { it.id == messageId }.autonomousBundle!!
        assertTrue("Expected autonomous batch execution to finish", doneBundle.isApprovedAndExecuted)
    }

    private fun waitForHistoryNonEmpty(viewModel: DoctorViewModel): List<com.example.data.model.DiagnosticHistoryItem> = runBlocking {
        val collectJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
            viewModel.historyItems.collect {}
        }
        try {
            var elapsed = 0L
            while (viewModel.historyItems.value.isEmpty() && elapsed < 15_000L) {
                ShadowLooper.idleMainLooper()
                Thread.sleep(50)
                elapsed += 50
            }
            ShadowLooper.idleMainLooper()
            assertTrue("Expected persisted diagnostic history in Room DB", viewModel.historyItems.value.isNotEmpty())
            viewModel.historyItems.value
        } finally {
            collectJob.cancel()
        }
    }
}
