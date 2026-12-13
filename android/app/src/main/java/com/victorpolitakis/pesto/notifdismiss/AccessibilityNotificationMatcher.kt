package com.victorpolitakis.pesto.notifdismiss

import android.app.Notification
import android.service.notification.StatusBarNotification

/**
 * In-memory snapshot of a notification used strictly for local matching.
 * Title and text fields must NEVER be logged, persisted, or transmitted.
 */
data class NotificationMetadata(
    val packageName: String,
    val channelId: String?,
    val id: Int,
    val tag: String?,
    val isOngoing: Boolean,
    val isClearable: Boolean,
    val isGroupSummary: Boolean,
    val title: String?,
    val text: String?,
    val bigText: String?,
    val subText: String?,
)

/** What the listener should do for a notification. */
enum class NotificationAction {
    IGNORE,
    CANCEL,
    SNOOZE,
}

/**
 * Pure, narrow matcher for the system notification stating that Pesto has accessibility access.
 * Never touches notifications from non-system apps, notifications about other apps, group
 * summaries, or unrelated system/security notices (overlay, microphone, battery, malware, etc.).
 */
object AccessibilityNotificationMatcher {
    /** Bounded 24 h snooze duration; avoids Long.MAX_VALUE overflow in Android's SnoozeHelper. */
    const val SNOOZE_DURATION_MS = 86_400_000L

    /** System packages known to post accessibility-running notices on AOSP and HyperOS/MIUI. */
    val SYSTEM_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.miui.securitycenter",
    )

    private val pestoWord = Regex("(?i)(?<![\\p{L}\\p{N}_])pesto(?![\\p{L}\\p{N}_])")

    private val accessibilityChannelTokens = listOf("accessibility", "a11y")

    private val accessibilityTextPhrases = listOf(
        "accessibility",
        "προσβασιμότητ",
        "full control of your device",
        "view and control screen",
        "πλήρη έλεγχο της συσκευής",
        "έλεγχο της οθόνης",
    )

    private val excludedChannelTokens = listOf(
        "overlay",
        "alert_window",
        "system_alert_window",
        "microphone",
        "camera",
        "battery",
        "security_scan",
        "malware",
        "virus",
    )

    private val excludedTextPhrases = listOf(
        "displaying over",
        "over other apps",
        "πάνω από άλλες",
        "overlay",
        "microphone",
        "μικρόφων",
        "camera",
        "κάμερα",
        "battery",
        "μπαταρί",
        "location",
        "τοποθεσί",
        "malware",
        "virus",
        "harmful",
        "ιός",
        "κακόβουλ",
    )

    fun fromStatusBarNotification(sbn: StatusBarNotification): NotificationMetadata {
        val notification = sbn.notification
        val extras = notification.extras
        return NotificationMetadata(
            packageName = sbn.packageName.orEmpty(),
            channelId = notification.channelId,
            id = sbn.id,
            tag = sbn.tag,
            isOngoing = sbn.isOngoing || (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0,
            isClearable = sbn.isClearable && (notification.flags and Notification.FLAG_NO_CLEAR) == 0,
            isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0,
            title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
        )
    }

    fun evaluate(meta: NotificationMetadata): NotificationAction {
        if (meta.packageName !in SYSTEM_PACKAGES) return NotificationAction.IGNORE
        if (meta.isGroupSummary) return NotificationAction.IGNORE

        val combinedText = combinedLowercaseText(meta)
        if (!pestoWord.containsMatchIn(combinedText)) return NotificationAction.IGNORE

        if (hasExcludedSignal(meta, combinedText)) return NotificationAction.IGNORE
        if (!hasAccessibilitySignal(meta, combinedText)) return NotificationAction.IGNORE

        return if (meta.isOngoing || !meta.isClearable) {
            NotificationAction.SNOOZE
        } else {
            NotificationAction.CANCEL
        }
    }

    /**
     * Narrow debug-only filter: returns true only for system notifications that mention Pesto,
     * so Victor can capture exact HyperOS package/channel/id metadata without logging other apps.
     */
    fun shouldLogDebugMetadata(meta: NotificationMetadata): Boolean =
        meta.packageName in SYSTEM_PACKAGES && pestoWord.containsMatchIn(combinedLowercaseText(meta))

    /** Formats ONLY structural identifiers (never title, text, or content) for debug builds. */
    fun formatDebugMetadata(meta: NotificationMetadata, action: NotificationAction): String =
        "pkg=${meta.packageName} channel=${meta.channelId} id=${meta.id} tag=${meta.tag} " +
            "ongoing=${meta.isOngoing} clearable=${meta.isClearable} group=${meta.isGroupSummary} action=$action"

    private fun combinedLowercaseText(meta: NotificationMetadata): String = buildString {
        meta.title?.let { append(it).append('\n') }
        meta.text?.let { append(it).append('\n') }
        meta.bigText?.let { append(it).append('\n') }
        meta.subText?.let { append(it) }
    }.lowercase()

    private fun hasExcludedSignal(meta: NotificationMetadata, combinedText: String): Boolean {
        val channel = meta.channelId.orEmpty().lowercase()
        val tag = meta.tag.orEmpty().lowercase()
        if (excludedChannelTokens.any { it in channel || it in tag }) return true
        return excludedTextPhrases.any { it in combinedText }
    }

    private fun hasAccessibilitySignal(meta: NotificationMetadata, combinedText: String): Boolean {
        val channel = meta.channelId.orEmpty().lowercase()
        val tag = meta.tag.orEmpty().lowercase()
        if (accessibilityChannelTokens.any { it in channel || it in tag }) return true
        return accessibilityTextPhrases.any { it in combinedText }
    }
}
