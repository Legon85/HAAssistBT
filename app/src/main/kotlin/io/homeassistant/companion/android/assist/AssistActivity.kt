package io.homeassistant.companion.android.assist

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.snapshotFlow
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.lifecycle.withCreationCallback
import io.homeassistant.companion.android.BaseActivity
import io.homeassistant.companion.android.assist.service.AssistConversationService
import io.homeassistant.companion.android.assist.service.AssistVoiceInteractionService
import io.homeassistant.companion.android.assist.ui.AssistSheet
import io.homeassistant.companion.android.common.assist.AssistViewModelBase
import io.homeassistant.companion.android.common.compose.theme.HATheme
import io.homeassistant.companion.android.common.data.servers.ServerManager
import io.homeassistant.companion.android.common.util.SdkVersion
import io.homeassistant.companion.android.frontend.navigation.FrontendTarget
import io.homeassistant.companion.android.launch.LaunchActivity
import io.homeassistant.companion.android.launch.intentLaunchWithNavigateTo
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class AssistActivity : BaseActivity() {

    @Inject
    lateinit var audioStrategyFactory: AssistAudioStrategyFactory

    private val wakeWordPhrase: String? by lazy {
        intent.getStringExtra(EXTRA_FROM_WAKE_WORD_PHRASE)
    }

    private val viewModel: AssistViewModel by viewModels(
        extrasProducer = {
            defaultViewModelCreationExtras.withCreationCallback<AssistViewModel.Factory> { factory ->
                factory.create(
                    audioStrategyFactory.create(
                        applicationContext,
                        wakeWordPhrase,
                        bluetoothVoiceCommand = wakeWordPhrase == null,
                    ),
                )
            }
        },
    )

    private var contextIsLocked = true
    private val conversationToken = UUID.randomUUID().toString()
    private var externalVoiceRequest = false
    private var serviceRequested = false
    private var serviceAttempted = false
    private var activityResumed = false

    private fun isExternalVoiceRequest(intent: Intent): Boolean =
        intent.getStringExtra(EXTRA_FROM_WAKE_WORD_PHRASE) == null &&
            intent.getBooleanExtra(EXTRA_START_LISTENING, true) &&
            intent.action in listOf(
                Intent.ACTION_ASSIST,
                Intent.ACTION_VOICE_COMMAND,
                "android.intent.action.VOICE_ASSIST",
            )

    private fun requestVoiceServiceIfVisible() {
        if (!externalVoiceRequest || !activityResumed || serviceAttempted ||
            !viewModel.externalVoiceSessionActive || !hasRecordingPermission() || viewModel.shouldFinish
        ) return
        serviceAttempted = true
        serviceRequested = AssistConversationService.request(this, conversationToken)
    }

    companion object {
        private const val EXTRA_SERVER = "server"
        private const val EXTRA_PIPELINE = "pipeline"
        private const val EXTRA_START_LISTENING = "start_listening"
        private const val EXTRA_FROM_FRONTEND = "from_frontend"
        private const val EXTRA_FROM_WAKE_WORD_PHRASE = "from_wake_word_phrase"

        fun newInstance(
            context: Context,
            serverId: Int = -1,
            pipelineId: String? = null,
            startListening: Boolean = true,
            fromFrontend: Boolean = true,
            wakeWordPhrase: String? = null,
        ): Intent {
            return Intent(context, AssistActivity::class.java).apply {
                putExtra(EXTRA_SERVER, serverId)
                putExtra(EXTRA_PIPELINE, pipelineId)
                putExtra(EXTRA_START_LISTENING, startListening)
                putExtra(EXTRA_FROM_FRONTEND, fromFrontend)
                putExtra(EXTRA_FROM_WAKE_WORD_PHRASE, wakeWordPhrase)
            }
        }
    }

    private val requestPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) requestVoiceServiceIfVisible()
        viewModel.onPermissionResult(granted)
        if (!granted && externalVoiceRequest) viewModel.endExternalVoiceSession()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        externalVoiceRequest = isExternalVoiceRequest(intent)
        updateShowWhenLocked()

        // Resolve the lazy Hilt ViewModel outside snapshotFlow's read-only snapshot.
        // Its constructor creates and populates Compose state, which must be writable.
        val assistViewModel = viewModel

        // Do not depend on a resumed Compose window for closing a voice session.
        lifecycleScope.launch {
            snapshotFlow { assistViewModel.shouldFinish to assistViewModel.externalVoiceSessionActive }
                .collect { (shouldFinish, active) ->
                    if (!active && serviceRequested) {
                        serviceRequested = false
                        AssistConversationService.stop(this@AssistActivity, conversationToken)
                    }
                    if (shouldFinish && !isFinishing) finish()
                }
        }
        lifecycleScope.launch {
            AssistConversationService.session.collect { session ->
                if (serviceRequested && (
                        session == null || session.token != conversationToken ||
                            session.status == AssistConversationService.Status.STOP_REQUESTED
                        )
                ) {
                    serviceRequested = false
                    viewModel.endExternalVoiceSession()
                }
            }
        }

        if (savedInstanceState == null) {
            lifecycleScope.launch {
                if (!viewModel.isRegistered()) {
                    startActivity(Intent(this@AssistActivity, LaunchActivity::class.java))
                    finish()
                }
            }

            viewModel.onCreate(
                hasPermission = hasRecordingPermission(),
                serverId = if (intent.hasExtra(EXTRA_SERVER)) {
                    intent.getIntExtra(EXTRA_SERVER, ServerManager.SERVER_ID_ACTIVE)
                } else {
                    null
                },
                pipelineId = if (intent.hasExtra(EXTRA_PIPELINE)) {
                    intent.getStringExtra(EXTRA_PIPELINE) ?: AssistViewModelBase.PIPELINE_LAST_USED
                } else {
                    AssistViewModelBase.PIPELINE_LAST_USED
                },
                startListening = if (intent.hasExtra(EXTRA_START_LISTENING)) {
                    intent.getBooleanExtra(EXTRA_START_LISTENING, true)
                } else if (intent.action == Intent.ACTION_VOICE_COMMAND) {
                    // Always start listening if triggered via the voice command (e.g., from a BT headset).
                    true
                } else {
                    null
                },
                wakeWordPhrase = intent.getStringExtra(EXTRA_FROM_WAKE_WORD_PHRASE),
                externalVoiceRequest = externalVoiceRequest,
            )
        }

        val fromFrontend = intent.getBooleanExtra(EXTRA_FROM_FRONTEND, false)

        setContent {
            if (viewModel.shouldFinish) {
                finish()
                return@setContent
            }

            if (viewModel.pendingWakeWordConfirmation) {
                return@setContent
            }

            HATheme {
                AssistSheet(
                    conversation = viewModel.conversation,
                    pipelines = viewModel.pipelines,
                    inputMode = viewModel.inputMode,
                    fromFrontend = fromFrontend,
                    currentPipeline = viewModel.currentPipeline,
                    onSelectPipeline = viewModel::changePipeline,
                    onManagePipelines =
                    if (fromFrontend && viewModel.userCanManagePipelines) {
                        {
                            startActivity(
                                intentLaunchWithNavigateTo(
                                    FrontendTarget.Path("config/voice-assistants/assistants"),
                                    ServerManager.SERVER_ID_ACTIVE,
                                ).apply {
                                    flags += Intent.FLAG_ACTIVITY_NEW_TASK // Delivers data in onNewIntent
                                },
                            )
                            finish()
                        }
                    } else {
                        null
                    },
                    onChangeInput = viewModel::onChangeInput,
                    onTextInput = viewModel::onTextInput,
                    onMicrophoneInput = viewModel::onMicrophoneInput,
                    onHide = { finish() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        requestVoiceServiceIfVisible()
        viewModel.setPermissionInfo(hasRecordingPermission()) {
            requestPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onPause() {
        activityResumed = false
        // An explicitly started session may continue across Activity pauses only
        // while its microphone FGS is authorized (or awaiting promotion).
        // A permission dialog can pause the Activity before capture has started.
        val keepConversation = externalVoiceRequest && (
            AssistConversationService.isRequested(conversationToken) || !hasRecordingPermission()
            )
        viewModel.onPause(keepExternalVoiceSession = keepConversation)
        if (!keepConversation) AssistConversationService.stop(this, conversationToken)
        super.onPause()
    }

    override fun onDestroy() {
        AssistConversationService.stop(this, conversationToken)
        viewModel.onDestroy()
        super.onDestroy()
        // This is a safety net: if the listener did not properly start, we still want to
        // resume.
        AssistVoiceInteractionService.resumeListening(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        this.intent = intent
        if (isExternalVoiceRequest(intent)) externalVoiceRequest = true

        val isLocked = getSystemService<KeyguardManager>()?.isKeyguardLocked ?: false
        val lockedMatches = contextIsLocked == isLocked
        updateShowWhenLocked(isLocked)
        viewModel.setPermissionInfo(hasRecordingPermission()) {
            requestPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
        viewModel.onNewIntent(intent, lockedMatches, externalVoiceRequest = isExternalVoiceRequest(intent))
        if (viewModel.externalVoiceSessionActive) requestVoiceServiceIfVisible()
    }

    /** Set flags to show dialog when (un)locked, and prevent unlocked dialogs from resuming while locked **/
    private fun updateShowWhenLocked(isLocked: Boolean? = null) {
        val locked = isLocked ?: getSystemService<KeyguardManager>()?.isKeyguardLocked ?: false
        contextIsLocked = locked
        if (locked) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER)
            if (!SdkVersion.isAtLeast(Build.VERSION_CODES.O_MR1)) {
                @Suppress("DEPRECATION")
                window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            } else {
                setShowWhenLocked(true)
                // Headset and hardware-button requests must not wake a dark display.
                setTurnScreenOn(!externalVoiceRequest)
            }
        } else {
            if (!SdkVersion.isAtLeast(Build.VERSION_CODES.O_MR1)) {
                @Suppress("DEPRECATION")
                window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
            } else {
                setShowWhenLocked(false)
                setTurnScreenOn(false)
            }
        }
    }

    private fun hasRecordingPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}
