package org.stypox.dicio.skills.beeper

import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.SkillInfo
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.standard.StandardRecognizerData
import org.dicio.skill.standard.StandardRecognizerSkill
import org.stypox.dicio.sentences.Sentences
import org.stypox.dicio.sentences.Sentences.Beeper

/**
 * Main entry-point skill for controlling Beeper via voice commands.
 *
 * Handles recognized sentence types defined in `sentences/en/beeper.yml`:
 * - [Beeper.ReadUnread]: lists and reads all unread messages (optionally filtered by network).
 * - [Beeper.ReadFrom]: reads unread or recent messages from a specific contact/chat by name.
 * - [Beeper.Send]: sends a text message after optional chat disambiguation, message dictation,
 *   and explicit Yes/No confirmation.
 */
class BeeperSkill(
    correspondingSkillInfo: SkillInfo,
    data: StandardRecognizerData<Beeper>,
    private val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
    private val repository: BeeperRepository,
) : StandardRecognizerSkill<Beeper>(correspondingSkillInfo, data) {

    override suspend fun generateOutput(ctx: SkillContext, inputData: Beeper): SkillOutput {
        return when (inputData) {
            is Beeper.ReadUnread -> handleReadUnread(inputData.protocol)
            is Beeper.ReadFrom -> handleReadFrom(inputData.who)
            is Beeper.Send -> handleSend(inputData.who, inputData.message)
        }
    }

    /**
     * Fetches all unread chats (optionally filtered by [rawProtocol]) and then loads the unread
     * messages for each chat so every unread message can be read aloud, not just the chat preview.
     */
    private suspend fun handleReadUnread(rawProtocol: String?): SkillOutput {
        val protocol = BeeperContentProviderClient.normalizeProtocol(rawProtocol)
        val protocolDisplay = BeeperContentProviderClient.formatProtocolDisplayName(protocol)
        return repository.getUnreadChats(protocol).mapResult { unreadChats ->
            val chatsWithMessages = unreadChats.map { chat ->
                val fetchLimit = BeeperContentProviderClient.computeUnreadFetchLimit(chat.unreadCount)
                val primary = repository.getMessages(
                    roomId = chat.roomId,
                    openAtUnread = true,
                    limit = fetchLimit,
                )
                // Some chats (e.g. manually marked unread without a last_read marker) can return
                // an empty window for openAtUnread=true; fall back to fetching the latest messages.
                val messagesResult = if (primary is BeeperResult.Success && primary.data.isEmpty()) {
                    repository.getMessages(
                        roomId = chat.roomId,
                        openAtUnread = false,
                        limit = chat.unreadCount.coerceAtLeast(1),
                    )
                } else {
                    primary
                }
                val unreadMessages = when (messagesResult) {
                    is BeeperResult.Success -> BeeperContentProviderClient.extractUnreadMessages(
                        messages = messagesResult.data,
                        unreadCount = chat.unreadCount,
                    )
                    else -> emptyList()
                }
                UnreadChatWithMessages(chat = chat, messages = unreadMessages)
            }

            BeeperOutput.UnreadChats(
                chats = chatsWithMessages,
                protocolDisplayName = protocolDisplay,
            )
        }
    }

    /**
     * Resolves a target chat by name and either reads its messages immediately (when unambiguous)
     * or prompts the user to disambiguate via [BeeperOutput.ChooseChat].
     */
    private suspend fun handleReadFrom(rawWho: String?): SkillOutput {
        return resolveChat(rawWho = rawWho, allowCancel = false) { chat ->
            loadMessagesOutput(chat)
        }
    }

    /**
     * Resolves the recipient chat and starts the multi-turn send flow:
     * optional chat disambiguation -> optional message dictation -> mandatory Yes/No confirmation.
     */
    private suspend fun handleSend(
        rawWho: String?,
        rawMessage: String?,
    ): SkillOutput {
        val message = rawMessage?.trim()?.ifEmpty { null }
        return resolveChat(rawWho = rawWho, allowCancel = true) { chat ->
            buildSendFollowUp(chat, message)
        }
    }

    /**
     * Resolves a spoken recipient/chat name to either a single unambiguous [BeeperChat] (invoking
     * [onResolved]) or a [BeeperOutput.ChooseChat] disambiguation prompt.
     */
    private suspend fun resolveChat(
        rawWho: String?,
        allowCancel: Boolean,
        onResolved: suspend (BeeperChat) -> SkillOutput,
    ): SkillOutput {
        val who = rawWho?.trim().orEmpty()
        if (who.isEmpty()) {
            return BeeperOutput.ChatNotFound(null)
        }
        return repository.findMatchingChats(who).mapResult { ranked ->
            if (ranked.isEmpty()) {
                return@mapResult BeeperOutput.ChatNotFound(who)
            }
            val unambiguous = BeeperContentProviderClient.selectUnambiguousChat(ranked)
            if (unambiguous != null) {
                return@mapResult onResolved(unambiguous)
            }
            val candidates = ranked.take(MAX_CHAT_CHOICES).map { it.chat }
            BeeperOutput.ChooseChat(
                chats = candidates,
                onChatSelected = onResolved,
                yesNoData = if (allowCancel) yesNoData else null,
                onCancel = if (allowCancel) {
                    {
                        BeeperOutput.SendResult(
                            chat = null,
                            status = BeeperOutput.SendStatus.CANCELLED,
                        )
                    }
                } else {
                    null
                },
            )
        }
    }

    /**
     * Loads messages for a single chat in chronological order. If the chat has unread messages,
     * opens at the unread marker to read all unread items; otherwise reads the most recent ones.
     */
    private suspend fun loadMessagesOutput(chat: BeeperChat): SkillOutput {
        val hasUnread = chat.unreadCount > 0
        val fetchLimit = if (hasUnread) {
            BeeperContentProviderClient.computeUnreadFetchLimit(chat.unreadCount)
        } else {
            BeeperRepository.DEFAULT_MESSAGES_LIMIT
        }
        return repository.getMessages(
            roomId = chat.roomId,
            openAtUnread = hasUnread,
            limit = fetchLimit,
        ).mapResult { data ->
            val messages = if (hasUnread) {
                BeeperContentProviderClient.extractUnreadMessages(
                    messages = data,
                    unreadCount = chat.unreadCount,
                )
            } else {
                data.filter { !it.isDeleted }.sortedBy { it.timestamp }
            }
            BeeperOutput.ChatMessages(
                chat = chat,
                messages = messages,
            )
        }
    }

    /**
     * Advances the send flow once a chat is chosen: asks for a message body if none was spoken,
     * or proceeds straight to Yes/No confirmation.
     */
    private fun buildSendFollowUp(chat: BeeperChat, message: String?): SkillOutput {
        return if (message == null) {
            BeeperOutput.AskMessage(
                chat = chat,
                yesNoData = yesNoData,
                repository = repository,
            )
        } else {
            BeeperOutput.ConfirmSend(
                chat = chat,
                message = message,
                yesNoData = yesNoData,
                repository = repository,
            )
        }
    }

    private inline fun <T> BeeperResult<T>.mapResult(onSuccess: (T) -> SkillOutput): SkillOutput {
        return when (this) {
            is BeeperResult.Success -> onSuccess(data)
            is BeeperResult.ProviderUnavailable -> BeeperOutput.Unavailable
            is BeeperResult.PermissionDenied -> BeeperOutput.PermissionDenied
            is BeeperResult.Error -> BeeperOutput.Error(message)
        }
    }

    companion object {
        private const val MAX_CHAT_CHOICES = 5
    }
}
