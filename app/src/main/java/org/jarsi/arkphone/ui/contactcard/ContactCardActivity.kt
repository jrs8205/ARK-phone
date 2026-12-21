package org.jarsi.arkphone.ui.contactcard

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.net.toUri
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import org.jarsi.arkphone.messaging.MessagingNavigator
import org.jarsi.arkphone.telecom.CallRouter
import org.jarsi.arkphone.ui.components.contactActionIntent
import org.jarsi.arkphone.ui.components.openAppAction
import org.jarsi.arkphone.ui.components.openContactEditor
import org.jarsi.arkphone.ui.detail.CallDetailActivity
import org.jarsi.arkphone.ui.theme.ArkPhoneTheme

@AndroidEntryPoint
class ContactCardActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_CONTACT_ID = "org.jarsi.arkphone.extra.CONTACT_ID"

        fun intent(context: Context, contactId: Long): Intent =
            Intent(context, ContactCardActivity::class.java).putExtra(EXTRA_CONTACT_ID, contactId)
    }

    @Inject lateinit var callRouter: CallRouter

    @Inject lateinit var messagingNavigator: MessagingNavigator

    private val viewModel: ContactCardViewModel by viewModels()

    private var contactId: Long = -1L

    override fun onResume() {
        super.onResume()
        // Reload after a possible edit in the system contact editor.
        if (contactId >= 0) viewModel.load(contactId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        contactId = intent.getLongExtra(EXTRA_CONTACT_ID, -1L)
        if (contactId < 0) {
            finish()
            return
        }
        viewModel.load(contactId)
        setContent {
            ArkPhoneTheme(callRouter) {
                ContactCardScreen(
                    viewModel = viewModel,
                    onBack = ::finish,
                    onCall = { callRouter.placeCall(it) },
                    onMessage = { messagingNavigator.openConversation(this, it) },
                    onEmail = { open(Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", it, null))) },
                    onOpenAddress = {
                        open(Intent(Intent.ACTION_VIEW, ("geo:0,0?q=" + Uri.encode(it)).toUri()))
                    },
                    onOpenWebsite = { url ->
                        val target = if (url.contains("://")) url else "https://$url"
                        open(Intent(Intent.ACTION_VIEW, target.toUri()))
                    },
                    onOpenCallHistory = {
                        startActivity(CallDetailActivity.intent(this, it))
                    },
                    onOpenAppAction = { openAppAction(contactActionIntent(it)) },
                    onEdit = { openContactEditor(null, it.id, it.lookupKey) },
                    onShare = { details ->
                        details.lookupKey?.let { key ->
                            val vcard = Uri.withAppendedPath(
                                ContactsContract.Contacts.CONTENT_VCARD_URI,
                                key,
                            )
                            open(
                                Intent.createChooser(
                                    Intent(Intent.ACTION_SEND)
                                        .setType(ContactsContract.Contacts.CONTENT_VCARD_TYPE)
                                        .putExtra(Intent.EXTRA_STREAM, vcard)
                                        .apply {
                                            // The receiving app has no contacts
                                            // permission; the grant travels via
                                            // ClipData through the chooser.
                                            clipData = ClipData.newRawUri(null, vcard)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        },
                                    null,
                                ),
                            )
                        }
                    },
                )
            }
        }
    }

    private fun open(intent: Intent) {
        runCatching { startActivity(intent) }
    }
}
