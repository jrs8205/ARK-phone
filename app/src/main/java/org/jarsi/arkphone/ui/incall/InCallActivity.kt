package org.jarsi.arkphone.ui.incall

import android.app.ActivityManager
import androidx.activity.result.contract.ActivityResultContracts
import org.jarsi.arkphone.telecom.canAnswerArkCall
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import org.jarsi.arkphone.telecom.CallController
import org.jarsi.arkphone.telecom.CallNotifications
import org.jarsi.arkphone.telecom.CallStatus
import org.jarsi.arkphone.ui.contactcard.ContactCardActivity
import org.jarsi.arkphone.ui.theme.ArkPhoneTheme
import javax.inject.Inject

@AndroidEntryPoint
class InCallActivity : ComponentActivity() {

    companion object {
        internal fun removeTask(context: Context) {
            val component = ComponentName(context, InCallActivity::class.java)
            val manager = context.getSystemService(ActivityManager::class.java)
            for (task in manager.appTasks) {
                try {
                    if (task.taskInfo.baseIntent.component == component) task.finishAndRemoveTask()
                } catch (_: IllegalArgumentException) {
                    // The system or the user already removed this task.
                }
            }
        }

        fun intent(context: Context): Intent =
            Intent(context, InCallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }

    @Inject lateinit var callController: CallController

    @Inject lateinit var notifications: CallNotifications

    // A permission dialog can pause us while the call controls remain on screen.
    override fun onStart() {
        super.onStart()
        notifications.callScreenVisible(true)
    }

    override fun onStop() {
        if (!isChangingConfigurations) notifications.callScreenVisible(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        callController.onInCallUiVisibility(true)
    }

    override fun onPause() {
        // Leaving this screen mid-call means the user is USING the display;
        // the proximity screen-off must let go of it.
        callController.onInCallUiVisibility(false)
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON,
            )
        }
        answerFromIntent(intent)
        setContent {
            ArkPhoneTheme {
                val viewModel: InCallViewModel = hiltViewModel()
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val darkIcons = darkBars(callScheme(MaterialTheme.colorScheme, uiState.look?.color, uiState.look?.bitmap != null))
                LaunchedEffect(darkIcons) {
                    val style = if (darkIcons) SystemBarStyle.light(0, 0) else SystemBarStyle.dark(0)
                    enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
                }
                val call = uiState.call
                var errorDismissed by rememberSaveable(call?.id) { mutableStateOf(false) }
                val disconnectError = call?.disconnectError
                    ?.takeIf { call.status == CallStatus.DISCONNECTED && !errorDismissed }
                // This screen is alone in its own Recents task (Google
                // dialer model), so removing the task only removes the call
                // screen — the main app, if open, stays exactly where it was.
                val close = { finishAndRemoveTask() }
                InCallFinishGuard(
                    // An error explanation stays up until the user dismisses
                    // it — without this the guard would close the screen (or
                    // the whole app) before the text can be read.
                    hasCall = (call != null && call.status != CallStatus.DISCONNECTED) ||
                        disconnectError != null,
                    onFinish = close,
                )
                CallScreen(
                    uiState = uiState,
                    actions = viewModel,
                    onOpenContactCard = { contactId ->
                        startActivity(ContactCardActivity.intent(this, contactId))
                    },
                )
                disconnectError?.let { error ->
                    DisconnectErrorDialog(
                        error = error,
                        onDismiss = {
                            errorDismissed = true
                            callController.clearEndedCall()
                            close()
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        answerFromIntent(intent)
    }

    private var waitingForMic: String? = null
    private val requestMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val id = waitingForMic
        waitingForMic = null
        if (granted && id != null && canAnswerArkCall()) callController.answer(id)
    }

    private fun answerFromIntent(intent: Intent?) {
        if (intent?.action == CallNotifications.ACTION_ANSWER) {
            val id = intent.getStringExtra(CallNotifications.EXTRA_CALL_ID) ?: return
            intent.action = null
            val call = callController.calls.value.firstOrNull { it.id == id && it.status == CallStatus.RINGING } ?: return
            if (call.viaArkCall && !canAnswerArkCall()) {
                waitingForMic = id
                requestMic.launch(android.Manifest.permission.RECORD_AUDIO)
            } else {
                callController.answer(id)
            }
        }
    }
}
