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
import org.stypox.dicio.util.StringUtils

/**
 * Threshold for [StringUtils.contactStringDistance] (lower is better), matching the threshold used
 * by `ContactChooserName` in the Telephone skill.
 */
private const val NAME_MATCH_DISTANCE_THRESHOLD = -7

/**
 * Minimum score advantage required for a single notification to be considered an unambiguous winner
 * over the runner-up when matching a direct reply target (for example, *"Reply to Alice"* vs.
 * *"Reply to WhatsApp"* when multiple WhatsApp messages are active).
 */
private const val UNAMBIGUOUS_MATCH_MARGIN = 3

/**
 * Matches [notifications] against a user-provided sender or app [query], returning matching
 * notifications paired with their match score (lower is better), sorted best-first.
 *
 * Checks `title`, `appName`, and `"$appName $title"` so the user can identify a notification by
 * sender name (e.g. *"Alice"*), app name (e.g. *"WhatsApp"*), or both. Short exact names (such as
 * *"Mom"* or *"Bob"*) are accepted via [StringUtils.levenshteinDistance] even when their length
 * prevents reaching [NAME_MATCH_DISTANCE_THRESHOLD].
 */
internal fun rankMatchingNotifications(
    notifications: List<Notification>,
    query: String,
): List<Pair<Notification, Int>> {
    val trimmedQuery = query.trim()
    if (trimmedQuery.isEmpty()) {
        return emptyList()
    }

    return notifications.mapNotNull { notification ->
        val candidates = listOf(
            notification.title,
            notification.appName,
            "${notification.appName} ${notification.title}",
        ).filter { it.isNotBlank() }

        val isExactMatch = candidates.any { candidate ->
            StringUtils.levenshteinDistance(trimmedQuery, candidate) == 0
        }
        val bestDistance = candidates.minOfOrNull { candidate ->
            StringUtils.contactStringDistance(trimmedQuery, candidate)
        } ?: return@mapNotNull null

        // Give exact matches a strong bonus so short exact names like "Bob" or "Mom" match
        // reliably and beat partial substring matches on longer names.
        when {
            isExactMatch -> Pair(notification, bestDistance - 10)
            bestDistance < NAME_MATCH_DISTANCE_THRESHOLD -> Pair(notification, bestDistance)
            else -> null
        }
    }.sortedBy { (_, score) -> score }
}

/**
 * Resolves [query] to either a single unambiguous notification or a list of plausible candidates
 * when multiple notifications match equally well (e.g. several active WhatsApp chats).
 */
internal fun filterNotificationsForDirectReply(
    notifications: List<Notification>,
    query: String,
): List<Notification> {
    val ranked = rankMatchingNotifications(notifications, query)
    if (ranked.size <= 1) {
        return ranked.map { it.first }
    }

    // If the top result is clearly closer than the runner-up, select it directly without asking
    // the user to disambiguate.
    val bestScore = ranked[0].second
    val secondScore = ranked[1].second
    return if (secondScore - bestScore >= UNAMBIGUOUS_MATCH_MARGIN) {
        listOf(ranked[0].first)
    } else {
        ranked.map { it.first }
    }
}

/**
 * Sub-interaction skill that lets the user pick a replyable notification by speaking the sender
 * title or app name (for example *"Alice"* or *"WhatsApp"*).
 *
 * Uses [Specificity.LOW] so high-specificity skills such as [NotificationChooserIndex] and
 * yes/no confirmation are evaluated first.
 *
 * @property notifications Replyable notifications currently presented to the user.
 * @property prefilledMessage Optional reply text already captured earlier in the conversation.
 * @property yesNoData Recognizer data used for the final confirmation prompt.
 */
class NotificationChooserName internal constructor(
    private val notifications: List<Notification>,
    private val prefilledMessage: String?,
    private val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
) : Skill<Notification?>(NotifyInfo, Specificity.LOW) {

    override fun score(
        ctx: SkillContext,
        input: String,
    ): Pair<Score, Notification?> {
        val bestNotification = rankMatchingNotifications(notifications, input)
            .firstOrNull()
            ?.first

        return Pair(
            if (bestNotification == null) AlwaysWorstScore else AlwaysBestScore,
            bestNotification,
        )
    }

    override suspend fun generateOutput(ctx: SkillContext, inputData: Notification?): SkillOutput {
        val selected = inputData ?: return NotifyOutput.ReplyCanceled

        return if (!prefilledMessage.isNullOrBlank()) {
            NotifyOutput.ConfirmReply(selected, prefilledMessage.trim(), yesNoData)
        } else {
            NotifyOutput.AskReplyMessage(selected, yesNoData)
        }
    }
}
