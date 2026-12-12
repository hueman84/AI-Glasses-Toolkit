package com.example.bridge

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.TextUtils

/**
 * Lightweight NotificationListenerService used to query Android's MediaSessionManager
 * active media controllers and detect active ongoing call notifications from
 * Microsoft Teams, Google Meet, and Gemini Live for live VoIP preflight readiness
 * and clean call hang-up.
 */
class MuseMediaListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        instanceRef = java.lang.ref.WeakReference(this)
        refreshTrackedMusicPackage(applicationContext)
        refreshVoipCallDetection()
    }

    override fun onListenerDisconnected() {
        isConnected = false
        instanceRef = java.lang.ref.WeakReference(null)
        BridgeRuntimeState.updateVoipCallDetection(VoipCallDetectionState())
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        val pkg = sbn?.packageName ?: return
        if (BridgeRuntimeState.isTeamsPackage(pkg) || BridgeRuntimeState.isGoogleMeetPackage(pkg)) {
            refreshVoipCallDetection()
        }
        if (BridgeRuntimeState.isGeminiPackage(pkg) && isGeminiLiveNotificationActive()) {
            MuseCallAccessibilityService.getInstance()?.notifyGeminiLiveConnectedFromNotification()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        val pkg = sbn?.packageName ?: return
        if (BridgeRuntimeState.isTeamsPackage(pkg) || BridgeRuntimeState.isGoogleMeetPackage(pkg)) {
            refreshVoipCallDetection()
        }
    }

    companion object {
        @Volatile
        private var isConnected: Boolean = false

        @Volatile
        private var instanceRef: java.lang.ref.WeakReference<MuseMediaListenerService?> =
            java.lang.ref.WeakReference(null)

        @Volatile
        private var lastExternalMusicPackage: String? = null

        private val GEMINI_NOTIF_END_KEYWORDS = listOf(
            "end",
            "stop",
            "hang up",
            "disconnect",
            "close",
            "exit",
            "leave",
            "finish"
        )

        private val GEMINI_NOTIF_EXCLUDED_ACTION_KEYWORDS = listOf(
            "mute",
            "unmute",
            "hold",
            "pause",
            "resume",
            "camera",
            "video",
            "share"
        )

        fun isEnabled(context: Context): Boolean {
            if (isConnected) return true
            val expected = ComponentName(context, MuseMediaListenerService::class.java)
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false

            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabled)
            while (splitter.hasNext()) {
                val entry = ComponentName.unflattenFromString(splitter.next())
                if (entry == expected) return true
            }
            return false
        }

        fun isConnectedListener(): Boolean = isConnected && instanceRef.get() != null

        /**
         * Returns true if Google Gemini / Google App currently has an active ongoing
         * Gemini Live session notification posted in the status bar.
         */
        fun isGeminiLiveNotificationActive(): Boolean {
            return findActiveGeminiLiveNotification() != null
        }

        /**
         * Attempts to end an active Gemini Live session immediately by invoking the
         * "End" / "Stop" action on Gemini Live's ongoing foreground notification.
         * Works even while Gemini is minimized or behind the lock screen.
         */
        fun endGeminiLiveViaNotification(): String? {
            val sbn = findActiveGeminiLiveNotification() ?: return null
            val actions = sbn.notification?.actions ?: return null
            val endAction = actions.firstOrNull { action ->
                val title = action.title?.toString()?.trim()?.lowercase().orEmpty()
                if (title.isBlank()) return@firstOrNull false
                if (GEMINI_NOTIF_EXCLUDED_ACTION_KEYWORDS.any { title.contains(it) }) {
                    return@firstOrNull false
                }
                GEMINI_NOTIF_END_KEYWORDS.any { title.contains(it) }
            } ?: return null

            val actionLabel = endAction.title?.toString()?.trim().orEmpty().ifBlank { "End" }
            val sent = runCatching {
                endAction.actionIntent?.send()
                true
            }.getOrDefault(false)
            return if (sent) actionLabel else null
        }

        private fun findActiveGeminiLiveNotification(): android.service.notification.StatusBarNotification? {
            val service = instanceRef.get() ?: return null
            if (!isConnected) return null
            val notifications = runCatching { service.activeNotifications }.getOrNull() ?: return null

            return notifications.firstOrNull { sbn ->
                if (!BridgeRuntimeState.isGeminiPackage(sbn.packageName)) return@firstOrNull false
                val notif = sbn.notification ?: return@firstOrNull false
                val extras = notif.extras
                val title = extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.lowercase().orEmpty()
                val text = extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()?.lowercase().orEmpty()
                val subText = extras?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString()?.lowercase().orEmpty()
                val actionTitles = notif.actions?.joinToString(" ") {
                    it.title?.toString()?.lowercase().orEmpty()
                }.orEmpty()
                val combined = "$title $text $subText $actionTitles"

                val hasLiveHint = combined.contains("live") ||
                    combined.contains("gemini") && (
                        combined.contains("listening") ||
                            combined.contains("speaking") ||
                            combined.contains("on hold") ||
                            combined.contains("muted") ||
                            combined.contains("in conversation")
                        )
                val hasSessionControlAction = notif.actions?.any { action ->
                    val act = action.title?.toString()?.lowercase().orEmpty()
                    act.contains("end") || act.contains("hold") || act.contains("mute") || act.contains("pause")
                } == true

                val isOngoingOrCall = sbn.isOngoing ||
                    (notif.flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0 ||
                    (notif.flags and android.app.Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
                    notif.category == android.app.Notification.CATEGORY_CALL

                isOngoingOrCall && (hasLiveHint || hasSessionControlAction)
            }
        }

        /**
         * Returns true if Google Meet currently has an active ongoing call/meeting notification
         * posted in the status bar.
         */
        fun isGoogleMeetNotificationActive(): Boolean {
            return findActiveGoogleMeetNotification() != null
        }

        /**
         * Attempts to leave/end an active Google Meet call immediately by invoking the
         * "Leave" / "Hang up" / "End" action on Google Meet's ongoing call notification.
         * Works even while Meet is backgrounded, controls are auto-hidden, or behind lock screen.
         */
        fun endGoogleMeetViaNotification(): String? {
            val sbn = findActiveGoogleMeetNotification() ?: return null
            val actions = sbn.notification?.actions ?: return null
            val endAction = actions.firstOrNull { action ->
                val title = action.title?.toString()?.trim()?.lowercase().orEmpty()
                if (title.isBlank()) return@firstOrNull false
                if (GEMINI_NOTIF_EXCLUDED_ACTION_KEYWORDS.any { title.contains(it) }) {
                    return@firstOrNull false
                }
                GEMINI_NOTIF_END_KEYWORDS.any { title.contains(it) }
            } ?: return null

            val actionLabel = endAction.title?.toString()?.trim().orEmpty().ifBlank { "Leave" }
            val sent = runCatching {
                endAction.actionIntent?.send()
                true
            }.getOrDefault(false)
            return if (sent) actionLabel else null
        }

        private fun findActiveGoogleMeetNotification(): android.service.notification.StatusBarNotification? {
            val service = instanceRef.get() ?: return null
            if (!isConnected) return null
            val notifications = runCatching { service.activeNotifications }.getOrNull() ?: return null

            return notifications.firstOrNull { sbn ->
                if (!BridgeRuntimeState.isGoogleMeetPackage(sbn.packageName)) return@firstOrNull false
                val notif = sbn.notification ?: return@firstOrNull false
                val extras = notif.extras
                val title = extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.lowercase().orEmpty()
                val text = extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()?.lowercase().orEmpty()
                val subText = extras?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString()?.lowercase().orEmpty()
                val actionTitles = notif.actions?.joinToString(" ") {
                    it.title?.toString()?.lowercase().orEmpty()
                }.orEmpty()
                val combined = "$title $text $subText $actionTitles"

                val hasCallHint = combined.contains("call") ||
                    combined.contains("meeting") ||
                    combined.contains("ongoing") ||
                    combined.contains("return to") ||
                    combined.contains("leave") ||
                    combined.contains("hang up")
                val hasCallAction = notif.actions?.any { action ->
                    val act = action.title?.toString()?.lowercase().orEmpty()
                    act.contains("leave") || act.contains("hang up") || act.contains("end") || act.contains("mute")
                } == true

                val isOngoingOrCall = sbn.isOngoing ||
                    (notif.flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0 ||
                    (notif.flags and android.app.Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
                    notif.category == android.app.Notification.CATEGORY_CALL

                isOngoingOrCall && (hasCallHint || hasCallAction)
            }
        }

        /**
         * Returns true if Microsoft Teams currently has an active ongoing call/meeting notification
         * posted in the status bar.
         */
        fun isMicrosoftTeamsNotificationActive(): Boolean {
            return findActiveMicrosoftTeamsNotification() != null
        }

        private fun findActiveMicrosoftTeamsNotification(): StatusBarNotification? {
            val service = instanceRef.get() ?: return null
            if (!isConnected) return null
            val notifications = runCatching { service.activeNotifications }.getOrNull() ?: return null

            return notifications.firstOrNull { sbn ->
                if (!BridgeRuntimeState.isTeamsPackage(sbn.packageName)) return@firstOrNull false
                val notif = sbn.notification ?: return@firstOrNull false
                val extras = notif.extras
                val title = extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.lowercase().orEmpty()
                val text = extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()?.lowercase().orEmpty()
                val subText = extras?.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT)?.toString()?.lowercase().orEmpty()
                val actionTitles = notif.actions?.joinToString(" ") {
                    it.title?.toString()?.lowercase().orEmpty()
                }.orEmpty()
                val combined = "$title $text $subText $actionTitles"

                val hasCallHint = combined.contains("call") ||
                    combined.contains("meeting") ||
                    combined.contains("ongoing") ||
                    combined.contains("on hold") ||
                    combined.contains("return to") ||
                    combined.contains("connected") ||
                    combined.contains("hang up") ||
                    combined.contains("leave") ||
                    combined.contains("mute")
                val hasCallAction = notif.actions?.any { action ->
                    val act = action.title?.toString()?.lowercase().orEmpty()
                    act.contains("hang up") || act.contains("leave") || act.contains("end") ||
                        act.contains("mute") || act.contains("unmute") || act.contains("hold")
                } == true

                val isOngoingOrCall = sbn.isOngoing ||
                    (notif.flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0 ||
                    (notif.flags and android.app.Notification.FLAG_FOREGROUND_SERVICE) != 0 ||
                    notif.category == android.app.Notification.CATEGORY_CALL

                isOngoingOrCall && (hasCallHint || hasCallAction)
            }
        }

        /**
         * Refreshes the live Microsoft Teams and Google Meet ongoing call detection state
         * surfaced to the Meeting Notes VoIP Preflight Readiness panel.
         */
        fun refreshVoipCallDetection() {
            val teamsNotif = findActiveMicrosoftTeamsNotification()
            val meetNotif = findActiveGoogleMeetNotification()
            BridgeRuntimeState.updateVoipCallDetection(
                VoipCallDetectionState(
                    isTeamsCallActive = teamsNotif != null,
                    teamsCallDetail = extractNotificationLabel(teamsNotif),
                    isGoogleMeetCallActive = meetNotif != null,
                    googleMeetCallDetail = extractNotificationLabel(meetNotif)
                )
            )
        }

        private fun extractNotificationLabel(sbn: StatusBarNotification?): String? {
            val extras = sbn?.notification?.extras ?: return null
            val title = extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val text = extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
            return when {
                title.isNotBlank() && text.isNotBlank() -> "$title · $text"
                title.isNotBlank() -> title
                text.isNotBlank() -> text
                else -> null
            }?.take(72)
        }

        fun lastTrackedMusicPackage(): String? = lastExternalMusicPackage

        fun refreshTrackedMusicPackage(context: Context) {
            if (!isEnabled(context)) return
            val controllers = getExternalMusicControllers(context)
            val playing = controllers.firstOrNull { controller ->
                val state = controller.playbackState?.state
                state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
            }
            val candidate = playing ?: controllers.firstOrNull { controller ->
                val state = controller.playbackState?.state
                state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_STOPPED
            }
            if (candidate != null && !candidate.packageName.isNullOrBlank()) {
                lastExternalMusicPackage = candidate.packageName
            }
        }

        /**
         * Directly invokes transportControls.play() on the user's active/paused music player.
         * Returns the app's display name if a matching MediaController was found and signaled,
         * or null if Notification Access isn't enabled or no external media controller is active.
         */
        fun resumeExternalMusicPlayer(context: Context): String? {
            if (!isEnabled(context)) return null
            val controllers = getExternalMusicControllers(context)
            if (controllers.isEmpty()) return null

            val preferredPkg = lastExternalMusicPackage
            val target = controllers.firstOrNull { it.packageName == preferredPkg }
                ?: controllers.firstOrNull { controller ->
                    val state = controller.playbackState?.state
                    state == PlaybackState.STATE_PAUSED || state == PlaybackState.STATE_STOPPED
                }
                ?: controllers.firstOrNull { controller ->
                    val actions = controller.playbackState?.actions ?: 0L
                    (actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)) != 0L
                }
                ?: controllers.first()

            lastExternalMusicPackage = target.packageName

            return runCatching {
                target.transportControls.play()
                resolveAppLabel(context, target.packageName)
            }.getOrNull()
        }

        private fun getExternalMusicControllers(context: Context): List<MediaController> {
            return runCatching {
                val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val component = ComponentName(context, MuseMediaListenerService::class.java)
                val ownPkg = context.packageName
                manager.getActiveSessions(component).filter { controller ->
                    val pkg = controller.packageName
                    !pkg.isNullOrBlank() &&
                        pkg != ownPkg &&
                        pkg != BridgeRuntimeState.MUSE_PACKAGE_NAME &&
                        !BridgeRuntimeState.isGeminiPackage(pkg) &&
                        !BridgeRuntimeState.isGoogleMeetPackage(pkg) &&
                        !BridgeRuntimeState.isTeamsPackage(pkg)
                }
            }.getOrDefault(emptyList())
        }

        private fun resolveAppLabel(context: Context, packageName: String): String {
            return runCatching {
                val appInfo = context.packageManager.getApplicationInfo(packageName, 0)
                context.packageManager.getApplicationLabel(appInfo).toString()
            }.getOrDefault(packageName)
        }
    }
}
