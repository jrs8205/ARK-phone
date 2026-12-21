package org.jarsi.arkphone

import android.app.Activity
import android.content.Intent
import android.os.Bundle

enum class AppShortcut(val action: String) {
    NEW_MESSAGE("org.jarsi.arkphone.action.NEW_MESSAGE"),
    KEYPAD("org.jarsi.arkphone.action.KEYPAD"),
    SEARCH("org.jarsi.arkphone.action.SEARCH");

    companion object {
        fun from(action: String?) = entries.firstOrNull { it.action == action }
    }
}

/** Static shortcuts force CLEAR_TASK. Absorb that flag in a separate,
 *  invisible task and forward only the requested destination. */
class ShortcutRelayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppShortcut.from(intent.action)?.let { shortcut ->
            startActivity(
                Intent(this, MainActivity::class.java)
                    .setAction(shortcut.action)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        finish()
    }
}
