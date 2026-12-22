package org.jarsi.arkphone.messaging

import org.jarsi.arkphone.data.ScheduledSms
import android.app.Application
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.test.core.app.ApplicationProvider
import android.content.ContentValues
import androidx.room.Room
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import org.jarsi.arkphone.data.ArkPhoneDatabase
import org.jarsi.arkphone.data.MessageOutbox
import org.jarsi.arkphone.data.ScheduleState
import org.jarsi.arkphone.data.model.SimCard
import org.jarsi.arkphone.testing.FakePermissionChecker
import org.jarsi.arkphone.testing.FakeSimRepository
import org.jarsi.arkphone.testing.FakeSmsRole
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.FakeTelephonyProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ContentProviderController
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSubscriptionManager

@RunWith(RobolectricTestRunner::class)
class AndroidSmsSenderTest {

    private lateinit var provider: FakeTelephonyProvider
    private lateinit var sender: AndroidSmsSender

    @Test
    fun chosenSubscriptionControlsBothTheProviderAndTheRadio() = runTest {
        assertNotNull(sender.send("12345", "Hello", 7))
        assertEquals(7, provider.smsRows.single().getAsInteger(Telephony.Sms.SUBSCRIPTION_ID))
        val chosen = ApplicationProvider.getApplicationContext<Application>().smsManagerFor(7)
        assertEquals("12345", shadowOf(chosen).lastSentMultipartTextMessageParams.destinationAddress)
    }

    @Before
    fun setUp() {
        provider = ContentProviderController.of(FakeTelephonyProvider())
            .create("mms-sms").get()
        ShadowContentResolver.registerProviderInternal("sms", provider)
        ShadowContentResolver.registerProviderInternal("mms", provider)
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(1)
        sender = AndroidSmsSender(
            context = ApplicationProvider.getApplicationContext<Application>(),
            ioDispatcher = Dispatchers.Unconfined,
        )
    }

    @Test
    fun `send inserts an outbox row and hands the parts to the default sms manager`() = runTest {
        val rowUri = sender.send("+358441234567", "Moro")

        assertNotNull(rowUri)
        val row = provider.smsRows.single()
        assertEquals("+358441234567", row.getAsString(Telephony.Sms.ADDRESS))
        assertEquals("Moro", row.getAsString(Telephony.Sms.BODY))
        assertEquals(
            Telephony.Sms.MESSAGE_TYPE_OUTBOX,
            row.getAsInteger(Telephony.Sms.TYPE),
        )
        assertEquals(1, row.getAsInteger(Telephony.Sms.READ))
        assertEquals(1, row.getAsInteger(Telephony.Sms.SUBSCRIPTION_ID))
        assertEquals(42L, row.getAsLong(Telephony.Sms.THREAD_ID))

        val params = shadowOf(defaultSmsManager()).lastSentMultipartTextMessageParams
        assertNotNull(params)
        assertEquals("+358441234567", params.destinationAddress)
        assertEquals(listOf("Moro"), params.parts)
        assertNotNull(params.sentIntents.last())
        assertNotNull(params.deliveryIntents.last())
    }

    @Test
    fun `discard failed removes exactly that row`() = runTest {
        sender.discardFailed(7L)
        assertEquals("content://sms/7", provider.deletedUris.single().toString())
    }

    /** The manager for subscription 1, the shadowed default messaging SIM. */
    private fun defaultSmsManager(): SmsManager =
        ApplicationProvider.getApplicationContext<Application>()
            .getSystemService(SmsManager::class.java)
            .createForSubscriptionId(1)

