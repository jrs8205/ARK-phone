package org.jarsi.arkphone.telecom

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import org.jarsi.arkphone.data.model.ContactAppAction

data class ChatLink(val packageName: String, val uri: Uri, val label: String = packageName) {
    fun intent(): Intent = Intent(Intent.ACTION_VIEW, uri).setPackage(packageName)
    internal fun withText(text: String): ChatLink =
        copy(uri = uri.buildUpon().appendQueryParameter("text", text).build())
}

/** Only test local handlers. No browser fallback or remote account discovery. */
internal fun chatLinks(number: String, region: String?, handles: (Intent) -> Boolean): List<ChatLink> {
    val digits = chatDigits(number, region) ?: return emptyList()
    val whatsApp = whatsAppChatUri(digits)
    val telegram = "tg://resolve?phone=$digits".toUri()
    return buildList {
        fun offer(pkg: String, uri: Uri): Boolean {
            val link = ChatLink(pkg, uri)
            return handles(link.intent()) && add(link)
        }
        offer(WHATSAPP_PACKAGE, whatsApp)
        offer(WHATSAPP_BUSINESS_PACKAGE, whatsApp)
        offer("org.thoughtcrime.securesms", "https://signal.me/#p/+$digits".toUri())
        if (!offer("org.telegram.messenger", telegram)) offer("org.telegram.messenger.web", telegram)
    }
}

internal fun Context.installedChatLinks(number: String): List<ChatLink> {
    val region = runCatching { deviceRegion() }.getOrNull()
    val pm = packageManager
    return chatLinks(number, region) { intent ->
        runCatching { intent.resolveActivity(pm) != null }.getOrDefault(false)
    }.mapNotNull { link ->
        runCatching {
            val app = pm.getApplicationInfo(link.packageName, 0)
            link.copy(label = pm.getApplicationLabel(app).toString())
        }.getOrNull()
    }
}

internal data class DetailAppActions(val whatsAppCall: ContactAppAction?, val connected: List<ContactAppAction>)

/** Lift just this number's voice rows into one button. As in the contact mapper, personal sorts first. */
internal fun detailAppActions(actions: List<ContactAppAction>, number: String): DetailAppActions {
    val (calls, connected) = actions.partition { action ->
        val target = action.whatsAppNumber ?: return@partition false
        val voice = action.mimeType == voipCallMime(WHATSAPP_PACKAGE) ||
            action.mimeType == voipCallMime(WHATSAPP_BUSINESS_PACKAGE)
        voice && whatsAppRowMatches(number, null, target, null)
    }
    return DetailAppActions(calls.minByOrNull { it.mimeType }, connected)
}
