package com.tiggy.bako

import android.content.Context
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.tiggy.bako.api.LocalApiServerController
import com.tiggy.bako.data.AppDomain
import com.tiggy.bako.data.AppLanguageManager
import com.tiggy.bako.data.AppThemeManager
import com.tiggy.bako.peer.ComputeTargetManager
import com.tiggy.bako.pets.PetRepository
import com.tiggy.bako.pets.overlay.FloatingPetController
import com.tiggy.bako.pets.room.CompanionRoomStore
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.compose.setContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.engine.LocalInferenceCoordinator
import com.tiggy.bako.ui.BakoLaunchSplash
import com.tiggy.bako.ui.LocalOmniPalette
import com.tiggy.bako.ui.OmniColors
import com.tiggy.bako.ui.OmniTheme
import com.tiggy.bako.ui.ProvideOmniLocalization
import com.tiggy.bako.ui.QwenApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

class MainActivity : ComponentActivity() {
    override fun attachBaseContext(newBase: Context) { val selected = AppLanguageManager.current(newBase); super.attachBaseContext(AppLanguageManager.localizedContext(newBase, selected)) }
    private val inferenceCoordinator: LocalInferenceCoordinator
        get() = LocalInferenceCoordinator.shared
    private val viewModel: QwenViewModel by viewModels { appFactory { QwenViewModel(application, inferenceCoordinator) } }
    private val llmViewModel: LlmViewModel by viewModels { appFactory { LlmViewModel(application, inferenceCoordinator) } }
    private val decisionViewModel: DecisionViewModel by viewModels { appFactory { DecisionViewModel(application, inferenceCoordinator) } }
    private val hubViewModel: ModelHubViewModel by viewModels { appFactory { ModelHubViewModel(application) } }
    private val kbViewModel: KnowledgeBaseViewModel by viewModels { appFactory { KnowledgeBaseViewModel(application, inferenceCoordinator) } }
    private val speechViewModel: SpeechViewModel by viewModels { appFactory { SpeechViewModel(application, inferenceCoordinator) } }
    private val transcribeViewModel: TranscribeViewModel by viewModels { appFactory { TranscribeViewModel(application) } }
    private val ocrViewModel: OcrViewModel by viewModels { appFactory { OcrViewModel(application) } }
    private val imageEnhanceViewModel: ImageEnhanceViewModel by viewModels { appFactory { ImageEnhanceViewModel(application) } }
    private var appMounted by mutableStateOf(false)
    private var pendingConnectIntent: Intent? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initialThemeMode = AppThemeManager.current(this)
        AppThemeManager.syncSystemNightMode(this, initialThemeMode)
        com.tiggy.bako.diagnostics.DiagnosticsBreadcrumbs.installCrashHandler(applicationContext)
        com.tiggy.bako.diagnostics.DiagnosticsBreadcrumbs.record(applicationContext, "app", "onCreate v${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})")
        com.tiggy.bako.engine.NativeProcessEnv.ensureWritableTempEnv(applicationContext)
        AppLanguageManager.current(this)
        // A saved Bundle can also come from process death. Only skip the splash
        // for a previously mounted Activity with retained non-configuration state.
        @Suppress("DEPRECATION")
        val warmReady = savedInstanceState?.getBoolean(STATE_APP_MOUNTED, false) == true &&
            lastNonConfigurationInstance != null && llmViewModel.state.value.ready
        if (warmReady) {
            appMounted = true
            ensureDeferredAppInit()
        }
        pendingConnectIntent = if (savedInstanceState == null) intent else null
        setContent {
            val themeMode by AppThemeManager.themeMode.collectAsStateWithLifecycle()
            val appLanguage by AppLanguageManager.language.collectAsStateWithLifecycle()
            ProvideOmniLocalization(appLanguage) {
                OmniTheme(themeMode) {
                    val dark = LocalOmniPalette.current.dark; SideEffect { WindowInsetsControllerCompat(window, window.decorView).apply { isAppearanceLightStatusBars = !dark; isAppearanceLightNavigationBars = !dark } }
                    Surface(modifier = Modifier.fillMaxSize(), color = OmniColors.Background) {
                        var splashDismissed by remember { mutableStateOf(warmReady) }
                        val splashAlpha = remember { Animatable(if (warmReady) 0f else 1f) }
                        if (!splashDismissed) {
                            LaunchedEffect(Unit) {
                                // Two frame ticks guarantee Frame 1 of BakoLaunchSplash finishes traversal/draw
                                // before ViewModels and native libraries initialize on the main thread.
                                withFrameNanos { }
                                withFrameNanos { }
                                ensureDeferredAppInit()
                                appMounted = true
                                val intentToDispatch = pendingConnectIntent
                                pendingConnectIntent = null
                                dispatchConnectIntent(intentToDispatch)
                                val readyInTime = withTimeoutOrNull(2500L) {
                                    llmViewModel.state.first { it.ready }
                                    true
                                } ?: false
                                if (readyInTime) {
                                    val insetsDeadline = SystemClock.elapsedRealtime() + 120L
                                    while (window.decorView.rootWindowInsets == null && SystemClock.elapsedRealtime() < insetsDeadline) {
                                        withFrameNanos { }
                                    }
                                    withFrameNanos { }
                                    withFrameNanos { }
                                }
                                splashAlpha.animateTo(0f, animationSpec = tween(durationMillis = 160))
                                splashDismissed = true
                            }
                        }
                        Box(Modifier.fillMaxSize()) {
                            if (appMounted) {
                                Box(Modifier.fillMaxSize().then(if (!splashDismissed) Modifier.clearAndSetSemantics {} else Modifier)) {
                                    QwenApp(viewModel = viewModel, llmViewModel = llmViewModel, decisionViewModel = decisionViewModel, hubViewModel = hubViewModel, kbViewModel = kbViewModel,
                                        speechViewModel = speechViewModel, transcribeViewModel = transcribeViewModel, ocrViewModel = ocrViewModel, imageEnhanceViewModel = imageEnhanceViewModel)
                                }
                            }
                            if (!splashDismissed) {
                                BakoLaunchSplash(alpha = splashAlpha.value)
                            }
                        }
                    }
                }
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(STATE_APP_MOUNTED, appMounted)
        super.onSaveInstanceState(outState)
    }

    private fun ensureDeferredAppInit() {
        LocalApiServerController.ensureInitialized(this)
        ComputeTargetManager.ensureInitialized(this, LocalApiServerController::localServerId)
        PetRepository.ensureInitialized(this)
        CompanionRoomStore.ensureInitialized(this)
        FloatingPetController.ensureInitialized(this)
        com.tiggy.bako.telemetry.PerformanceTelemetryHub.ensureInitialized(this)
    }
    override fun onStart() { super.onStart(); FloatingPetController.setAppInForeground(this, true); com.tiggy.bako.telemetry.PerformanceTelemetryHub.setAppForeground(true) }
    override fun onStop() { super.onStop(); FloatingPetController.setAppInForeground(this, false); com.tiggy.bako.telemetry.PerformanceTelemetryHub.setAppForeground(false) }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (appMounted) { dispatchConnectIntent(intent) } else { pendingConnectIntent = intent }
    }
    private fun dispatchConnectIntent(intent: Intent?) {
        if (intent == null) return
        val requestedDomain = intent.getStringExtra(EXTRA_OPEN_DOMAIN)
        if (!requestedDomain.isNullOrBlank()) {
            val targetDomain = AppDomain.entries.firstOrNull { it.name.equals(requestedDomain, ignoreCase = true) }
            if (targetDomain != null) { viewModel.setDomain(targetDomain) }
        }
        if (intent.getBooleanExtra(EXTRA_FOCUS_URGENT, false)) {
            viewModel.setDomain(AppDomain.Conversation); val convId = PetRepository.state.value.liveStatus.activeConversationId
            if (!convId.isNullOrBlank()) { llmViewModel.selectConversation(convId) }
        }
        val dataStr = intent.dataString
        if (!dataStr.isNullOrBlank() && dataStr.startsWith("bako://connect", ignoreCase = true)) {
            ComputeTargetManager.handleIncomingConnectUri(this, dataStr)
            return
        }
        if (intent.action == NfcAdapter.ACTION_NDEF_DISCOVERED) {
            val rawMsgs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES, NdefMessage::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayExtra(NfcAdapter.EXTRA_NDEF_MESSAGES)
            }
            rawMsgs?.forEach { msg ->
                val ndef = msg as? NdefMessage ?: return@forEach
                ndef.records.forEach { rec ->
                    val uri = rec.toUri()?.toString()
                    if (!uri.isNullOrBlank() && uri.startsWith("bako://connect", ignoreCase = true)) {
                        ComputeTargetManager.handleIncomingConnectUri(this, uri)
                        return
                    }
                }
            }
        }
    }
    companion object {
        private const val STATE_APP_MOUNTED = "bako.appMounted"
        const val EXTRA_OPEN_DOMAIN = "com.tiggy.bako.EXTRA_OPEN_DOMAIN"
        const val EXTRA_FOCUS_URGENT = "com.tiggy.bako.EXTRA_FOCUS_URGENT"
    }
}

private inline fun <reified T : ViewModel> appFactory(crossinline create: () -> T) =
    object : ViewModelProvider.Factory {
        override fun <U : ViewModel> create(modelClass: Class<U>): U {
            require(modelClass.isAssignableFrom(T::class.java)) { "未知 ViewModel：${modelClass.name}" }
            @Suppress("UNCHECKED_CAST")
            return create() as U
        }
    }
