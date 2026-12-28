package org.jarsi.arkphone.voip

import android.Manifest
import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.di.ApplicationScope
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.looks.AndroidLookContacts
import org.jarsi.arkphone.telecom.CallController
import org.jarsi.arkphone.util.DialingRegion
import org.jarsi.arkphone.util.PermissionChecker

/** Telecom takes immutable attributes. Keep only the linked names warm in
 * memory, never pictures or a phone book. Each call also does a fresh read. */
@Singleton
class ArkContactNames @Inject constructor(
    @ApplicationContext context: Context,
    @ApplicationScope scope: CoroutineScope,
    @IoDispatcher io: CoroutineDispatcher,
    private val permission: PermissionChecker,
    region: DialingRegion,
    links: ArkLinkCache,
    calls: CallController,
) {
    @Volatile private var names = emptyMap<Set<String>, String>()
    private val changes = MutableStateFlow(0)
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            names = emptyMap()
            changes.value++
        }
    }

    init {
        val resolver = context.contentResolver
        val source = AndroidLookContacts(resolver, permission, region)
        scope.launch {
            // A push wake may still be awaiting admission with an empty call
            // list. Give every cold start the same head start as look cleanup.
            delay(60_000)
            var watching = false
            try {
                combine(links.snapshots, changes) { snapshot, revision -> snapshot to revision }
                    .collectLatest { (snapshot, revision) ->
                        names = emptyMap()
                        if (snapshot.isEmpty() || !allowed()) return@collectLatest
                        delay(1_000)
                        calls.calls.first { it.isEmpty() }
                        try {
                            if (!watching) {
                                resolver.registerContentObserver(ContactsContract.AUTHORITY_URI, true, observer)
                                watching = true
                            }
                            val fresh = withContext(io) {
                                val groups = snapshot.values.groupBy { it.code }.values
                                source.names(groups.map { group -> group.map { it.number }.toSet() })
                            }
                            if (changes.value == revision && allowed()) names = fresh
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // A missing permission or provider must never prevent registration.
                        }
                    }
            } finally {
                if (watching) resolver.unregisterContentObserver(observer)
            }
        }
    }

    private fun allowed() = permission.has(Manifest.permission.READ_CONTACTS)
    fun get(numbers: List<String>): String? = names[numbers.toSet()]?.takeIf { allowed() }
}