    @Test
    fun scheduledMultipartUsesStoredSimAndDistinctReportsForAllParts() = runTest {
        val row = ScheduledSms(
            "key", "+358441234567", "a".repeat(400), 2000, 7, "here", 1,
        )
        var parts = 0
        sender.sendScheduled(row) { _, count -> parts = count }
        assertEquals(row.updatedAt, provider.smsRows.single().getAsLong(Telephony.Sms.DATE))
        assertEquals(7, provider.smsRows.single().getAsInteger(Telephony.Sms.SUBSCRIPTION_ID))
        val manager = ApplicationProvider.getApplicationContext<Application>()
            .getSystemService(SmsManager::class.java).createForSubscriptionId(7)
        val params = shadowOf(manager).lastSentMultipartTextMessageParams
        org.junit.Assert.assertTrue(parts > 1)
        assertEquals(parts, params.sentIntents.filterNotNull().toSet().size)
        assertEquals(parts, params.sentIntents.map { shadowOf(it).savedIntent.data }.toSet().size)
    }

    @Test
    fun processLossAfterInsertRelinksOnlyTheInterruptedAttempt() = interruptedInsert()

    @Test
    fun twoMatchingOutboxRowsAreNeverGuessed() = interruptedInsert(ambiguous = true)

    @Test
    fun insertExceptionBeforePrepareAlsoFindsTheOutboxRow() = interruptedInsert(processLoss = false)

    private fun interruptedInsert(processLoss: Boolean = true, ambiguous: Boolean = false) = runTest {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = Room.inMemoryDatabaseBuilder(app, ArkPhoneDatabase::class.java).allowMainThreadQueries().build()
        try {
            val store = MessageOutbox(db, { "FI" }, { 3000L }, this, Dispatchers.IO)
            val perms = FakePermissionChecker().apply {
                grant(android.Manifest.permission.SEND_SMS)
                grant(android.Manifest.permission.READ_SMS)
            }
            val device = AndroidScheduleDevice(app, perms, FakeSmsRole(true),
                FakeSimRepository(listOf(SimCard(7, 0, null, null, null, null, false))))
            val sms = ScheduledSms("key", "0401234567", "same", 2_000, 7, device.installation(), 1)
            store.dao.insert(sms)
            var attempts = 0
            val interrupted = object : SmsSender by sender {
                override suspend fun sendScheduled(row: ScheduledSms, prepare: suspend (Long, Int) -> Unit) {
                    attempts++
                    fun insert(time: Long, sim: Int, type: Int = Telephony.Sms.MESSAGE_TYPE_OUTBOX) {
                        provider.insert(Telephony.Sms.CONTENT_URI, ContentValues().apply {
                            put(Telephony.Sms.ADDRESS, row.address)
                            put(Telephony.Sms.BODY, row.body)
                            put(Telephony.Sms.SUBSCRIPTION_ID, sim)
                            put(Telephony.Sms.DATE, time)
                            put(Telephony.Sms.TYPE, type)
                        })
                    }
                    insert(row.updatedAt - 1, 7)
                    insert(row.updatedAt, 4)
                    insert(row.updatedAt, 7)
                    insert(row.updatedAt, 7, Telephony.Sms.MESSAGE_TYPE_SENT)
                    if (ambiguous) insert(row.updatedAt, 7)
                    if (!processLoss) error("insert failed after the provider committed")
                    throw CancellationException("process stopped before prepare")
                }
            }
            try {
                ScheduleEngine(store, interrupted, device).sendNow(sms.id, sms.revision)
                if (processLoss) org.junit.Assert.fail("expected interruption")
            } catch (_: CancellationException) {
                org.junit.Assert.assertTrue(processLoss)
                assertEquals(ScheduleState.CLAIMED, store.dao.get(sms.id)?.state)
            }
            val restarted = ScheduleEngine(store, interrupted, device)
            repeat(2) { restarted.reconcile() }
            val recovered = requireNotNull(store.dao.get(sms.id))
            assertEquals(if (processLoss) ScheduleState.UNKNOWN else ScheduleState.FAILED, recovered.state)
            assertEquals(if (ambiguous) null else 102L, recovered.providerId)
            assertEquals(1, attempts)
            assertEquals(emptyList<android.net.Uri>(), provider.deletedUris)
        } finally {
            db.close()
        }
    }
}
