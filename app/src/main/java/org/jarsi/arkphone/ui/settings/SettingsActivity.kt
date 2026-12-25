package org.jarsi.arkphone.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import org.jarsi.arkphone.data.MessageTemplateRepository
import org.jarsi.arkphone.ui.theme.ArkPhoneTheme

@AndroidEntryPoint
class SettingsActivity : ComponentActivity() {
    @Inject lateinit var templates: MessageTemplateRepository

    companion object {
        fun intent(context: Context): Intent = Intent(context, SettingsActivity::class.java)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ArkPhoneTheme {
                var showSimInfo by rememberSaveable { mutableStateOf(false) }
                var showBlocking by rememberSaveable { mutableStateOf(false) }
                var showArkCalls by rememberSaveable { mutableStateOf(false) }
                var showBackup by rememberSaveable { mutableStateOf(false) }
                var showTemplates by rememberSaveable { mutableStateOf(false) }
                BackHandler(enabled = showSimInfo || showBlocking || showArkCalls || showBackup || showTemplates) {
                    showTemplates = false
                    showSimInfo = false
                    showBlocking = false
                    showArkCalls = false
                    showBackup = false
                }
                when {
                    showSimInfo -> SimInfoScreen(onBack = { showSimInfo = false })
                    showBlocking -> BlockingScreen(onBack = { showBlocking = false })
                    showArkCalls -> ArkCallsScreen(onBack = { showArkCalls = false })
                    showBackup -> BackupScreen(onBack = { showBackup = false })
                    showTemplates -> MessageTemplatesScreen(templates) { showTemplates = false }
                    else -> SettingsScreen(
                        onBack = ::finish,
                        onOpenSimInfo = { showSimInfo = true },
                        onOpenBlocking = { showBlocking = true },
                        onOpenArkCalls = { showArkCalls = true },
                        onOpenBackup = { showBackup = true },
                        onOpenTemplates = { showTemplates = true },
                    )
                }
            }
        }
    }
}
