package org.stypox.dicio.skills.notify

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.AlwaysWorstScore
import org.dicio.skill.skill.InteractionPlan
import org.dicio.skill.skill.Score
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.standard.StandardRecognizerData
import org.stypox.dicio.R
import org.stypox.dicio.io.graphical.Body
import org.stypox.dicio.io.graphical.Headline
import org.stypox.dicio.io.graphical.HeadlineSpeechSkillOutput
import org.stypox.dicio.sentences.Sentences
import org.stypox.dicio.util.RecognizeEverythingSkill
import org.stypox.dicio.util.RecognizeYesNoSkill
import org.stypox.dicio.util.StringUtils
import org.stypox.dicio.util.getString

/**
 * Outputs produced by the Notify skill across both notification reading and the multi-turn
 * native Android Direct Reply conversation flow:
 *
 * `Notifications` (optional prompt) / `Notify.Reply`
 *   → `ChooseNotification` (when multiple replyable notifications match)
 *   → `AskReplyMessage` (captures dictated reply text)
 *   → `ConfirmReply` (reads reply back and waits for Yes/No)
 *   → `ReplySent` / `ReplyCanceled`
 */
sealed interface NotifyOutput : SkillOutput {

    /**
     * Reads active notifications and, when [askToReply] is enabled and at least one notification
     * supports native Direct Reply, asks the user if they want to reply and starts a
     * sub-interaction.
     */
    data class Notifications(
        val notifications: List<Notification>?,
        val askToReply: Boolean = false,
        val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>? = null,
    ) : NotifyOutput {
        private val replyableNotifications: List<Notification> =
            notifications?.filter { it.canReply }.orEmpty()

        private val shouldAskToReply: Boolean =
            askToReply && yesNoData != null && replyableNotifications.isNotEmpty()

        override fun getSpeechOutput(ctx: SkillContext): String {
            if (notifications == null) {
                return ctx.getString(R.string.skill_notify_failed)
            } else if (notifications.isEmpty()) {
                return ctx.getString(R.string.skill_notify_no_notifications)
            }

            val spokenNotifications = notifications.joinToString(" ") { notification ->
                val message = StringUtils.joinNonBlank(
                    notification.title,
                    notification.message,
                    separator = ctx.getString(R.string.skill_notify_messages_separator),
                )
                if (notification.appName.isEmpty()) {
                    ctx.getString(R.string.skill_notify_message_no_app, message)
                } else {
                    ctx.getString(R.string.skill_notify_message_app, notification.appName, message)
                }
            }

            if (!shouldAskToReply) {
                return spokenNotifications
            }

            val followUpPrompt = if (replyableNotifications.size == 1) {
                ctx.getString(
                    R.string.skill_notify_ask_reply_single,
                    replyableNotifications[0].displayName,
                )
            } else {
                ctx.getString(R.string.skill_notify_ask_reply_multiple)
            }
            return "$spokenNotifications $followUpPrompt"
        }

        override fun getInteractionPlan(ctx: SkillContext): InteractionPlan {
            val confirmYesNoData = yesNoData
            if (!shouldAskToReply || confirmYesNoData == null) {
                return InteractionPlan.FinishInteraction
            }

            val nextSkills = buildList<Skill<*>> {
                // Always accept a direct "Yes" / "No" answer to the follow-up prompt.
                add(object : RecognizeYesNoSkill(NotifyInfo, confirmYesNoData) {
                    override suspend fun generateOutput(
                        ctx: SkillContext,
                        inputData: Boolean,
                    ): SkillOutput {
                        return if (!inputData) {
                            ReplyCanceled
                        } else if (replyableNotifications.size == 1) {
                            AskReplyMessage(replyableNotifications[0], confirmYesNoData)
                        } else {
                            ChooseNotification(
                                notifications = replyableNotifications,
                                prefilledMessage = null,
                                yesNoData = confirmYesNoData,
                            )
                        }
                    }
                })

                // When multiple replyable notifications exist, also let the user skip the extra
                // "Yes" turn by immediately saying a number (e.g. "first") or sender/app name.
                if (replyableNotifications.size > 1) {
                    if (ctx.parserFormatter != null) {
                        add(
                            NotificationChooserIndex(
                                notifications = replyableNotifications,
                                prefilledMessage = null,
                                yesNoData = confirmYesNoData,
                            )
                        )
                    }
                    add(
                        NotificationChooserName(
                            notifications = replyableNotifications,
                            prefilledMessage = null,
                            yesNoData = confirmYesNoData,
                        )
                    )
                }
            }

            return InteractionPlan.StartSubInteraction(
                reopenMicrophone = true,
                nextSkills = nextSkills,
            )
        }

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            if (notifications == null) {
                Headline(stringResource(R.string.skill_notify_failed))
            } else if (notifications.isEmpty()) {
                Headline(stringResource(R.string.skill_notify_no_notifications))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (notification in notifications) {
                        NotificationBox(notification)
                    }
                    if (shouldAskToReply) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Body(
                            text = if (replyableNotifications.size == 1) {
                                stringResource(
                                    R.string.skill_notify_ask_reply_single,
                                    replyableNotifications[0].displayName,
                                )
                            } else {
                                stringResource(R.string.skill_notify_ask_reply_multiple)
                            }
                        )
                    }
                }
            }
        }
    }

    /**
     * Lists replyable notifications with 1-based numbers and lets the user choose which one to
     * reply to by index, sender/app name, or cancel with "no"/"stop".
     */
    data class ChooseNotification(
        val notifications: List<Notification>,
        val prefilledMessage: String?,
        val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
    ) : NotifyOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(R.string.skill_notify_choose_notification)

        override fun getInteractionPlan(ctx: SkillContext): InteractionPlan {
            val nextSkills = buildList<Skill<*>> {
                if (ctx.parserFormatter != null) {
                    add(NotificationChooserIndex(notifications, prefilledMessage, yesNoData))
                }
                add(NotificationChooserName(notifications, prefilledMessage, yesNoData))

                // Allow the user to abort selection by saying "no", "stop", etc., without matching
                // affirmative words like "yes".
                add(object : Skill<Unit>(NotifyInfo, yesNoData.specificity) {
                    override fun score(ctx: SkillContext, input: String): Pair<Score, Unit> {
                        val (score, result) = yesNoData.score(ctx, input)
                        return if (result is Sentences.UtilYesNo.No) {
                            Pair(score, Unit)
                        } else {
                            Pair(AlwaysWorstScore, Unit)
                        }
                    }

                    override suspend fun generateOutput(ctx: SkillContext, inputData: Unit): SkillOutput {
                        return ReplyCanceled
                    }
                })
            }

            // ReplaceSubInteraction safely pops an existing sub-interaction batch if one is active
            // (when coming from Notifications) and is a no-op pop when starting from Notify.Reply.
            return InteractionPlan.ReplaceSubInteraction(
                reopenMicrophone = true,
                nextSkills = nextSkills,
            )
        }

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Headline(text = getSpeechOutput(ctx))
                notifications.forEachIndexed { index, notification ->
                    NotificationBox(notification = notification, index = index + 1)
                }
            }
        }
    }

    /**
     * Prompts the user to dictate the reply message for [notification].
     *
     * Uses [RecognizeEverythingSkill] so any dictated reply (even short replies like *"No"* or
     * *"Stop"*) is captured verbatim; the user can still cancel on the subsequent [ConfirmReply]
     * confirmation turn.
     */
    data class AskReplyMessage(
        val notification: Notification,
        val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
        val replySender: (SkillContext, Notification, String) -> Boolean =
            { ctx, target, text -> NotifyHandler.sendReply(ctx.android, target, text) },
    ) : NotifyOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(R.string.skill_notify_ask_reply_message, notification.displayName)

        override fun getInteractionPlan(ctx: SkillContext): InteractionPlan {
            val captureMessageSkill = object : RecognizeEverythingSkill(NotifyInfo) {
                override suspend fun generateOutput(
                    ctx: SkillContext,
                    inputData: String,
                ): SkillOutput {
                    val replyText = inputData.trim()
                    if (replyText.isEmpty()) {
                        return ReplyCanceled
                    }
                    return ConfirmReply(
                        notification = notification,
                        replyText = replyText,
                        yesNoData = yesNoData,
                        replySender = replySender,
                    )
                }
            }

            return InteractionPlan.ReplaceSubInteraction(
                reopenMicrophone = true,
                nextSkills = listOf(captureMessageSkill),
            )
        }

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Headline(text = getSpeechOutput(ctx))
                NotificationBox(notification)
            }
        }
    }

    /**
     * Reads back the target recipient and [replyText] and waits for Yes/No confirmation before
     * dispatching the native Android Direct Reply intent.
     */
    data class ConfirmReply(
        val notification: Notification,
        val replyText: String,
        val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
        val replySender: (SkillContext, Notification, String) -> Boolean =
            { ctx, target, text -> NotifyHandler.sendReply(ctx.android, target, text) },
    ) : NotifyOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(
                R.string.skill_notify_confirm_reply,
                notification.displayName,
                replyText,
            )

        override fun getInteractionPlan(ctx: SkillContext): InteractionPlan {
            val confirmYesNoSkill = object : RecognizeYesNoSkill(NotifyInfo, yesNoData) {
                override suspend fun generateOutput(
                    ctx: SkillContext,
                    inputData: Boolean,
                ): SkillOutput {
                    return if (inputData) {
                        val sent = replySender(ctx, notification, replyText)
                        ReplySent(
                            notification = notification,
                            replyText = replyText,
                            success = sent,
                        )
                    } else {
                        ReplyCanceled
                    }
                }
            }

            return InteractionPlan.ReplaceSubInteraction(
                reopenMicrophone = true,
                nextSkills = listOf(confirmYesNoSkill),
            )
        }

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            Column {
                Headline(text = getSpeechOutput(ctx))
                Spacer(modifier = Modifier.height(4.dp))
                Body(text = replyText)
            }
        }
    }

    /**
     * Terminal output reporting whether sending [replyText] via Android's native reply intent
     * succeeded or failed (for example if the notification was dismissed before confirming).
     */
    data class ReplySent(
        val notification: Notification,
        val replyText: String,
        val success: Boolean,
    ) : NotifyOutput {
        override fun getSpeechOutput(ctx: SkillContext): String = if (success) {
            ctx.getString(R.string.skill_notify_reply_sent, notification.displayName)
        } else {
            ctx.getString(R.string.skill_notify_reply_failed, notification.displayName)
        }

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            Column {
                Headline(text = getSpeechOutput(ctx))
                if (success) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Body(text = replyText)
                }
            }
        }
    }

    /** Terminal output when the user declines or cancels replying. */
    data object ReplyCanceled : NotifyOutput, HeadlineSpeechSkillOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(R.string.skill_notify_reply_canceled)
    }

    /** Terminal output when the user asks to reply but no active notification supports replies. */
    data object NoReplyableNotifications : NotifyOutput, HeadlineSpeechSkillOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(R.string.skill_notify_no_replyable_notifications)
    }

    /** Terminal output when a direct reply target [query] did not match any replyable notification. */
    data class NoMatchingNotification(val query: String) : NotifyOutput, HeadlineSpeechSkillOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(R.string.skill_notify_no_matching_notification, query)
    }
}

@Composable
private fun NotificationBox(
    notification: Notification,
    index: Int? = null,
) {
    Column {
        if (index != null || notification.appName.isNotBlank() || notification.title.isNotBlank()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = buildAnnotatedString {
                        if (index != null) {
                            withStyle(style = SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("$index. ")
                            }
                        }
                        withStyle(style = SpanStyle(fontStyle = FontStyle.Italic)) {
                            append(notification.appName)
                        }
                        if (notification.appName.isNotBlank() && notification.title.isNotBlank()) {
                            append(StringUtils.DEFAULT_SEPARATOR)
                        }
                        withStyle(style = SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(notification.title)
                        }
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                // Show a subtle reply indicator when the notification supports native Direct Reply.
                if (notification.canReply) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Reply,
                        contentDescription = stringResource(R.string.skill_notify_replyable_icon_description),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
        Text(
            text = notification.message,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
