package org.stypox.dicio.skills.beeper

import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.AlwaysBestScore
import org.dicio.skill.skill.AlwaysWorstScore
import org.dicio.skill.skill.Score
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.skill.Specificity
import org.stypox.dicio.util.StringUtils
import java.util.Locale

/**
 * Follow-up skill used during [BeeperOutput.ChooseChat] to select a chat by speaking its contact
 * name, network/protocol (e.g. "WhatsApp"), or both (e.g. "Alice on Signal").
 *
 * Uses [Specificity.LOW] so [BeeperChatChooserIndex] takes precedence when the user responds with
 * an ordinal or number (e.g. "the second one").
 */
class BeeperChatChooserName internal constructor(
    private val chats: List<BeeperChat>,
    private val onChatSelected: suspend (SkillContext, BeeperChat) -> SkillOutput,
) :
    Skill<BeeperChat?>(BeeperInfo, Specificity.LOW) {

    override fun score(ctx: SkillContext, input: String): Pair<Score, BeeperChat?> {
        val trimmedInput = input.trim()
        if (trimmedInput.isEmpty()) {
            return Pair(AlwaysWorstScore, null)
        }

        val normalizedInput = trimmedInput.lowercase(Locale.ROOT)

        // First check if the user explicitly disambiguated by network/protocol (e.g. "WhatsApp",
        // "Alice on Signal") and it uniquely identifies one candidate chat.
        val protocolMatches = chats.filter { chat ->
            val rawProtocol = chat.protocol?.lowercase(Locale.ROOT)
            val displayProtocol = BeeperContentProviderClient
                .formatProtocolDisplayName(chat.protocol)
                ?.lowercase(Locale.ROOT)
            (rawProtocol != null && normalizedInput.contains(rawProtocol)) ||
                (displayProtocol != null && normalizedInput.contains(displayProtocol))
        }
        if (protocolMatches.size == 1) {
            return Pair(AlwaysBestScore, protocolMatches[0])
        }

        // Otherwise narrow to protocol matches (if multiple share a protocol) and fuzzy-match
        // against both the raw chat title and "<title> <protocol>". Lower (more negative)
        // contactStringDistance values indicate closer matches; -7 mirrors ContactChooserName.
        val candidatesToScore = protocolMatches.ifEmpty { chats }
        val bestChat = candidatesToScore
            .map { chat ->
                val displayProtocol = BeeperContentProviderClient
                    .formatProtocolDisplayName(chat.protocol)
                val fullLabel = if (displayProtocol != null) {
                    "${chat.title} $displayProtocol"
                } else {
                    chat.title
                }
                val distance = minOf(
                    StringUtils.contactStringDistance(trimmedInput, chat.title),
                    StringUtils.contactStringDistance(trimmedInput, fullLabel),
                )
                Pair(chat, distance)
            }
            .filter { pair -> pair.second < -7 }
            .minByOrNull { pair -> pair.second }
            ?.first

        return Pair(
            if (bestChat == null) AlwaysWorstScore else AlwaysBestScore,
            bestChat,
        )
    }

    override suspend fun generateOutput(ctx: SkillContext, inputData: BeeperChat?): SkillOutput {
        return inputData?.let { onChatSelected(ctx, it) }
            ?: BeeperOutput.ChatNotFound(null)
    }
}
