package org.jarsi.arkphone.ui.conversation

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.MessageTemplateRepository
import org.jarsi.arkphone.messaging.MmsDownloader
import org.jarsi.arkphone.telecom.CallRouter
import org.jarsi.arkphone.ui.contactcard.ContactCardActivity
import org.jarsi.arkphone.ui.theme.ArkPhoneTheme
import javax.inject.Inject

@AndroidEntryPoint
class ConversationActivity : ComponentActivity() {

    companion object {
        const val EXTRA_EDIT_ID = "org.jarsi.arkphone.extra.EDIT_ID"
        const val EXTRA_THREAD_ID = "org.jarsi.arkphone.extra.THREAD_ID"
        const val EXTRA_INITIAL_BODY = "org.jarsi.arkphone.extra.INITIAL_BODY"
        const val EXTRA_KEYPAD = "org.jarsi.arkphone.extra.KEYPAD"
        const val EXTRA_INITIAL_IMAGE = "org.jarsi.arkphone.extra.INITIAL_IMAGE"
        private const val STATE_BODY_USED = "org.jarsi.arkphone.state.BODY_USED"
        private const val STATE_IMAGE_PENDING = "org.jarsi.arkphone.state.IMAGE_PENDING"

        fun intent(
            context: Context,
            threadId: Long,
            initialBody: String? = null,
            initialImage: Uri? = null,
        ): Intent =
            Intent(context, ConversationActivity::class.java)
                .putExtra(EXTRA_THREAD_ID, threadId)
                .putExtra(EXTRA_INITIAL_BODY, initialBody)
                .putExtra(EXTRA_INITIAL_IMAGE, initialImage)
    }

    @Inject lateinit var callRouter: CallRouter

    @Inject lateinit var mmsDownloader: MmsDownloader
    @Inject lateinit var templates: MessageTemplateRepository

    private val viewModel: ConversationViewModel by viewModels()

    private var initialImage: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val threadId = intent.getLongExtra(EXTRA_THREAD_ID, -1L)
        if (threadId < 0) {
            finish()
            return
        }
        val consumed = savedInstanceState?.getBoolean(STATE_BODY_USED) == true
        val keypad = intent.getBooleanExtra(EXTRA_KEYPAD, false)
        viewModel.open(
            threadId,
            intent.getStringExtra(EXTRA_INITIAL_BODY).takeUnless { consumed },
            intent.getStringExtra(EXTRA_EDIT_ID).takeIf { savedInstanceState == null },
            fromKeypad = keypad,
        )
        initialImage = IntentCompat.getParcelableExtra(intent, EXTRA_INITIAL_IMAGE, Uri::class.java)
        // After process death the ViewModel is new and has lost the shared
        // attachment; re-attach it unless the user already sent or removed it
        // (the saved flag remembers which).
        val imagePending = savedInstanceState?.getBoolean(STATE_IMAGE_PENDING, false) ?: true
        if (imagePending) {
            initialImage?.let(viewModel::onAttachImage)
        }
        setContent {
            ArkPhoneTheme {
                val unavailable by viewModel.keypadUnavailable.collectAsStateWithLifecycle()
                if (unavailable) {
                    LaunchedEffect(Unit) {
                        Toast.makeText(this@ConversationActivity, R.string.dialpad_sms_failed, Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    return@ArkPhoneTheme
                }
                val rows by templates.templates.collectAsStateWithLifecycle(initialValue = emptyList())
                ConversationScreen(
                    viewModel = viewModel,
                    templates = rows,
                    fromTemplate = keypad && intent.getStringExtra(EXTRA_INITIAL_BODY) != null,
                    onBack = ::finish,
                    onCall = { callRouter.placeCall(it) },
                    onOpenContact = { contactId ->
                        startActivity(ContactCardActivity.intent(this, contactId))
                    },
                    onRetryDownload = { messageId ->
                        lifecycleScope.launch { mmsDownloader.retryDownload(messageId) }
                    },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val editor = viewModel.composer?.draft
        outState.putBoolean(STATE_BODY_USED, editor?.ready == true && editor.conflict == null)
        outState.putBoolean(
            STATE_IMAGE_PENDING,
            initialImage != null && viewModel.currentAttachment() == initialImage,
        )
    }
}
