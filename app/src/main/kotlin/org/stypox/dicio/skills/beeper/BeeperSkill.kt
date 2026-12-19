package org.stypox.dicio.skills.beeper

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.AlwaysWorstScore
import org.dicio.skill.skill.Score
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
 * - [Beeper.Read]: reads unread messages across chats (optionally filtered by network) when no
 *   contact is specified, or reads unread/recent messages from a specific contact/chat when `who`
 *   is provided.
 * - [Beeper.Send]: sends a text message after optional chat disambiguation, message dictation,
 *   and explicit Yes/No confirmation.
 * - [Beeper.Cancel]: used during follow-up disambiguation ([BeeperOutput.ChooseChat]) to cancel
 *   an ongoing send action; ignored at top level in [score].
 *
 * [ioDispatcher] is injectable so unit tests can run deterministically on an unconfined dispatcher.
 */
class BeeperSkill(
    correspondingSkillInfo: SkillInfo,
    private val data: StandardRecognizerData<Beeper>,
    private val yesNoData: StandardRecognizerData<Sentences.UtilYesNo>,
    private val repository: BeeperRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : StandardRecognizerSkill<Beeper>(correspondingSkillInfo, data) {

    override fun score(ctx: SkillContext, input: String): Pair<Score, Beeper> {
        val (score, result) = super.score(ctx, input)
        if (result is Beeper.Cancel) {
            // Cancel sentences only apply during active sub-interactions (e.g. ChooseChat),
            // never as a top-level entry point.
            return Pair(AlwaysWorstScore, result)
        }
        return Pair(score, result)
    }

    override suspend fun generateOutput(ctx: SkillContext, inputData: Beeper): SkillOutput {
        return when (inputData) {
            is Beeper.Read -> handleRead(inputData.who, inputData.protocol)
            is Beeper.Send -> handleSend(inputData.who, inputData.message, inputData.protocol)
            is Beeper.Cancel -> BeeperOutput.SendResult(
                chat = null,
                status = BeeperOutput.SendStatus.CANCELLED,
            )
        }
    }

    /**
     * Dispatches a read request: reads messages from a specific contact/chat when [rawWho] is
     * provided, otherwise lists and reads all unread chats (optionally filtered by [rawProtocol]).
     */
    private suspend fun handleRead(rawWho: String?, rawProtocol: String?): SkillOutput {
        val who = rawWho?.trim()?.ifEmpty { null }
        return if (who != null) {
            handleReadFrom(who, rawProtocol)
        } else {
            handleReadUnread(rawProtocol)
        }
    }

    /**
     * Fetches all unread chats (optionally filtered by [rawProtocol]) and then loads the unread
     * messages for each chat so every unread message can be read aloud, not just the chat preview.
     */
    private suspend fun handleReadUnread(rawProtocol: String?): SkillOutput {
        val protocol = BeeperContentProviderClient.normalizeProtocol(rawProtocol)
        val protocolDisplay = BeeperContentProviderClient.formatProtocolDisplayName(protocol)
        val unreadChats = when (val result = withContext(ioDispatcher) { repository.getUnreadChats(protocol) }) {
            is BeeperResult.Success -> result.data
            is BeeperResult.ProviderUnavailable -> return BeeperOutput.Unavailable
            is BeeperResult.PermissionDenied -> return BeeperOutput.PermissionDenied
            is BeeperResult.Error -> return BeeperOutput.Error(result.message)
        }

        val chatsWithMessages = unreadChats.map { chat ->
            val fetchLimit = BeeperContentProviderClient.computeUnreadFetchLimit(chat.unreadCount)
            val messagesResult = withContext(ioDispatcher) {
                val primary = repository.getMessages(
                    roomId = chat.roomId,
                    openAtUnread = true,
                    limit = fetchLimit,
                )
                // Some chats (e.g. manually marked unread without a last_read marker) can return
                // an empty window for openAtUnread=true; fall back to fetching the latest messages.
                if (primary is BeeperResult.Success && primary.data.isEmpty()) {
                    repository.getMessages(
                        roomId = chat.roomId,
                        openAtUnread = false,
                        limit = chat.unreadCount.coerceAtLeast(1),
                    )
                } else {
                    primary
                }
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

        return BeeperOutput.UnreadChats(
            chats = chatsWithMessages,
            protocolDisplayName = protocolDisplay,
        )
    }

    /**
     * Resolves a target chat by name/protocol and either reads its messages immediately (when
     * unambiguous) or prompts the user to disambiguate via [BeeperOutput.ChooseChat].
     */
    private suspend fun handleReadFrom(who: String, rawProtocol: String?): SkillOutput {
        val protocol = BeeperContentProviderClient.normalizeProtocol(rawProtocol)
        val ranked = when (val result = withContext(ioDispatcher) {
            repository.findMatchingChats(who, protocol)
        }) {
            is BeeperResult.Success -> result.data
            is BeeperResult.ProviderUnavailable -> return BeeperOutput.Unavailable
            is BeeperResult.PermissionDenied -> return BeeperOutput.PermissionDenied
            is BeeperResult.Error -> return BeeperOutput.Error(result.message)
        }

        if (ranked.isEmpty()) {
            return BeeperOutput.ChatNotFound(who)
        }

        val unambiguous = BeeperContentProviderClient.selectUnambiguousChat(ranked)
        if (unambiguous != null) {
            return loadMessagesOutput(unambiguous)
        }

        val candidates = ranked.take(MAX_CHAT_CHOICES).map { it.chat }
        return BeeperOutput.ChooseChat(
            chats = candidates,
            onChatSelected = { _, selectedChat -> loadMessagesOutput(selectedChat) },
        )
    }

    /**
     * Resolves the recipient chat and starts the multi-turn send flow:
     * optional chat disambiguation -> optional message dictation -> mandatory Yes/No confirmation.
     */
    private suspend fun handleSend(
        rawWho: String?,
        rawMessage: String?,
        rawProtocol: String?,
    ): SkillOutput {
        val who = rawWho?.trim().orEmpty()
        if (who.isEmpty()) {
            return BeeperOutput.ChatNotFound(null)
        }
        val message = rawMessage?.trim()?.ifEmpty { null }
        val protocol = BeeperContentProviderClient.normalizeProtocol(rawProtocol)
        val ranked = when (val result = withContext(ioDispatcher) {
            repository.findMatchingChats(who, protocol)
        }) {
            is BeeperResult.Success -> result.data
            is BeeperResult.ProviderUnavailable -> return BeeperOutput.Unavailable
            is BeeperResult.PermissionDenied -> return BeeperOutput.PermissionDenied
            is BeeperResult.Error -> return BeeperOutput.Error(result.message)
        }

        if (ranked.isEmpty()) {
            return BeeperOutput.ChatNotFound(who)
        }

        val unambiguous = BeeperContentProviderClient.selectUnambiguousChat(ranked)
        if (unambiguous != null) {
            return buildSendFollowUp(unambiguous, message)
        }

        val candidates = ranked.take(MAX_CHAT_CHOICES).map { it.chat }
        return BeeperOutput.ChooseChat(
            chats = candidates,
            onChatSelected = { _, selectedChat -> buildSendFollowUp(selectedChat, message) },
            beeperData = data,
            yesNoData = yesNoData,
            onCancel = {
                BeeperOutput.SendResult(
                    chat = null,
                    status = BeeperOutput.SendStatus.CANCELLED,
                )
            },
        )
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
        val result = withContext(ioDispatcher) {
            repository.getMessages(
                roomId = chat.roomId,
                openAtUnread = hasUnread,
                limit = fetchLimit,
            )
        }
        return when (result) {
            is BeeperResult.Success -> {
                val messages = if (hasUnread) {
                    BeeperContentProviderClient.extractUnreadMessages(
                        messages = result.data,
                        unreadCount = chat.unreadCount,
                    ).ifEmpty {
                        result.data.filter { !it.isDeleted }.sortedBy { it.timestamp }
                    }
                } else {
                    result.data.filter { !it.isDeleted }.sortedBy { it.timestamp }
                }
                BeeperOutput.ChatMessages(
                    chat = chat,
                    messages = messages,
                )
            }
            is BeeperResult.ProviderUnavailable -> BeeperOutput.Unavailable
            is BeeperResult.PermissionDenied -> BeeperOutput.PermissionDenied
            is BeeperResult.Error -> BeeperOutput.Error(result.message)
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
                ioDispatcher = ioDispatcher,
            )
        } else {
            BeeperOutput.ConfirmSend(
                chat = chat,
                message = message,
                yesNoData = yesNoData,
                repository = repository,
                ioDispatcher = ioDispatcher,
            )
        }
    }

    companion object {
        private const val MAX_CHAT_CHOICES = 5
    }
}
