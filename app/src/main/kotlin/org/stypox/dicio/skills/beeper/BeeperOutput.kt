package org.stypox.dicio.skills.beeper

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.AlwaysWorstScore
import org.dicio.skill.skill.InteractionPlan
import org.dicio.skill.skill.Score
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.skill.Specificity
import org.dicio.skill.standard.StandardRecognizerData
import org.stypox.dicio.R
import org.stypox.dicio.io.graphical.Body
import org.stypox.dicio.io.graphical.Headline
import org.stypox.dicio.io.graphical.HeadlineSpeechSkillOutput
import org.stypox.dicio.sentences.Sentences
import org.stypox.dicio.util.RecognizeYesNoSkill
import org.stypox.dicio.util.StringUtils
import org.stypox.dicio.util.getString

/**
 * Bundles an unread [BeeperChat] with the chronological list of unread [BeeperMessage]s fetched
 * for it. If [messages] is empty (e.g. a fetch failed), output rendering falls back to
 * [BeeperChat.messagePreview].
 */
data class UnreadChatWithMessages(
    val chat: BeeperChat,
    val messages: List<BeeperMessage>,
)

/**
 * Output states produced by [BeeperSkill] and its follow-up sub-skills.
 *
 * Each variant defines its spoken TTS response ([getSpeechOutput]), its Compose UI
 * ([GraphicalOutput]), and—for multi-turn flows ([ChooseChat], [AskMessage], [ConfirmSend])—an
 * [InteractionPlan] that registers the next follow-up skill(s) and reopens the microphone.
 */
sealed interface BeeperOutput : SkillOutput {

