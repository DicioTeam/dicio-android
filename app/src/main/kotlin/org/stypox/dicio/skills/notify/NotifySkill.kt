package org.stypox.dicio.skills.notify

import kotlinx.coroutines.flow.first
import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.SkillInfo
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.standard.StandardRecognizerData
import org.dicio.skill.standard.StandardRecognizerSkill
import org.stypox.dicio.sentences.Sentences
import org.stypox.dicio.sentences.Sentences.Notify
import org.stypox.dicio.skills.notify.NotifyInfo.notifyDataStore

/**
 * Handles both reading active notifications ([Notify.Notifications]) and directly replying to a
 * notification via Android's native Direct Reply intent ([Notify.Reply]).
 */
class NotifySkill(
    correspondingSkillInfo: SkillInfo,
    data: StandardRecognizerData<Notify>,
    private val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>?,
) : StandardRecognizerSkill<Notify>(correspondingSkillInfo, data) {

    override suspend fun generateOutput(ctx: SkillContext, inputData: Notify): SkillOutput {
        val notifications = NotifyHandler.Instance?.getActiveNotificationsList()
        return when (inputData) {
            is Notify.Notifications -> {
                // Respect the user's preference for whether Dicio should ask to reply after
                // reading notifications aloud.
                val askToReply = ctx.android.notifyDataStore.data.first().askToReply
                NotifyOutput.Notifications(
                    notifications = notifications,
                    askToReply = askToReply,
                    yesNoData = yesNoData,
                )
            }

            is Notify.Reply -> handleDirectReply(
                ctx = ctx,
                notifications = notifications,
                who = inputData.who,
                message = inputData.message,
            )
        }
    }

    /**
     * Routes a direct voice reply command (e.g. *"Reply to Alice saying I'm on my way"*) through
     * notification matching, disambiguation, message capture, and confirmation.
     */
    private fun handleDirectReply(
        ctx: SkillContext,
        notifications: List<Notification>?,
        who: String?,
        message: String?,
    ): SkillOutput {
        // If the NotificationListenerService isn't connected, surface the existing failure output.
        if (notifications == null) {
            return NotifyOutput.Notifications(
                notifications = null,
                askToReply = false,
                yesNoData = yesNoData,
            )
        }

        val replyable = notifications.filter { it.canReply }
        if (replyable.isEmpty()) {
            return NotifyOutput.NoReplyableNotifications
        }

        val trimmedMessage = message?.trim()?.takeIf { it.isNotEmpty() }
        val trimmedWho = who?.trim()?.takeIf { it.isNotEmpty() }

        // Resolve which replyable notification(s) the user referred to.
        val matched = if (trimmedWho == null) {
            replyable
        } else {
            // Support ordinal/number targets (e.g. "reply to the first one") as well as sender/app names.
            val ordinalIndex = ctx.parserFormatter
                ?.extractNumber(trimmedWho)
                ?.preferOrdinal(true)
                ?.integerOnly(true)
                ?.parseFirstIfInteger()
                ?.toInt()
            val byIndex = ordinalIndex?.let { idx -> replyable.getOrNull(idx - 1) }

            if (byIndex != null) {
                listOf(byIndex)
            } else {
                filterNotificationsForDirectReply(replyable, trimmedWho)
            }
        }

        if (matched.isEmpty()) {
            return NotifyOutput.NoMatchingNotification(trimmedWho ?: "")
        }

        val confirmYesNoData = yesNoData
            ?: return NotifyOutput.ReplyCanceled

        return when {
            matched.size == 1 && trimmedMessage != null -> {
                // Both target and reply text are known: jump straight to confirmation.
                NotifyOutput.ConfirmReply(matched[0], trimmedMessage, confirmYesNoData)
            }
            matched.size == 1 -> {
                // Single target identified, ask the user what message to send.
                NotifyOutput.AskReplyMessage(matched[0], confirmYesNoData)
            }
            else -> {
                // Multiple candidates exist: ask the user to choose which one to reply to.
                NotifyOutput.ChooseNotification(
                    notifications = matched,
                    prefilledMessage = trimmedMessage,
                    yesNoData = confirmYesNoData,
                )
            }
        }
    }
}
