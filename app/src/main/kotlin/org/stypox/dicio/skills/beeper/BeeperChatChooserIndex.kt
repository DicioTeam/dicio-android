package org.stypox.dicio.skills.beeper

import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.AlwaysBestScore
import org.dicio.skill.skill.AlwaysWorstScore
import org.dicio.skill.skill.Score
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.skill.Specificity

/**
 * Follow-up skill used during [BeeperOutput.ChooseChat] to select a candidate chat by 1-based
 * ordinal or cardinal index (e.g. "first", "number two").
 *
 * Uses [Specificity.HIGH] so spoken numbers are handled here rather than falling through to
 * [BeeperChatChooserName]. Only registered when [SkillContext.parserFormatter] is available.
 */
class BeeperChatChooserIndex internal constructor(
    private val chats: List<BeeperChat>,
    private val onChatSelected: suspend (SkillContext, BeeperChat) -> SkillOutput,
) : Skill<Int>(BeeperInfo, Specificity.HIGH) {

    override fun score(ctx: SkillContext, input: String): Pair<Score, Int> {
        // Parse the first 1-based integer/ordinal from the utterance; 0 indicates no valid index.
        val index = ctx.parserFormatter!!
            .extractNumber(input)
            .preferOrdinal(true)
            .integerOnly(true)
            .parseFirstIfInteger() ?: 0
        return Pair(
            if (index <= 0 || index > chats.size) AlwaysWorstScore else AlwaysBestScore,
            index.toInt(),
        )
    }

    override suspend fun generateOutput(ctx: SkillContext, inputData: Int): SkillOutput {
        return if (inputData > 0 && inputData <= chats.size) {
            onChatSelected(ctx, chats[inputData - 1])
        } else {
            BeeperOutput.ChatNotFound(null)
        }
    }
}
