package org.jarsi.arkphone.messaging

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import org.jarsi.arkphone.ui.conversation.ConversationActivity
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import org.jarsi.arkphone.testing.FakeSmsRole
import org.jarsi.arkphone.testing.FakePermissionChecker
import org.jarsi.arkphone.testing.InMemoryPreferencesDataStore
import org.jarsi.arkphone.data.MessageTemplateRepository
import org.jarsi.arkphone.ui.dialpad.DialpadMessaging
import org.jarsi.arkphone.R
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.jarsi.arkphone.data.FakeTelephonyProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ContentProviderController

@RunWith(RobolectricTestRunner::class)
class MessagingNavigatorTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private lateinit var provider: FakeTelephonyProvider
    private lateinit var navigator: MessagingNavigator

    @Before
    fun setUp() {
        provider = ContentProviderController.of(FakeTelephonyProvider())
            .create("mms-sms").get()
        navigator = MessagingNavigator(
            appContext = context,
            scope = CoroutineScope(Dispatchers.Unconfined),
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    @Test
    fun keypadChecksTheRoleAndPermissionBeforeOpeningAnyThread() {
        val role = FakeSmsRole(false)
        val permission = FakePermissionChecker()
        val dialpad = DialpadMessaging(context, Dispatchers.Unconfined, { false }, role, permission,
            navigator, MessageTemplateRepository(InMemoryPreferencesDataStore()))
        var roles = 0
        var reads = 0
        fun tap() = dialpad.openSms(context, "16400", null, { roles++ }, { reads++ })
        tap()
        assertEquals(context.getString(R.string.dialpad_sms_role), ShadowToast.getTextOfLatestToast())
        role.held = true
        tap()
        assertEquals(context.getString(R.string.messages_permission_rationale), ShadowToast.getTextOfLatestToast())
        assertEquals(1 to 1, roles to reads)
        assertEquals(0, provider.threadLookups.size)
        permission.grant(android.Manifest.permission.READ_SMS)
        tap()
        assertEquals(listOf(listOf("16400")), provider.threadLookups)
        val intent = shadowOf(context).nextStartedActivity
        assertEquals(true, intent.getBooleanExtra(ConversationActivity.EXTRA_KEYPAD, false))
        assertEquals(null, intent.getStringExtra(ConversationActivity.EXTRA_INITIAL_BODY))
    }

    @Test
    fun keypadOpensTheThreadWithAnOptionalTemplateAndReportsFailuresOnlyToItsCaller() {
        var failures = 0
        val recipient = listOf("0401234567")
        navigator.openConversation(context, recipient, "Body", fromKeypad = true, onFailure = { failures++ })
        val intent = shadowOf(context).nextStartedActivity
        assertEquals(ConversationActivity::class.java.name, intent.component?.className)
        assertEquals(42L, intent.getLongExtra(ConversationActivity.EXTRA_THREAD_ID, -1))
        assertEquals("Body", intent.getStringExtra(ConversationActivity.EXTRA_INITIAL_BODY))
        assertEquals(true, intent.getBooleanExtra(ConversationActivity.EXTRA_KEYPAD, false))
        navigator.openConversation(context, recipient, "Shared")
        assertEquals(false, shadowOf(context).nextStartedActivity.getBooleanExtra(ConversationActivity.EXTRA_KEYPAD, false))
        val broken = object : ContextWrapper(context) {
            override fun startActivity(intent: Intent) = throw SecurityException()
        }
        navigator.openConversation(broken, recipient, onFailure = { failures++ })
        navigator.openConversation(broken, recipient.single())
        assertEquals(1, failures)
    }

    @Test
    fun `display formatted recipients resolve the thread the send side uses`() {
        navigator.openConversation(context, listOf("+358 44 5552841", "0443342131"))

        assertEquals(
            listOf(listOf("+358445552841", "0443342131")),
            provider.threadLookups,
        )
    }
}
