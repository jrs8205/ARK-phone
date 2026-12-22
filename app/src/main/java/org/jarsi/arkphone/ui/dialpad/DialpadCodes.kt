package org.jarsi.arkphone.ui.dialpad

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.TelephonyManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.jarsi.arkphone.di.IoDispatcher
import org.jarsi.arkphone.messaging.SmsRole
import org.jarsi.arkphone.telecom.DefaultDialerManager
import org.jarsi.arkphone.util.PermissionChecker

internal sealed interface DialpadCode {
    data object Imei : DialpadCode
    data class Secret(val digits: String) : DialpadCode
}

private val specialCode = Regex("""\*#\*#([0-9]+)#\*#\*""")

internal fun dialpadCode(number: String): DialpadCode? =
    if (number == "*#06#") DialpadCode.Imei
    else specialCode.matchEntire(number)?.let { DialpadCode.Secret(it.groupValues[1]) }

sealed interface ImeiResult {
    data object MissingSmsRole : ImeiResult
    data class Slots(val values: List<String?>) : ImeiResult
}

interface DialpadTelephony {
    fun sendSpecialCode(digits: String)
    suspend fun readImeis(): ImeiResult
}

internal fun mayReadImei(sdk: Int, smsRole: Boolean, phoneState: Boolean): Boolean =
    if (sdk >= Build.VERSION_CODES.Q) smsRole else phoneState

class AndroidDialpadTelephony @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val dialer: DefaultDialerManager,
    private val smsRole: SmsRole,
    private val permissions: PermissionChecker,
    @param:IoDispatcher private val io: CoroutineDispatcher,
) : DialpadTelephony {

    override fun sendSpecialCode(digits: String) {
        check(dialer.isDefaultDialer())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            check(context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_CALLING))
        }
        checkNotNull(context.getSystemService(TelephonyManager::class.java)).sendDialerSpecialCode(digits)
    }

    // From Q the SMS role grants access to device identifiers independently
    // of privileged permissions. The dialer role alone does not.
    @SuppressLint("MissingPermission", "HardwareIds")
    override suspend fun readImeis(): ImeiResult = withContext(io) {
        if (!mayReadImei(Build.VERSION.SDK_INT, smsRole.isHeld(), permissions.has(Manifest.permission.READ_PHONE_STATE))) {
            return@withContext if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ImeiResult.MissingSmsRole
                else ImeiResult.Slots(emptyList())
        }
        val manager = context.getSystemService(TelephonyManager::class.java)
            ?: return@withContext ImeiResult.Slots(emptyList())
        @Suppress("DEPRECATION")
        val count = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) manager.activeModemCount else manager.phoneCount
        ImeiResult.Slots(List(count) { slot ->
            try {
                manager.getImei(slot)
            } catch (_: RuntimeException) {
                null
            }
        })
    }
}
