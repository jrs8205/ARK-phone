package org.jarsi.arkphone

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Xml
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.jarsi.arkphone.testing.FakeSmsRole
import org.jarsi.arkphone.ui.messages.NewMessageActivity
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class ShortcutTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val main get() = ComponentName(app, MainActivity::class.java)
    private val relay get() = ComponentName(app, ShortcutRelayActivity::class.java)

    @Suppress("DEPRECATION")
    @Test
    fun launcherEntriesHaveDistinctIdsAndExplicitPrivateTargets() {
        val pm = app.packageManager
        val info = pm.getActivityInfo(relay, 0)
        assertFalse(info.exported)
        assertTrue(info.taskAffinity.isNullOrEmpty())
        val ids = mutableSetOf<String>()
        val android = "http://schemas.android.com/apk/res/android"
        fun shortcuts(component: ComponentName): List<String> {
            val activity = pm.getActivityInfo(component, PackageManager.GET_META_DATA)
            val actions = mutableListOf<String>()
            checkNotNull(activity.loadXmlMetaData(pm, "android.app.shortcuts")).use { xml ->
                while (xml.next() != XmlPullParser.END_DOCUMENT) {
                    if (xml.eventType != XmlPullParser.START_TAG) continue
                    when (xml.name) {
                        "shortcut" -> {
                            assertTrue(ids.add(xml.getAttributeValue(android, "shortcutId")))
                            assertNotEquals(0, xml.getAttributeResourceValue(android, "icon", 0))
                            assertNotEquals(0, xml.getAttributeResourceValue(android, "shortcutShortLabel", 0))
                        }
                        "intent" -> {
                            val intent = Intent.parseIntent(app.resources, xml, Xml.asAttributeSet(xml))
                            assertEquals(relay, intent.component)
                            actions += checkNotNull(intent.action)
                        }
                    }
                }
            }
            return actions
        }
        assertEquals(AppShortcut.entries.map { it.action }, shortcuts(main))
        val alias = ComponentName(app, "org.jarsi.arkphone.MessagesLauncher")
        assertEquals(listOf(AppShortcut.NEW_MESSAGE.action), shortcuts(alias))
    }

    @Test
    fun relayAllowsOnlyKnownActionsAndDropsCallerDataAndClearTask() {
        for (action in AppShortcut.entries.map { it.action } + Intent.ACTION_DIAL) {
            val intent = Intent(action).setComponent(relay)
                .setData(android.net.Uri.parse("tel:123")).putExtra("extra", "text")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            Robolectric.buildActivity(ShortcutRelayActivity::class.java, intent).create().use { controller ->
                val activity = controller.get()
                assertTrue(activity.isFinishing)
                val sent = shadowOf(activity).nextStartedActivity
                if (action == Intent.ACTION_DIAL) {
                    assertNull(sent)
                } else {
                    assertEquals(main, sent.component)
                    assertEquals(action, sent.action)
                    assertEquals(0, sent.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    assertNull(sent.data)
                    assertNull(sent.extras)
                }
            }
        }
    }

    private fun shortcut(target: AppShortcut) = Intent(target.action).setComponent(main)

    private fun MainActivity.open(target: AppShortcut) {
        InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(this, shortcut(target))
    }

    @Test
    fun shortcutsSurviveSetupSwitchTabsAndDoNotReplayOnRecreation() {
        ActivityScenario.launch<MainActivity>(shortcut(AppShortcut.KEYPAD)).use { scenario ->
            compose.onNodeWithText("Continue").performClick()
            compose.onNodeWithText("Keypad").assertIsSelected()
            compose.onNodeWithText("7").performClick()
            scenario.onActivity { it.open(AppShortcut.SEARCH) }
            compose.onNodeWithText("Home").assertIsSelected()
            compose.onNode(hasSetTextAction()).assertIsFocused()
            scenario.onActivity { it.open(AppShortcut.KEYPAD) }
            compose.onNode(hasSetTextAction()).assertTextEquals("7")
            compose.onNodeWithText("Contacts").performClick()
            scenario.recreate()
            compose.onNodeWithText("Contacts").assertIsSelected()
            scenario.onActivity {
                it.smsRole = FakeSmsRole(false)
                it.open(AppShortcut.NEW_MESSAGE)
            }
            compose.onNodeWithText("Messages").assertIsSelected()
            compose.onNodeWithText("ARK-phone is not your SMS app").assertExists()
        }
    }

    @Test
    fun messagingShortcutWithAccessOpensNewMessageExactlyOnce() {
        ActivityScenario.launch<MainActivity>(shortcut(AppShortcut.NEW_MESSAGE)).use { scenario ->
            scenario.onActivity {
                it.smsRole = FakeSmsRole(true)
                shadowOf(app).grantPermissions(Manifest.permission.READ_SMS)
            }
            compose.onNodeWithText("Continue").performClick()
            compose.waitForIdle()
            scenario.onActivity {
                val opened = shadowOf(it).nextStartedActivity
                assertEquals(NewMessageActivity::class.java.name, opened.component!!.className)
            }
            scenario.recreate()
            compose.waitForIdle()
            scenario.onActivity { assertNull(shadowOf(it).nextStartedActivity) }
        }
    }
}
