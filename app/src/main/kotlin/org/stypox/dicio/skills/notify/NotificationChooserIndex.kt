package org.stypox.dicio.skills.notify

import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.AlwaysBestScore
import org.dicio.skill.skill.AlwaysWorstScore
import org.dicio.skill.skill.Score
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.skill.Specificity
import org.dicio.skill.standard.StandardRecognizerData
import org.stypox.dicio.sentences.Sentences

/**
 * Sub-interaction skill that lets the user pick a replyable notification by its 1-based position
 * (for example *"first"* or *"2"*).
 *
 * Uses [Specificity.HIGH] so spoken numbers/ordinals take precedence over [NotificationChooserName].
 *
 * @property notifications Replyable notifications currently presented to the user.
 * @property prefilledMessage Optional reply text already spoken in the initial command; when
 *   non-blank, the flow skips [NotifyOutput.AskReplyMessage] and goes straight to confirmation.
 * @property yesNoData Recognizer data used for the final confirmation prompt.
 */
class NotificationChooserIndex internal constructor(
    private val notifications: List<Notification>,
    private val prefilledMessage: String?,
    private val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
) : Skill<Int>(NotifyInfo, Specificity.HIGH) {

    override fun score(
        ctx: SkillContext,
        input: String,
    ): Pair<Score, Int> {
        val index = ctx.parserFormatter
            ?.extractNumber(input)
            ?.preferOrdinal(true)
            ?.integerOnly(true)
            ?.parseFirstIfInteger() ?: 0

        return Pair(
            if (index <= 0 || index > notifications.size) AlwaysWorstScore else AlwaysBestScore,
            index.toInt(),
        )
    }

    override suspend fun generateOutput(ctx: SkillContext, inputData: Int): SkillOutput {
        val selected = notifications.getOrNull(inputData - 1)
            ?: return NotifyOutput.ReplyCanceled

        return if (!prefilledMessage.isNullOrBlank()) {
            NotifyOutput.ConfirmReply(selected, prefilledMessage.trim(), yesNoData)
        } else {
            NotifyOutput.AskReplyMessage(selected, yesNoData)
        }
    }
}
