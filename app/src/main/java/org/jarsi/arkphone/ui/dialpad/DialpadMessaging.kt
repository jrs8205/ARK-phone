package org.jarsi.arkphone.ui.dialpad

import android.Manifest
import android.content.Context
import android.content.Intent
import android.telephony.PhoneNumberUtils
import android.widget.Toast
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.R
import org.jarsi.arkphone.data.MessageTemplateRepository
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.messaging.MessagingNavigator
import org.jarsi.arkphone.messaging.SmsRole
import org.jarsi.arkphone.telecom.*
import org.jarsi.arkphone.util.PermissionChecker

data class DialpadTarget(val sms: String, val chats: List<ChatLink>)

private val plainNumber = Regex("""\+?[0-9]{3,}""")
private val internationalNumber = Regex("""\+[1-9][0-9]{6,14}""")

// Match the field's decimal digits, without mapping vanity letters to a different recipient.
internal fun compactRecipient(raw: CharSequence) = buildString {
    for (c in raw) {
        if (!c.isDialSeparator()) append(if (c.isDigit()) c.digitToInt().digitToChar() else c)
    }
}

internal fun plainRecipient(raw: String, emergency: EmergencyNumbers): String? {
    val number = compactRecipient(raw)
    if (dialpadCode(number) != null || !plainNumber.matches(number) ||
        runCatching { emergency.isEmergency(number) }.getOrDefault(true)) return null
    return number
}

/** Stricter than the fallback for an existing call. Never guess a country while typing. */
internal fun dialpadTarget(
    raw: String,
    emergency: EmergencyNumbers,
    region: String?,
    label: (Intent) -> String?,
): DialpadTarget? {
    val number = plainRecipient(raw, emergency) ?: return null

    val candidate = if (number.startsWith("00")) "+" + number.drop(2) else number
    val country = region.orEmpty().uppercase(Locale.ROOT)
    val smsOnly = DialpadTarget(number, emptyList())
    // Some platform metadata accepts a service code such as 16400 as a local landline.
    if (candidate.startsWith('+')) {
        if (!internationalNumber.matches(candidate)) return smsOnly
    } else if (country.isBlank() || candidate.length < 7) return smsOnly
    val formatted = runCatching { PhoneNumberUtils.formatNumberToE164(candidate, country) }
        .getOrNull()?.takeIf(internationalNumber::matches) ?: return smsOnly
    val uri = whatsAppChatUri(formatted.drop(1))
    val chats = listOf(WHATSAPP_PACKAGE, WHATSAPP_BUSINESS_PACKAGE).mapNotNull { pkg ->
        val link = ChatLink(pkg, uri)
        label(link.intent())?.let { link.copy(label = it) }
    }
    return DialpadTarget(number, chats)
}

class DialpadMessaging @Inject constructor(
    @param:ApplicationContext private val app: Context,
    @param:IoDispatcher private val io: CoroutineDispatcher,
    private val emergency: EmergencyNumbers,
    private val role: SmsRole,
    private val permissions: PermissionChecker,
    private val navigator: MessagingNavigator,
    repository: MessageTemplateRepository,
) {
    val templates = repository.templates

    suspend fun resolve(raw: String): DialpadTarget? = withContext(io) {
        dialpadTarget(raw, emergency, runCatching { app.deviceRegion() }.getOrNull()) { intent ->
            runCatching {
                val pm = app.packageManager
                if (intent.resolveActivity(pm) == null) null
                else pm.getApplicationLabel(pm.getApplicationInfo(requireNotNull(intent.`package`), 0)).toString()
            }.getOrNull()
        }
    }

    fun openSms(
        context: Context,
        number: String,
        body: String?,
        requestRole: () -> Unit,
        requestRead: () -> Unit,
    ) {
        fun message(id: Int) = Toast.makeText(app, id, Toast.LENGTH_SHORT).show()
        when {
            !role.isHeld() -> {
                message(R.string.dialpad_sms_role)
                requestRole()
            }
            !permissions.has(Manifest.permission.READ_SMS) -> {
                message(R.string.messages_permission_rationale)
                requestRead()
            }
            else -> navigator.openConversation(context, listOf(number), initialBody = body,
                fromKeypad = true, onFailure = { message(R.string.dialpad_sms_failed) })
        }
    }
}
