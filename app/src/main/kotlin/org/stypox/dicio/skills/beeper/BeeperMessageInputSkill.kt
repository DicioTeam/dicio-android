package org.stypox.dicio.skills.beeper

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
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
 * Follow-up skill used after [BeeperOutput.AskMessage] to capture a free-form dictated message
 * body when the user starts a send command without specifying what to say.
 *
 * Uses [Specificity.LOW] because it accepts any non-blank utterance, and always transitions to
 * [BeeperOutput.ConfirmSend] so the user confirms before anything is sent.
 */
class BeeperMessageInputSkill internal constructor(
    private val chat: BeeperChat,
    private val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
    private val repository: BeeperRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Skill<String>(BeeperInfo, Specificity.LOW) {

    override fun score(ctx: SkillContext, input: String): Pair<Score, String> {
        val trimmed = input.trim()
        return if (trimmed.isEmpty()) {
            Pair(AlwaysWorstScore, "")
        } else {
            Pair(AlwaysBestScore, trimmed)
        }
    }

    override suspend fun generateOutput(ctx: SkillContext, inputData: String): SkillOutput {
        return BeeperOutput.ConfirmSend(
            chat = chat,
            message = inputData,
            yesNoData = yesNoData,
            repository = repository,
            ioDispatcher = ioDispatcher,
        )
    }
}
