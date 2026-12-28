package org.jarsi.arkphone.ui.contactcard

import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.model.ContactDetails
import org.jarsi.arkphone.data.model.LabeledField
import org.jarsi.arkphone.testing.FakeArkLinkRepository
import org.jarsi.arkphone.testing.FakeBlockedNumbersRepository
import org.jarsi.arkphone.testing.FakeContactsRepository
import org.jarsi.arkphone.testing.FakeVoipAccountGateway
import org.jarsi.arkphone.testing.MainDispatcherRule
import org.jarsi.arkphone.util.Clock
import org.jarsi.arkphone.voip.ArkAccount
import org.jarsi.arkphone.voip.ArkLookupResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.Optional

class ContactCardArkLinkTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val contacts = FakeContactsRepository()
    private val blocked = FakeBlockedNumbersRepository()
    private val links = FakeArkLinkRepository()
    private val gateway = FakeVoipAccountGateway()

    private fun viewModel(available: Boolean = true) = ContactCardViewModel(
        contactsRepository = contacts,
        blockedNumbersRepository = blocked,
        arkLinkRepository = links,
        accountGateway = if (available) Optional.of(gateway) else Optional.empty(),
        clock = Clock { 5_000L },
    )

    private fun givenContact() {
        contacts.detailsById[1L] = ContactDetails(
            id = 1L,
            displayName = "Matti",
            photoUri = null,
            starred = false,
            phones = listOf(LabeledField("+358 44 5552841", null)),
        )
    }

    private fun runCurrent() = mainDispatcherRule.dispatcher.scheduler.runCurrent()

    @Test fun previewFindsALinkOnAnotherNumberWithoutChangingTheCardLinkAction() = runTest {
        givenContact()
        val details = contacts.detailsById.getValue(1L)
        val second = "0401234567"
        contacts.detailsById[1L] = details.copy(phones = details.phones + LabeledField(second, null))
        links.link(second, "ARK-7K3M-Q2FP", "Jarsi", "pk-test", 42L)
        val model = viewModel()
        model.load(1)
        runCurrent()
        assertNull(model.uiState.value.arkLink)
        assertEquals(second, model.uiState.value.otherArkNumber)
    }

    @Test
    fun `a build without the engine hides the ark row`() = runTest {
        givenContact()
        val model = viewModel(available = false)
        model.load(1L)
        runCurrent()
        assertEquals(false, model.uiState.value.arkAvailable)
    }

    @Test
    fun `an invalid code never reaches the worker`() = runTest {
        givenContact()
        val model = viewModel()
        model.load(1L)
        runCurrent()
        model.onArkCodeEntered("not a code")
        runCurrent()
        assertTrue(gateway.lookUpCalls.isEmpty())
        assertEquals(ArkLinkError.INVALID_CODE, model.uiState.value.arkError)
    }

    @Test
    fun `an unknown code is reported`() = runTest {
        givenContact()
        gateway.lookUpResult = ArkLookupResult.NotFound
        val model = viewModel()
        model.load(1L)
        runCurrent()
        model.onArkCodeEntered("ark-7k3m-q2fp")
        runCurrent()
        assertEquals(listOf("ARK-7K3M-Q2FP"), gateway.lookUpCalls)
        assertEquals(ArkLinkError.NOT_FOUND, model.uiState.value.arkError)
    }

    @Test
    fun `a transport failure is not reported as an unknown code`() = runTest {
        // "No account with that code" sends the user to double-check a code
        // that may be fine; a dead connection must say so instead.
        givenContact()
        gateway.lookUpResult = ArkLookupResult.Failed
        val model = viewModel()
        model.load(1L)
        runCurrent()
        model.onArkCodeEntered("ARK-7K3M-Q2FP")
        runCurrent()
        assertEquals(ArkLinkError.LOOKUP_FAILED, model.uiState.value.arkError)
        assertNull(model.uiState.value.arkPending)
    }

    @Test
    fun `a found account is offered for confirmation and only then stored`() = runTest {
        givenContact()
        gateway.lookUpResult =
            ArkLookupResult.Found(ArkAccount("ARK-7K3M-Q2FP", "Jarsi", "pk-test"))
        val model = viewModel()
        model.load(1L)
        runCurrent()
        model.onArkCodeEntered("ARK-7K3M-Q2FP")
        runCurrent()
        assertEquals("Jarsi", model.uiState.value.arkPending?.nickname)
        assertTrue(links.state.value.isEmpty())
        model.onArkLinkConfirmed()
        runCurrent()
        val link = links.state.value.single()
        assertEquals("ARK-7K3M-Q2FP", link.code)
        assertEquals("Jarsi", link.nickname)
        assertEquals("pk-test", link.publicKey)
        assertEquals(5_000L, link.linkedAtMillis)
        assertEquals("Jarsi", model.uiState.value.arkLink?.nickname)
        assertNull(model.uiState.value.arkPending)
    }

    @Test
    fun `a link that cannot be stored is reported for another try`() = runTest {
        // The table write is refused while a backup restore is left pending
        // on a failing disk; the dialog must say so, not take the screen down.
        givenContact()
        gateway.lookUpResult =
            ArkLookupResult.Found(ArkAccount("ARK-7K3M-Q2FP", "Jarsi", "pk-test"))
        val model = viewModel()
        model.load(1L)
        runCurrent()
        model.onArkCodeEntered("ARK-7K3M-Q2FP")
        runCurrent()
        links.failWith = java.io.IOException("storage unavailable")
        model.onArkLinkConfirmed()
        runCurrent()
        assertEquals(ArkLinkError.STORAGE_FAILED, model.uiState.value.arkError)
        assertNull(model.uiState.value.arkPending)
        assertNull(model.uiState.value.arkLink)
        assertTrue(links.state.value.isEmpty())
    }

    @Test
    fun `an unlink that cannot be stored keeps the link`() = runTest {
        givenContact()
        links.link("+358 44 5552841", "ARK-7K3M-Q2FP", "Jarsi", "pk", 1_000L)
        val model = viewModel()
        model.load(1L)
        runCurrent()
        links.failWith = android.database.sqlite.SQLiteException("disk I/O error")
        model.onArkUnlink()
        runCurrent()
        assertEquals("Jarsi", model.uiState.value.arkLink?.nickname)
        assertEquals(1, links.state.value.size)
    }

    @Test
    fun `unlinking removes the row`() = runTest {
        givenContact()
        links.link("+358 44 5552841", "ARK-7K3M-Q2FP", "Jarsi", "pk", 1_000L)
        val model = viewModel()
        model.load(1L)
        runCurrent()
        assertEquals("Jarsi", model.uiState.value.arkLink?.nickname)
        model.onArkUnlink()
        runCurrent()
        assertTrue(links.state.value.isEmpty())
        assertNull(model.uiState.value.arkLink)
    }
}
