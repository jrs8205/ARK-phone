package org.jarsi.arkphone

import org.jarsi.arkphone.messaging.MessagingNavigator
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.jarsi.arkphone.data.MessagesRepository
import org.jarsi.arkphone.messaging.SmsRole
import org.jarsi.arkphone.telecom.BlockedCallNotifier
import org.jarsi.arkphone.telecom.CallController
import org.jarsi.arkphone.data.SettingsCache
import org.jarsi.arkphone.telecom.CallRouter
import org.jarsi.arkphone.telecom.DefaultDialerManager
import org.jarsi.arkphone.telecom.MissedCallNotifier
import org.jarsi.arkphone.ui.conversation.ConversationActivity
import org.jarsi.arkphone.ui.messages.NewMessageActivity
import org.jarsi.arkphone.ui.navigation.MainScreen
import org.jarsi.arkphone.ui.onboarding.OnboardingScreen
import org.jarsi.arkphone.ui.theme.ArkPhoneTheme

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    companion object {
        /** The launcher alias whose tap lands on the Messages tab. */
        private const val MESSAGES_LAUNCHER = "org.jarsi.arkphone.MessagesLauncher"

        internal fun opensMessages(intent: Intent?): Boolean =
            intent?.component?.className == MESSAGES_LAUNCHER
    }

    @Inject lateinit var callController: CallController
    @Inject lateinit var callRouter: CallRouter
    @Inject lateinit var settingsCache: SettingsCache
    @Inject lateinit var defaultDialerManager: DefaultDialerManager
    @Inject lateinit var missedCallNotifier: MissedCallNotifier
    @Inject lateinit var blockedCallNotifier: BlockedCallNotifier
    @Inject lateinit var smsRole: SmsRole
    @Inject lateinit var navigator: MessagingNavigator
    @Inject lateinit var messagesRepository: MessagesRepository

    private val dialRequest = mutableStateOf<String?>(null)
    private val messagesRequest = mutableStateOf(false)
    private val shortcutRequest = mutableStateOf<AppShortcut?>(null)
    private val isDefault = mutableStateOf(false)
    private val hasPermissions = mutableStateOf(false)
    private val unreadMessages = mutableStateOf(0)

    // The Messages tab refreshes its own role state on resume.
    private val smsRoleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { }

    private val roleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { refreshSetupState() }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refreshSetupState() }

    // The Messages tab asks for SMS access contextually; the tab's resume
    // refresh picks the grant up, so no callback state is needed here.
    private val smsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            readDialIntent(intent)
        } else {
            dialRequest.value = savedInstanceState.getString("pendingNumber")
            messagesRequest.value = savedInstanceState.getBoolean("pendingMessages")
            shortcutRequest.value = AppShortcut.from(savedInstanceState.getString("pendingShortcut"))
        }
        refreshSetupState()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                messagesRepository.conversations()
                    .map { conversations -> conversations.count { it.unread } }
                    .collect { unreadMessages.value = it }
            }
        }
        setContent {
            ArkPhoneTheme(callRouter, settingsCache) {
                var onboardingDismissed by rememberSaveable { mutableStateOf(false) }
                val requestedNumber by dialRequest
                val defaultDialer by isDefault
                val permissionsGranted by hasPermissions
                val setupComplete = defaultDialer && permissionsGranted

                if (!setupComplete && !onboardingDismissed) {
                    OnboardingScreen(
                        onRequestRole = { roleLauncher.launch(defaultDialerManager.requestIntent()) },
                        onRequestPermissions = { permissionLauncher.launch(defaultDialerManager.requestablePermissions()) },
                        onDone = { onboardingDismissed = true },
                        isDefaultDialer = defaultDialer,
                        hasPermissions = permissionsGranted,
                    )
                } else {
                    val calls by callController.calls.collectAsStateWithLifecycle()
                    MainScreen(
                        calls = calls,
                        onCall = { number -> callRouter.placeCall(number) },
                        onVoicemail = { callRouter.placeVoicemailCall() },
                        onRequestPermissions = { permissionLauncher.launch(defaultDialerManager.requestablePermissions()) },
                        showDefaultDialerBanner = !defaultDialer,
                        onRequestDefaultDialer = { roleLauncher.launch(defaultDialerManager.requestIntent()) },
                        requestedNumber = requestedNumber,
                        onRequestedNumberConsumed = { dialRequest.value = null },
                        messagesRequested = messagesRequest.value,
                        onMessagesRequestConsumed = { messagesRequest.value = false },
                        shortcut = shortcutRequest.value,
                        onShortcutConsumed = { shortcutRequest.value = null },
                        onComposeShortcut = {
                            if (smsRole.isHeld() && checkSelfPermission(Manifest.permission.READ_SMS) ==
                                PackageManager.PERMISSION_GRANTED
                            ) {
                                startActivity(NewMessageActivity.intent(this))
                            }
                        },
                        onRequestSmsPermission = {
                            smsPermissionLauncher.launch(Manifest.permission.READ_SMS)
                        },
                        onOpenLocal = { navigator.openConversation(this, it, fromLocalRow = true) },
                        onOpenThread = { threadId ->
                            startActivity(ConversationActivity.intent(this, threadId))
                        },
                        onNewMessage = {
                            startActivity(NewMessageActivity.intent(this))
                        },
                        onRequestSmsRole = {
                            smsRole.requestIntent()?.let(smsRoleLauncher::launch)
                        },
                        unreadMessages = unreadMessages.value,
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingNumber", dialRequest.value)
        outState.putBoolean("pendingMessages", messagesRequest.value)
        outState.putString("pendingShortcut", shortcutRequest.value?.action)
    }

    override fun onResume() {
        super.onResume()
        refreshSetupState()
        missedCallNotifier.onCallLogShown()
        blockedCallNotifier.onSeen()
    }

    override fun onPause() {
        missedCallNotifier.onCallLogHidden()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readDialIntent(intent)
    }

    private fun readDialIntent(intent: Intent?) {
        val shortcut = AppShortcut.from(intent?.action)
        val dial = intent?.action == Intent.ACTION_DIAL || intent?.action == Intent.ACTION_VIEW
        val messages = opensMessages(intent)
        if (!dial && !messages && shortcut == null) return
        // Only the latest navigation request should survive onboarding.
        dialRequest.value = if (dial) intent.data?.schemeSpecificPart ?: "" else null
        messagesRequest.value = messages && !dial && shortcut == null
        shortcutRequest.value = shortcut
    }

    private fun refreshSetupState() {
        isDefault.value = defaultDialerManager.isDefaultDialer()
        hasPermissions.value = defaultDialerManager.hasCorePermissions()
    }
}
