package org.jarsi.arkphone.ui.contacts

import android.Manifest
import app.cash.turbine.test
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.jarsi.arkphone.data.ContactsRepository
import org.jarsi.arkphone.data.model.Contact
import org.jarsi.arkphone.testing.FakeCallLogRepository
import org.jarsi.arkphone.testing.FakeContactsRepository
import org.jarsi.arkphone.testing.FakePermissionChecker
import org.jarsi.arkphone.testing.MainDispatcherRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ContactsViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val repository = FakeContactsRepository()
    private val permissions = FakePermissionChecker().apply { grant(Manifest.permission.READ_CONTACTS) }

    private fun contact(id: Long, name: String, starred: Boolean = false) = Contact(
        id = id, displayName = name, phoneNumber = "040$id", photoUri = null, starred = starred,
    )

    @Test
    fun separatesFavoritesFromOthers() = runTest {
        val viewModel = ContactsViewModel(repository, FakeCallLogRepository(), permissions)
        viewModel.uiState.test {
            awaitItem()
            repository.allContacts.value = listOf(
                contact(1, "Alice", starred = true),
                contact(2, "Bob"),
            )
            val state = awaitItem()
            assertEquals(listOf("Alice"), state.favorites.map { it.displayName })
            assertEquals(listOf("Bob"), state.others.map { it.displayName })
        }
    }

    @Test
    fun refreshPermissionStateAlsoRefreshesBothRepositories() {
        val callLog = FakeCallLogRepository()
        val viewModel = ContactsViewModel(repository, callLog, permissions)
        viewModel.refreshPermissionState()
        assertEquals(1, repository.refreshCalls)
        assertEquals(1, callLog.refreshCalls)
    }

    @Test
    fun filtersByQuery() = runTest {
        repository.allContacts.value = listOf(contact(1, "Alice"), contact(2, "Bob"))
        val viewModel = ContactsViewModel(repository, FakeCallLogRepository(), permissions)
        viewModel.onQueryChange("ali")
        viewModel.uiState.test {
            var state = awaitItem()
            while (state.loading || state.others.size != 1) state = awaitItem()
            assertEquals(listOf("Alice"), state.others.map { it.displayName })
        }
    }

    @Test
    fun refreshKeepsTheLoadedListWhileOnlyTheSavedNumberCheckWaits() = runTest {
        val favorite = contact(1, "Alice", starred = true)
        val other = contact(2, "Bob")
        val fresh = CompletableDeferred<List<Contact>>()
        var initial = true
        val delayed = object : ContactsRepository by repository {
            override fun contacts() = flow {
                if (initial) {
                    initial = false
                    emit(listOf(favorite, other))
                } else {
                    emit(fresh.await())
                }
            }
        }
        val model = ContactsViewModel(delayed, FakeCallLogRepository(), permissions)
        model.uiState.test {
            var loaded = awaitItem()
            while (loaded.loading) loaded = awaitItem()
            assertTrue("0402" in loaded.savedNumbers!!)
            model.refreshPermissionState()
            val pending = awaitItem()
            assertFalse(pending.loading)
            assertEquals(listOf(favorite), pending.favorites)
            assertEquals(listOf(other), pending.others)
            assertNull(pending.savedNumbers)
            expectNoEvents()
            fresh.complete(listOf(favorite, contact(3, "Carol")))
            val updated = awaitItem()
            assertFalse(updated.loading)
            assertEquals(listOf("Carol"), updated.others.map { it.displayName })
            val saved = updated.savedNumbers!!
            assertTrue("0403" in saved)
            assertFalse("0402" in saved)
        }
    }

    @Test
    fun losingPermissionDropsThePreviousRowsAndNumberIndex() = runTest {
        val granted = mutableSetOf(Manifest.permission.READ_CONTACTS)
        val model = ContactsViewModel(repository, FakeCallLogRepository(), FakePermissionChecker(granted))
        repository.allContacts.value = listOf(contact(1, "Alice", starred = true), contact(2, "Bob"))
        model.uiState.test {
            var loaded = awaitItem()
            while (loaded.loading) loaded = awaitItem()
            assertTrue(loaded.favorites.isNotEmpty())
            granted.clear()
            model.refreshPermissionState()
            val denied = awaitItem()
            assertFalse(denied.hasPermission)
            assertTrue(denied.favorites.isEmpty() && denied.others.isEmpty())
            assertNull(denied.savedNumbers)
        }
    }
}
