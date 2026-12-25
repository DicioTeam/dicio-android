package org.stypox.dicio.skills.beeper

import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.AlwaysBestScore
import org.dicio.skill.skill.AlwaysWorstScore
import org.dicio.skill.skill.Score
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.skill.Specificity
import org.dicio.skill.standard.util.nfkdNormalizeWord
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
    private val onChatSelected: suspend (BeeperChat) -> SkillOutput,
) :
    Skill<BeeperChat?>(BeeperInfo, Specificity.LOW) {

    override fun score(ctx: SkillContext, input: String): Pair<Score, BeeperChat?> {
        val trimmedInput = input.trim()
        if (trimmedInput.isEmpty()) {
            return Pair(AlwaysWorstScore, null)
        }

        val spokenProtocols = extractSpokenProtocols(trimmedInput)
        val chatsWithProtocol = chats.map { chat ->
            chat to BeeperContentProviderClient.formatProtocolDisplayName(chat.protocol)
        }

        // First check if the user explicitly disambiguated by network/protocol (e.g. "WhatsApp",
        // "Alice on Signal", "Alex on X") using whole-word/bigram tokens so names like "Alex" or
        // "Max" do not falsely match "X".
        val protocolMatches = chatsWithProtocol.filter { (chat, displayProtocol) ->
            val rawNorm = BeeperContentProviderClient.normalizeProtocol(chat.protocol)
            val displayNorm = BeeperContentProviderClient.normalizeProtocol(displayProtocol)
            (rawNorm != null && rawNorm in spokenProtocols) ||
                (displayNorm != null && displayNorm in spokenProtocols)
        }
        if (protocolMatches.size == 1) {
            return Pair(AlwaysBestScore, protocolMatches[0].first)
        }

        // Otherwise narrow to protocol matches (if multiple share a protocol) and fuzzy-match
        // against both the raw chat title and "<title> <protocol>". Lower (more negative)
        // contactStringDistance values indicate closer matches; -7 mirrors ContactChooserName,
        // while exact/word matches also allow short (<= 3-char) names like "Bob" or "Bo".
        val candidatesToScore = protocolMatches.ifEmpty { chatsWithProtocol }
        val cleanInput = cleanForMatching(trimmedInput)
        val bestChat = candidatesToScore
            .mapNotNull { (chat, displayProtocol) ->
                val fullLabel = if (displayProtocol != null) {
                    "${chat.title} $displayProtocol"
                } else {
                    chat.title
                }
                val distance = minOf(
                    StringUtils.contactStringDistance(trimmedInput, chat.title),
                    StringUtils.contactStringDistance(trimmedInput, fullLabel),
                )
                val cleanTitle = cleanForMatching(chat.title)
                val isExact = cleanInput.isNotEmpty() && cleanTitle == cleanInput
                val matchesShortWord = cleanInput.length >= 2 &&
                    splitCleanedWords(chat.title).any { it == cleanInput }
                if (distance < -7 || isExact || matchesShortWord) {
                    Triple(chat, distance, isExact)
                } else {
                    null
                }
            }
            .minWithOrNull(
                compareBy<Triple<BeeperChat, Int, Boolean>> { it.second }
                    .thenByDescending { it.third }
            )
            ?.first

        return Pair(
            if (bestChat == null) AlwaysWorstScore else AlwaysBestScore,
            bestChat,
        )
    }

    override suspend fun generateOutput(ctx: SkillContext, inputData: BeeperChat?): SkillOutput {
        return inputData?.let { onChatSelected(it) }
            ?: BeeperOutput.ChatNotFound(null)
    }

    private companion object {
        private val NON_ALPHANUMERIC_REGEX = Regex("[^a-z0-9]+")
        private val WORD_DELIMITERS_REGEX = Regex("[^\\p{L}\\d]+")

        private fun extractSpokenProtocols(input: String): Set<String> {
            val words = input.lowercase(Locale.ROOT)
                .split(NON_ALPHANUMERIC_REGEX)
                .filter { it.isNotEmpty() }
            val protocols = HashSet<String>()
            for (i in words.indices) {
                BeeperContentProviderClient.normalizeProtocol(words[i])?.let { protocols.add(it) }
                if (i + 1 < words.size) {
                    BeeperContentProviderClient.normalizeProtocol(words[i] + words[i + 1])
                        ?.let { protocols.add(it) }
                }
            }
            return protocols
        }

        private fun cleanForMatching(s: String): String {
            return WORD_DELIMITERS_REGEX.replace(
                nfkdNormalizeWord(s.lowercase(Locale.getDefault())),
                "",
            )
        }

        private fun splitCleanedWords(s: String): List<String> {
            return nfkdNormalizeWord(s.lowercase(Locale.getDefault()))
                .split(WORD_DELIMITERS_REGEX)
                .filter { it.isNotEmpty() }
        }
    }
}
