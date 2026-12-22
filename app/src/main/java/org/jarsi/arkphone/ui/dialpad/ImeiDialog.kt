package org.jarsi.arkphone.ui.dialpad

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.CancellationException
import org.jarsi.arkphone.R

@Composable
internal fun ImeiDialog(telephony: DialpadTelephony, dismiss: () -> Unit) {
    val context = LocalContext.current
    // Keep identifiers only in this dialog, never in saved state or the ViewModel.
    val result by produceState<ImeiResult?>(null, telephony) {
        value = try {
            telephony.readImeis()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ImeiResult.Slots(emptyList())
        }
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = dismiss,
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val current = result
                if (current == null) {
                    CircularProgressIndicator()
                } else {
                    val rows = (current as? ImeiResult.Slots)?.values.orEmpty()
                    rows.forEachIndexed { index, imei ->
                        if (!imei.isNullOrBlank()) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.imei_slot, index + 1), style = MaterialTheme.typography.labelLarge)
                                    Text(imei)
                                }
                                TextButton(onClick = { copyImei(context, imei) }) {
                                    Text(stringResource(R.string.message_link_copy))
                                }
                            }
                        }
                    }
                    if (rows.isEmpty() || rows.any { it.isNullOrBlank() }) {
                        val explanation = if (current == ImeiResult.MissingSmsRole) R.string.imei_sms_role
                            else R.string.imei_unavailable
                        Text(stringResource(explanation))
                        TextButton(onClick = {
                            try {
                                context.startActivity(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))
                                dismiss()
                            } catch (_: RuntimeException) {
                                Toast.makeText(context, R.string.action_unavailable, Toast.LENGTH_SHORT).show()
                            }
                        }) { Text(stringResource(R.string.device_information)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(dismiss) { Text(stringResource(R.string.common_ok)) } },
    )
}

private fun copyImei(context: Context, imei: String) {
    val clip = ClipData.newPlainText("", imei)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(clip)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        Toast.makeText(context, R.string.number_copied, Toast.LENGTH_SHORT).show()
    }
}
