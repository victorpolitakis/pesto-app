package com.victorpolitakis.pesto.notifdismiss

import android.content.ComponentName
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccessibilityNotificationMatcherTest {
    private fun meta(
        packageName: String = "android",
        channelId: String? = "accessibility",
        id: Int = 42,
        tag: String? = null,
        isOngoing: Boolean = false,
        isClearable: Boolean = true,
        isGroupSummary: Boolean = false,
        title: String? = "Pesto has full control of your device",
        text: String? = "Accessibility service is running",
        bigText: String? = null,
        subText: String? = null,
    ) = NotificationMetadata(
        packageName = packageName,
        channelId = channelId,
        id = id,
        tag = tag,
        isOngoing = isOngoing,
        isClearable = isClearable,
        isGroupSummary = isGroupSummary,
        title = title,
        text = text,
        bigText = bigText,
        subText = subText,
    )

    @Test
    fun `clearable system accessibility notice for Pesto is cancelled`() {
        assertEquals(NotificationAction.CANCEL, AccessibilityNotificationMatcher.evaluate(meta()))
    }

    @Test
    fun `ongoing or non-clearable system accessibility notice for Pesto is snoozed`() {
        assertEquals(
            NotificationAction.SNOOZE,
            AccessibilityNotificationMatcher.evaluate(
                meta(packageName = "com.android.systemui", isOngoing = true, isClearable = false),
            ),
        )
        assertEquals(
            NotificationAction.SNOOZE,
            AccessibilityNotificationMatcher.evaluate(
                meta(packageName = "android", isOngoing = false, isClearable = false),
            ),
        )
    }

    @Test
    fun `greek HyperOS accessibility notice for Pesto matches`() {
        val greek = meta(
            packageName = "com.miui.securitycenter",
            channelId = "security_notice",
            isOngoing = true,
            isClearable = false,
            title = "Το Pesto έχει πλήρη έλεγχο της συσκευής",
            text = "Η υπηρεσία προσβασιμότητας είναι ενεργή",
        )
        assertEquals(NotificationAction.SNOOZE, AccessibilityNotificationMatcher.evaluate(greek))
    }

    @Test
    fun `matches via accessibility channel token or bigText and subText`() {
        val byChannel = meta(
            channelId = "a11y_running",
            title = "Pesto",
            text = "Active",
        )
        assertEquals(NotificationAction.CANCEL, AccessibilityNotificationMatcher.evaluate(byChannel))

        val byBigText = meta(
            channelId = "general",
            title = "System notice",
            text = null,
            bigText = "Pesto can view and control screen",
        )
        assertEquals(NotificationAction.CANCEL, AccessibilityNotificationMatcher.evaluate(byBigText))
    }

    @Test
    fun `ignores non-system apps even if they mention Pesto and accessibility`() {
        assertEquals(
            NotificationAction.IGNORE,
            AccessibilityNotificationMatcher.evaluate(meta(packageName = "com.whatsapp")),
        )
        assertEquals(
            NotificationAction.IGNORE,
            AccessibilityNotificationMatcher.evaluate(meta(packageName = "com.google.android.gm")),
        )
    }

    @Test
    fun `ignores system accessibility notices about other apps`() {
        val talkBack = meta(
            title = "TalkBack has full control of your device",
            text = "Accessibility service is running",
        )
        assertEquals(NotificationAction.IGNORE, AccessibilityNotificationMatcher.evaluate(talkBack))
    }

    @Test
    fun `ignores group summaries`() {
        assertEquals(
            NotificationAction.IGNORE,
            AccessibilityNotificationMatcher.evaluate(meta(isGroupSummary = true)),
        )
    }

    @Test
    fun `ignores overlay, microphone, camera, battery, location, and security notices about Pesto`() {
        val cases = listOf(
            meta(channelId = "system_alert_window", title = "Pesto is displaying over other apps", text = "Tap for details"),
            meta(channelId = "general", title = "Το Pesto εμφανίζεται πάνω από άλλες εφαρμογές", text = "Προσβασιμότητα"),
            meta(channelId = "microphone_use", title = "Pesto is using the microphone", text = "Accessibility"),
            meta(channelId = "general", title = "Το Pesto χρησιμοποιεί το μικρόφωνο", text = "Προσβασιμότητα"),
            meta(channelId = "general", title = "Pesto is using camera", text = "Accessibility"),
            meta(channelId = "battery", title = "Pesto is draining battery", text = "Accessibility"),
            meta(channelId = "general", title = "Pesto accessed location", text = "Accessibility"),
            meta(channelId = "security_scan", title = "Pesto may be harmful", text = "Accessibility warning"),
            meta(channelId = "general", title = "Εντοπίστηκε κακόβουλο λογισμικό: Pesto", text = "Προσβασιμότητα"),
        )
        for (c in cases) {
            assertEquals("Expected IGNORE for $c", NotificationAction.IGNORE, AccessibilityNotificationMatcher.evaluate(c))
        }
    }

    @Test
    fun `enforces word boundaries for Pesto and requires an accessibility signal`() {
        assertEquals(
            NotificationAction.IGNORE,
            AccessibilityNotificationMatcher.evaluate(meta(title = "Pestering app", text = "Accessibility service")),
        )
        assertEquals(
            NotificationAction.IGNORE,
            AccessibilityNotificationMatcher.evaluate(meta(title = "pestoapp", text = "Accessibility service")),
        )
        assertEquals(
            NotificationAction.IGNORE,
            AccessibilityNotificationMatcher.evaluate(meta(channelId = "updates", title = "Pesto updated", text = "Installed successfully")),
        )
    }

    @Test
    fun `debug metadata formatting never includes notification title or text content`() {
        val secret = meta(
            channelId = "a11y_channel",
            id = 7,
            tag = "tag_a11y",
            title = "SECRET_TITLE Pesto",
            text = "SECRET_BODY_OTP_123456",
            bigText = "SECRET_BIG_TEXT",
            subText = "SECRET_SUB_TEXT",
        )
        assertTrue(AccessibilityNotificationMatcher.shouldLogDebugMetadata(secret))
        assertFalse(AccessibilityNotificationMatcher.shouldLogDebugMetadata(secret.copy(packageName = "com.whatsapp")))
        assertFalse(AccessibilityNotificationMatcher.shouldLogDebugMetadata(secret.copy(title = "TalkBack", text = "Running")))

        val formatted = AccessibilityNotificationMatcher.formatDebugMetadata(secret, NotificationAction.CANCEL)
        assertTrue(formatted.contains("pkg=android"))
        assertTrue(formatted.contains("channel=a11y_channel"))
        assertTrue(formatted.contains("id=7"))
        assertTrue(formatted.contains("tag=tag_a11y"))
        assertTrue(formatted.contains("action=CANCEL"))
        assertFalse(formatted.contains("SECRET_TITLE"))
        assertFalse(formatted.contains("SECRET_BODY"))
        assertFalse(formatted.contains("OTP"))
        assertFalse(formatted.contains("SECRET_BIG"))
        assertFalse(formatted.contains("SECRET_SUB"))
    }

    @Test
    fun `isEnabledInSetting matches full and short component names only`() {
        val expected = ComponentName("com.victorpolitakis.pesto", AccessibilityNotificationService::class.java.name)
        assertFalse(NotificationAccess.isEnabledInSetting(null, expected))
        assertFalse(NotificationAccess.isEnabledInSetting("", expected))
        assertFalse(NotificationAccess.isEnabledInSetting("com.other.app/.Listener", expected))
        assertFalse(
            NotificationAccess.isEnabledInSetting(
                "com.other.app/${AccessibilityNotificationService::class.java.name}",
                expected,
            ),
        )
        assertTrue(
            NotificationAccess.isEnabledInSetting(
                "com.other.app/.Listener:${expected.flattenToString()}",
                expected,
            ),
        )
        assertTrue(
            NotificationAccess.isEnabledInSetting(
                "com.victorpolitakis.pesto/.notifdismiss.AccessibilityNotificationService",
                expected,
            ),
        )
    }
}
