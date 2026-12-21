package org.jarsi.arkphone.ui.components

import android.content.ActivityNotFoundException
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import android.provider.ContactsContract.Intents.Insert
import android.widget.Toast
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.model.ContactAppAction
import org.jarsi.arkphone.ui.contactcard.ContactCardActivity
import org.jarsi.arkphone.util.isContactNumber

@Composable
internal fun ContactMenuItems(number: String?, contactId: Long?, lookupKey: String?, dismiss: () -> Unit) {
    if (contactId == null && !isContactNumber(number)) return
    val context = LocalContext.current
    val haptics = rememberHaptics()
    if (contactId != null) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.show_contact)) },
            onClick = {
                haptics.click()
                dismiss()
                context.startActivity(ContactCardActivity.intent(context, contactId))
            },
        )
    }
    DropdownMenuItem(
        text = {
            Text(stringResource(if (contactId == null) R.string.add_to_contacts else R.string.contact_card_edit))
        },
        onClick = {
            haptics.click()
            dismiss()
            context.openContactEditor(number, contactId, lookupKey)
        },
    )
}

internal fun Context.openContactEditor(number: String?, contactId: Long?, lookupKey: String?) {
    if (!launchContactEditor(number, contactId, lookupKey, ::startActivity)) actionUnavailable()
}

internal fun launchContactEditor(
    number: String?,
    contactId: Long?,
    lookupKey: String?,
    launch: (Intent) -> Unit,
): Boolean {
    if (contactId != null) {
        val uri = lookupKey?.takeIf { it.isNotBlank() }?.let { Contacts.getLookupUri(contactId, it) }
            ?: ContentUris.withAppendedId(Contacts.CONTENT_URI, contactId)
        val edit = Intent(Intent.ACTION_EDIT).setDataAndType(uri, Contacts.CONTENT_ITEM_TYPE)
            .putExtra("finishActivityOnSaveCompleted", true)
        return tryOpen(edit, launch)
    }
    if (!isContactNumber(number)) return false
    val choose = Intent(Intent.ACTION_INSERT_OR_EDIT).setType(Contacts.CONTENT_ITEM_TYPE)
        .putExtra(Insert.PHONE, number)
    // Resolve by starting it. Package visibility can hide a usable editor from queries.
    if (tryOpen(choose, launch)) return true
    val insert = Intent(Intent.ACTION_INSERT).setType(Contacts.CONTENT_TYPE).putExtra(Insert.PHONE, number)
    return tryOpen(insert, launch)
}

internal fun contactActionIntent(action: ContactAppAction): Intent =
    Intent(Intent.ACTION_VIEW).setDataAndType(
        ContentUris.withAppendedId(Data.CONTENT_URI, action.dataId),
        action.mimeType,
    )

internal fun Context.openAppAction(intent: Intent) {
    if (!tryOpen(intent, ::startActivity)) actionUnavailable()
}

private fun tryOpen(intent: Intent, launch: (Intent) -> Unit): Boolean = try {
    launch(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

private fun Context.actionUnavailable() {
    Toast.makeText(this, R.string.action_unavailable, Toast.LENGTH_SHORT).show()
}
