package org.stypox.dicio.skills.notify

import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.util.Log
import android.app.Notification as AndroidNotification

open class NotifyHandler : NotificationListenerService() {
    companion object Companion {
        private const val TAG: String = "NotifyHandler"
        var Instance: NotifyHandler? = null

        /**
         * Inspects a platform and extracts its native Direct Reply action, if one exists.
         *
         * Group summary notifications are skipped because they aggregate multiple threads rather
         * than representing a single replyable conversation. Both standard notification actions
         * and [AndroidNotification.WearableExtender] actions are checked so messaging apps that
         * only expose replies through the wearable extender still work.
         */
        internal fun extractReplyAction(androidNotification: AndroidNotification): ReplyAction? {
            if ((androidNotification.flags and AndroidNotification.FLAG_GROUP_SUMMARY) != 0) {
                return null
            }

            // Prefer standard inline actions over WearableExtender actions when both exist.
            val candidateActions = buildList {
                androidNotification.actions?.let { addAll(it) }
                addAll(AndroidNotification.WearableExtender(androidNotification).actions)
            }

            // Keep only actions that have a PendingIntent and accept free-form text via RemoteInput.
            val replyCandidates = candidateActions.mapNotNull { action ->
                val pendingIntent = action.actionIntent ?: return@mapNotNull null
                val freeFormRemoteInput = action.remoteInputs
                    ?.firstOrNull { it.allowFreeFormInput }
                    ?: return@mapNotNull null
                Pair(action, NativeReplyAction(pendingIntent, freeFormRemoteInput))
            }

            if (replyCandidates.isEmpty()) {
                return null
            }

            // On Android 9 (API 28)+, prefer the action explicitly tagged as SEMANTIC_ACTION_REPLY
            // in case a notification exposes multiple RemoteInput actions.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                replyCandidates
                    .firstOrNull { (action, _) ->
                        action.semanticAction == AndroidNotification.Action.SEMANTIC_ACTION_REPLY
                    }
                    ?.let { (_, replyAction) -> return replyAction }
            }

            return replyCandidates.first().second
        }

        /**
         * Sends [replyText] to [notification] using its [ReplyAction] (Android's native
         * [RemoteInput] reply [PendingIntent] in production).
         *
         * @return `true` if the intent was dispatched without error, `false` if no reply action is
         *   available or the target [PendingIntent] was canceled (e.g. notification was dismissed).
         */
        fun sendReply(
            context: Context,
            notification: Notification,
            replyText: String,
        ): Boolean {
            // Look up the freshest PendingIntent in case another message arrived in the same
            // conversation while the user was speaking; fall back to the captured ReplyAction.
            val replyAction = Instance?.findReplyAction(notification.key)
                ?: notification.replyAction
                ?: return false

            return replyAction.send(context, replyText)
        }
    }

    override fun onCreate() {
        super.onCreate()
        Instance = this
    }

    override fun onDestroy() {
        super.onDestroy()
        Instance = null
    }

    /**
     * Returns all currently active non-empty notifications, along with their native Direct Reply
     * actions when supported by the posting app.
     */
    fun getActiveNotificationsList(): List<Notification> {
        // getActiveNotifications() can only be called inside NotificationListenerService
        // and may return null if the listener is not yet connected.
        return activeNotifications?.mapNotNull { statusBarNotification ->
            val extras = statusBarNotification.notification.extras
            // Use getCharSequence() instead of getString() because many messaging apps place
            // SpannableString values in EXTRA_TITLE / EXTRA_TEXT.
            val title = extras.getCharSequence(AndroidNotification.EXTRA_TITLE)?.toString()
            val message = extras.getCharSequence(AndroidNotification.EXTRA_TEXT)?.toString()
            if (title.isNullOrBlank() && message.isNullOrBlank()) {
                return@mapNotNull null // skip empty notifications (like from android_system)
            }

            val appName = try {
                val appInfo = packageManager.getApplicationInfo(statusBarNotification.packageName, 0)
                packageManager.getApplicationLabel(appInfo).toString()
            } catch (e: Exception) {
                Log.e(TAG, "Could not get app name", e)
                ""
            }

            val replyAction = extractReplyAction(statusBarNotification.notification)

            Notification(
                appName = appName,
                title = title ?: "",
                message = message ?: "",
                key = statusBarNotification.key,
                replyAction = replyAction,
            )
        } ?: emptyList()
    }

    /**
     * Finds the latest [ReplyAction] for an active notification identified by [notificationKey],
     * or `null` if that notification is no longer active or has no reply action.
     */
    fun findReplyAction(notificationKey: String): ReplyAction? {
        if (notificationKey.isEmpty()) {
            return null
        }
        return activeNotifications
            ?.firstOrNull { it.key == notificationKey }
            ?.let { extractReplyAction(it.notification) }
    }
}

/**
 * Represents a notification's ability to receive a reply.
 *
 * Production instances are [NativeReplyAction] objects wrapping Android's [PendingIntent] and
 * [RemoteInput]; unit tests can supply lightweight fakes without Android framework classes.
 */
interface ReplyAction {
    /** Dispatches [replyText] to the notification's reply target, returning `true` on success. */
    fun send(context: Context, replyText: String): Boolean
}

/**
 * Native Android Direct Reply implementation backed by a notification's [PendingIntent] and
 * free-form [RemoteInput].
 *
 * @property pendingIntent The [PendingIntent] provided by the messaging app to receive the reply.
 * @property remoteInput The free-form [RemoteInput] specifying the bundle key expected by the app.
 */
data class NativeReplyAction(
    val pendingIntent: PendingIntent,
    val remoteInput: RemoteInput,
) : ReplyAction {
    override fun send(context: Context, replyText: String): Boolean {
        return try {
            val replyIntent = Intent()
            val results = Bundle().apply {
                putCharSequence(remoteInput.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(
                arrayOf(remoteInput),
                replyIntent,
                results,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                // Mark this reply as free-form input rather than a canned suggestion chip.
                RemoteInput.setResultsSource(replyIntent, RemoteInput.SOURCE_FREE_FORM_INPUT)
            }
            pendingIntent.send(context, 0, replyIntent)
            true
        } catch (e: PendingIntent.CanceledException) {
            // The notification was likely dismissed or superseded before the reply was sent.
            Log.e("NotifyHandler", "Failed to send notification reply: PendingIntent was canceled", e)
            false
        } catch (e: Exception) {
            Log.e("NotifyHandler", "Failed to send notification reply", e)
            false
        }
    }
}

/**
 * Either [message] or [title] will be non-empty.
 *
 * @property appName Human-readable name of the app that posted the notification.
 * @property title Notification title (usually the sender or conversation title).
 * @property message Notification message body.
 * @property key Unique [android.service.notification.StatusBarNotification.getKey] identifier.
 * @property replyAction Present when the notification supports native Android Direct Reply.
 */
data class Notification(
    val appName: String,
    val title: String,
    val message: String,
    val key: String = "",
    val replyAction: ReplyAction? = null,
) {
    /** Whether this notification can be replied to via Android's native Direct Reply intent. */
    val canReply: Boolean
        get() = replyAction != null

    /** Concise label identifying the sender or app when speaking/displaying reply prompts. */
    val displayName: String
        get() = title.ifBlank { appName }
}