    data object Unavailable : BeeperOutput, HeadlineSpeechSkillOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(R.string.skill_beeper_unavailable)
    }

    data object PermissionDenied : BeeperOutput, HeadlineSpeechSkillOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(R.string.skill_beeper_permission_denied)
    }

    data class Error(val detail: String? = null) : BeeperOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(R.string.skill_beeper_error)

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            Column {
                Headline(text = getSpeechOutput(ctx))
                if (!detail.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Body(text = detail)
                }
            }
        }
    }

    data class ChatNotFound(val query: String?) : BeeperOutput, HeadlineSpeechSkillOutput {
        override fun getSpeechOutput(ctx: SkillContext): String = if (query.isNullOrBlank()) {
            ctx.getString(R.string.skill_beeper_chat_not_found_empty)
        } else {
            ctx.getString(R.string.skill_beeper_chat_not_found, query)
        }
    }

    /**
     * Displays and reads aloud all unread messages across unread chats.
     *
     * For 1:1 chats, incoming messages omit repeating the sender's name before each message because
     * the chat header already announces who the messages are from; group chats and outgoing
     * messages always announce the sender. Falls back to [BeeperChat.messagePreview] when per-chat
     * messages could not be retrieved.
     */
    data class UnreadChats(
        val chats: List<UnreadChatWithMessages>,
        val protocolDisplayName: String? = null,
    ) : BeeperOutput {
        override fun getSpeechOutput(ctx: SkillContext): String {
            if (chats.isEmpty()) {
                return if (protocolDisplayName != null) {
                    ctx.getString(R.string.skill_beeper_no_unread_protocol, protocolDisplayName)
                } else {
                    ctx.getString(R.string.skill_beeper_no_unread)
                }
            }

            val totalUnreadMessages = chats.sumOf { entry ->
                if (entry.messages.isNotEmpty()) {
                    entry.messages.size
                } else {
                    entry.chat.unreadCount.coerceAtLeast(1)
                }
            }

            val header = when {
                chats.size > 1 -> ctx.getString(
                    R.string.skill_beeper_unread_messages_in_chats_speech,
                    totalUnreadMessages,
                    chats.size,
                )
                totalUnreadMessages == 1 -> ctx.getString(R.string.skill_beeper_unread_messages_speech_one)
                else -> ctx.getString(R.string.skill_beeper_unread_messages_speech_many, totalUnreadMessages)
            }

            val spokenChats = chats.joinToString(" ") { entry ->
                val chat = entry.chat
                val title = chat.title.ifBlank { chat.roomId }
                val protocol = BeeperContentProviderClient.formatProtocolDisplayName(chat.protocol)

                if (entry.messages.isNotEmpty()) {
                    val chatHeader = when {
                        chat.oneToOne && protocol != null -> ctx.getString(
                            R.string.skill_beeper_unread_chat_header_speech,
                            title,
                            protocol,
                        )
                        chat.oneToOne -> ctx.getString(
                            R.string.skill_beeper_unread_chat_header_speech_no_protocol,
                            title,
                        )
                        protocol != null -> ctx.getString(
                            R.string.skill_beeper_unread_group_header_speech,
                            title,
                            protocol,
                        )
                        else -> ctx.getString(
                            R.string.skill_beeper_unread_group_header_speech_no_protocol,
                            title,
                        )
                    }

                    val spokenMessages = entry.messages.joinToString(" ") { msg ->
                        val body = ensureSentenceEnding(formatMessageText(ctx, msg))
                        if (chat.oneToOne && !msg.isSentByMe) {
                            body
                        } else {
                            val sender = resolveSenderName(ctx, msg, title)
                            ctx.getString(R.string.skill_beeper_message_speech, sender, body)
                        }
                    }
                    "$chatHeader $spokenMessages"
                } else {
                    when {
                        chat.messagePreview.isBlank() -> ctx.getString(
                            R.string.skill_beeper_unread_chat_speech_no_preview,
                            chat.unreadCount.coerceAtLeast(1),
                            title,
                        )
                        protocol != null -> ctx.getString(
                            R.string.skill_beeper_unread_chat_speech,
                            title,
                            protocol,
                            ensureSentenceEnding(chat.messagePreview),
                        )
                        else -> ctx.getString(
                            R.string.skill_beeper_unread_chat_speech_no_protocol,
                            title,
                            ensureSentenceEnding(chat.messagePreview),
                        )
                    }
                }
            }
            return "$header $spokenChats"
        }

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            if (chats.isEmpty()) {
                Headline(text = getSpeechOutput(ctx))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (entry in chats) {
                        UnreadChatBox(ctx = ctx, entry = entry)
                    }
                }
            }
        }
    }

    /** Displays and reads aloud unread or recent messages from a single chat. */
    data class ChatMessages(
        val chat: BeeperChat,
        val messages: List<BeeperMessage>,
    ) : BeeperOutput {
        override fun getSpeechOutput(ctx: SkillContext): String {
            val chatTitle = chat.title.ifBlank { chat.roomId }
            if (messages.isEmpty()) {
                return ctx.getString(R.string.skill_beeper_no_messages, chatTitle)
            }

            return messages.joinToString(" ") { msg ->
                val sender = resolveSenderName(ctx, msg, chatTitle)
                val body = ensureSentenceEnding(formatMessageText(ctx, msg))
                ctx.getString(R.string.skill_beeper_message_speech, sender, body)
            }
        }

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            val chatTitle = chat.title.ifBlank { chat.roomId }
            if (messages.isEmpty()) {
                Headline(text = getSpeechOutput(ctx))
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val protocol = BeeperContentProviderClient.formatProtocolDisplayName(chat.protocol)
                    Text(
                        text = buildAnnotatedString {
                            withStyle(style = SpanStyle(fontWeight = FontWeight.Bold)) {
                                append(stringResource(R.string.skill_beeper_messages_header, chatTitle))
                            }
                            if (protocol != null) {
                                append(StringUtils.DEFAULT_SEPARATOR)
                                withStyle(style = SpanStyle(fontStyle = FontStyle.Italic)) {
                                    append(protocol)
                                }
                            }
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    for (msg in messages) {
                        MessageBox(ctx = ctx, chatTitle = chatTitle, message = msg)
                    }
                }
            }
        }
    }

    /**
     * Prompts the user to disambiguate between multiple matching chats (for example, the same
     * contact on WhatsApp and Signal).
     *
     * Registers [BeeperChatChooserName] (`LOW` specificity), [BeeperChatChooserIndex] (`HIGH`
     * specificity, when a number parser is available), and—when [onCancel] is provided—an inline
     * cancel sub-skill (`HIGH` specificity) recognizing [Sentences.Beeper.Cancel] and
     * [Sentences.UtilYesNo.No] so the user can choose by network/name ("Signal"), by position
     * ("the second one"), or cancel the flow ("cancel", "no").
     */
    class ChooseChat(
        val chats: List<BeeperChat>,
        private val onChatSelected: suspend (SkillContext, BeeperChat) -> SkillOutput,
        private val beeperData: StandardRecognizerData<Sentences.Beeper>? = null,
        private val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>? = null,
        private val onCancel: (suspend (SkillContext) -> SkillOutput)? = null,
    ) : BeeperOutput {
        override fun getSpeechOutput(ctx: SkillContext): String =
            ctx.getString(R.string.skill_beeper_choose_chat, chats.size)

        override fun getInteractionPlan(ctx: SkillContext): InteractionPlan {
            val nextSkills = mutableListOf<Skill<*>>(
                BeeperChatChooserName(chats, onChatSelected),
            )
            if (ctx.parserFormatter != null) {
                nextSkills.add(BeeperChatChooserIndex(chats, onChatSelected))
            }
            if (onCancel != null && (beeperData != null || yesNoData != null)) {
                nextSkills.add(
                    object : Skill<Unit>(BeeperInfo, Specificity.HIGH) {
                        override fun score(ctx: SkillContext, input: String): Pair<Score, Unit> {
                            val cancelScore: Score = beeperData?.score(ctx, input)
                                ?.let { (score, result) ->
                                    if (result is Sentences.Beeper.Cancel) score else AlwaysWorstScore
                                } ?: AlwaysWorstScore
                            val noScore: Score = yesNoData?.score(ctx, input)
                                ?.let { (score, result) ->
                                    if (result is Sentences.UtilYesNo.No) score else AlwaysWorstScore
                                } ?: AlwaysWorstScore

                            val bestScore = if (cancelScore.isBetterThan(noScore)) cancelScore else noScore
                            return Pair(bestScore, Unit)
                        }

                        override suspend fun generateOutput(
                            ctx: SkillContext,
                            inputData: Unit,
                        ): SkillOutput {
                            return onCancel(ctx)
                        }
                    }
                )
            }
            return InteractionPlan.ReplaceSubInteraction(
                reopenMicrophone = true,
                nextSkills = nextSkills,
            )
        }

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                chats.forEachIndexed { index, chat ->
                    val protocol = BeeperContentProviderClient.formatProtocolDisplayName(chat.protocol)
                    Text(
                        text = buildAnnotatedString {
                            withStyle(style = SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("${index + 1}. ${chat.title.ifBlank { chat.roomId }}")
                            }
                            if (protocol != null) {
                                append(StringUtils.DEFAULT_SEPARATOR)
                                withStyle(style = SpanStyle(fontStyle = FontStyle.Italic)) {
                                    append(protocol)
                                }
                            }
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (chat.messagePreview.isNotBlank()) {
                        Text(
                            text = chat.messagePreview,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 16.dp),
                        )
                    }
                }
            }
        }
    }

    /**
     * Prompts the user to dictate the message body, reopening the microphone for
     * [BeeperMessageInputSkill].
     */
    class AskMessage(
        val chat: BeeperChat,
        private val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
        private val repository: BeeperRepository,
        private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : BeeperOutput, HeadlineSpeechSkillOutput {
        override fun getSpeechOutput(ctx: SkillContext): String {
            val title = chat.title.ifBlank { chat.roomId }
            val protocol = BeeperContentProviderClient.formatProtocolDisplayName(chat.protocol)
            return if (protocol != null) {
                ctx.getString(R.string.skill_beeper_ask_message_protocol, title, protocol)
            } else {
                ctx.getString(R.string.skill_beeper_ask_message, title)
            }
        }

        override fun getInteractionPlan(ctx: SkillContext): InteractionPlan {
            return InteractionPlan.ReplaceSubInteraction(
                reopenMicrophone = true,
                nextSkills = listOf(BeeperMessageInputSkill(chat, yesNoData, repository, ioDispatcher)),
            )
        }
    }

    /**
     * Reads back the recipient, network, and message text, then uses [RecognizeYesNoSkill] to
     * require explicit confirmation before calling [BeeperRepository.sendMessage].
     */
    class ConfirmSend(
        val chat: BeeperChat,
        val message: String,
        private val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
        private val repository: BeeperRepository,
        private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : BeeperOutput {
        override fun getSpeechOutput(ctx: SkillContext): String {
            val title = chat.title.ifBlank { chat.roomId }
            val protocol = BeeperContentProviderClient.formatProtocolDisplayName(chat.protocol)
            return if (protocol != null) {
                ctx.getString(R.string.skill_beeper_confirm_send_protocol, message, title, protocol)
            } else {
                ctx.getString(R.string.skill_beeper_confirm_send, message, title)
            }
        }

        override fun getInteractionPlan(ctx: SkillContext): InteractionPlan {
            val confirmYesNoSkill = object : RecognizeYesNoSkill(BeeperInfo, yesNoData) {
                override suspend fun generateOutput(
                    ctx: SkillContext,
                    inputData: Boolean,
                ): SkillOutput {
                    if (!inputData) {
                        return SendResult(chat, SendStatus.CANCELLED)
                    }
                    return when (val sendResult = withContext(ioDispatcher) {
                        repository.sendMessage(chat.roomId, message)
                    }) {
                        is BeeperResult.Success -> SendResult(chat, SendStatus.SENT)
                        is BeeperResult.ProviderUnavailable -> Unavailable
                        is BeeperResult.PermissionDenied -> PermissionDenied
                        is BeeperResult.Error -> SendResult(chat, SendStatus.FAILED, sendResult.message)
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
                val protocol = BeeperContentProviderClient.formatProtocolDisplayName(chat.protocol)
                if (protocol != null) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Body(text = "${chat.title.ifBlank { chat.roomId }}${StringUtils.DEFAULT_SEPARATOR}$protocol")
                }
            }
        }
    }

    enum class SendStatus {
        SENT,
        FAILED,
        CANCELLED,
    }

    data class SendResult(
        val chat: BeeperChat?,
        val status: SendStatus,
        val detail: String? = null,
    ) : BeeperOutput {
        override fun getSpeechOutput(ctx: SkillContext): String {
            val title = chat?.title?.ifBlank { chat.roomId }.orEmpty()
            return when (status) {
                SendStatus.SENT -> ctx.getString(R.string.skill_beeper_sent, title)
                SendStatus.FAILED -> ctx.getString(R.string.skill_beeper_send_failed, title)
                SendStatus.CANCELLED -> ctx.getString(R.string.skill_beeper_send_cancelled)
            }
        }

        @Composable
        override fun GraphicalOutput(ctx: SkillContext) {
            Column {
                Headline(text = getSpeechOutput(ctx))
                if (status == SendStatus.FAILED && !detail.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Body(text = detail)
                }
            }
        }
    }
}

/** Ensures a spoken message ends with terminal punctuation so TTS pauses cleanly between items. */
private fun ensureSentenceEnding(text: String): String {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return trimmed
    return if (trimmed.last() in charArrayOf('.', '!', '?')) trimmed else "$trimmed."
}

/** Resolves a human-readable sender label ("You", sender display name, or the chat title). */
private fun resolveSenderName(
    ctx: SkillContext,
    message: BeeperMessage,
    fallbackChatTitle: String,
): String {
    return when {
        message.isSentByMe -> ctx.getString(R.string.skill_beeper_message_from_you)
        !message.displayName.isNullOrBlank() -> message.displayName
        else -> fallbackChatTitle
    }
}

/** Returns the message text, or a localized placeholder (e.g. "image message") for non-text items. */
private fun formatMessageText(ctx: SkillContext, message: BeeperMessage): String {
    if (!message.textContent.isNullOrBlank()) {
        return message.textContent.trim()
    }
    val typeLabel = message.type?.trim()?.lowercase()?.ifEmpty { null }
        ?: ctx.getString(R.string.skill_beeper_attachment_fallback)
    return ctx.getString(R.string.skill_beeper_non_text_message, typeLabel)
}

@Composable
private fun UnreadChatBox(
    ctx: SkillContext,
    entry: UnreadChatWithMessages,
) {
    val chat = entry.chat
    val chatTitle = chat.title.ifBlank { chat.roomId }
    val protocol = BeeperContentProviderClient.formatProtocolDisplayName(chat.protocol)
    val badgeCount = if (entry.messages.isNotEmpty()) entry.messages.size else chat.unreadCount
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = buildAnnotatedString {
                withStyle(style = SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(chatTitle)
                }
                if (protocol != null) {
                    append(StringUtils.DEFAULT_SEPARATOR)
                    withStyle(style = SpanStyle(fontStyle = FontStyle.Italic)) {
                        append(protocol)
                    }
                }
                if (badgeCount > 0) {
                    append(StringUtils.DEFAULT_SEPARATOR)
                    append(stringResource(R.string.skill_beeper_unread_chat_badge, badgeCount))
                }
            },
            style = MaterialTheme.typography.titleMedium,
        )
        if (entry.messages.isNotEmpty()) {
            for (msg in entry.messages) {
                if (chat.oneToOne && !msg.isSentByMe) {
                    Text(
                        text = formatMessageText(ctx, msg),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                } else {
                    MessageBox(ctx = ctx, chatTitle = chatTitle, message = msg)
                }
            }
        } else if (chat.messagePreview.isNotBlank()) {
            Text(
                text = chat.messagePreview,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

@Composable
private fun MessageBox(
    ctx: SkillContext,
    chatTitle: String,
    message: BeeperMessage,
) {
    val sender = resolveSenderName(ctx, message, chatTitle)
    val body = formatMessageText(ctx, message)
    Column {
        Text(
            text = sender,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 8.dp, top = 2.dp),
        )
    }
}
