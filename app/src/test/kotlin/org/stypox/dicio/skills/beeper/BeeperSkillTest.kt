package org.stypox.dicio.skills.beeper

import android.content.Context
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.dicio.numbers.ParserFormatter
import org.dicio.skill.context.SkillContext
import org.dicio.skill.context.SpeechOutputDevice
import org.dicio.skill.skill.InteractionPlan
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.skill.Specificity
import org.dicio.skill.standard.util.MatchHelper
import org.stypox.dicio.MockSkill
import org.stypox.dicio.eval.SkillRanker
import org.stypox.dicio.mocked
import org.stypox.dicio.sentences.Sentences
import java.util.Locale

private class TestSkillContext(
    input: String,
    override val locale: Locale = Locale.ENGLISH,
    override val sentencesLanguage: String = locale.language,
    override val parserFormatter: ParserFormatter = ParserFormatter(locale),
) : SkillContext {
    override val android: Context get() = mocked()
    override val speechOutputDevice: SpeechOutputDevice get() = mocked()
    override val previousOutput: SkillOutput? = null
    override val standardMatchHelper: MatchHelper = MatchHelper(parserFormatter, input)
}

private class FakeBeeperRepository(
    var unreadChatsResult: BeeperResult<List<BeeperChat>> = BeeperResult.Success(emptyList()),
    var allChats: List<BeeperChat> = emptyList(),
    var allContacts: List<BeeperContact> = emptyList(),
    var findChatsOverride: BeeperResult<List<RankedBeeperChat>>? = null,
    var messagesByRoom: Map<String, BeeperResult<List<BeeperMessage>>> = emptyMap(),
    var sendResult: BeeperResult<Unit> = BeeperResult.Success(Unit),
) : BeeperRepository {

    var lastUnreadProtocol: String? = null
    var lastMessagesOpenAtUnread: Boolean? = null
    val sentMessages = mutableListOf<Pair<String, String>>()

    override suspend fun getUnreadChats(protocol: String?): BeeperResult<List<BeeperChat>> {
        lastUnreadProtocol = protocol
        val result = unreadChatsResult
        if (result is BeeperResult.Success && protocol != null) {
            return BeeperResult.Success(
                result.data.filter { it.protocol.equals(protocol, ignoreCase = true) }
            )
        }
        return result
    }

    override suspend fun findMatchingChats(
        query: String,
    ): BeeperResult<List<RankedBeeperChat>> {
        findChatsOverride?.let { return it }
        return BeeperResult.Success(
            BeeperContentProviderClient.rankMatchingChats(query, allChats, allContacts)
        )
    }

    override suspend fun getMessages(
        roomId: String,
        openAtUnread: Boolean,
        limit: Int,
    ): BeeperResult<List<BeeperMessage>> {
        lastMessagesOpenAtUnread = openAtUnread
        return messagesByRoom[roomId] ?: BeeperResult.Success(emptyList())
    }

    override suspend fun sendMessage(roomId: String, text: String): BeeperResult<Unit> {
        sentMessages.add(roomId to text)
        return sendResult
    }
}

private fun makeChat(
    roomId: String,
    title: String,
    protocol: String? = "whatsapp",
    unreadCount: Int = 0,
    timestamp: Long = 1000L,
) = BeeperChat(
    roomId = roomId,
    title = title,
    messagePreview = "Hey there",
    protocol = protocol,
    unreadCount = unreadCount,
    timestamp = timestamp,
    oneToOne = true,
)

private fun makeSkill(
    repo: FakeBeeperRepository,
    lang: String = "en",
): BeeperSkill {
    return BeeperSkill(
        correspondingSkillInfo = BeeperInfo,
        data = Sentences.Beeper[lang]!!,
        yesNoData = Sentences.UtilYesNo[lang]!!,
        repository = repo,
    )
}

private suspend fun runSkill(
    skill: BeeperSkill,
    input: String,
    locale: Locale = Locale.ENGLISH,
): Pair<Sentences.Beeper, SkillOutput> {
    val ctx = TestSkillContext(input, locale = locale)
    val (score, parsed) = skill.score(ctx, input)
    (score.scoreIn01Range() > 0.85f) shouldBe true
    val output = skill.generateOutput(ctx, parsed)
    return parsed to output
}

private suspend fun <T> runSubSkill(
    skill: Skill<T>,
    input: String,
    locale: Locale = Locale.ENGLISH,
): SkillOutput {
    val ctx = TestSkillContext(input, locale = locale)
    val (score, data) = skill.score(ctx, input)
    (score.scoreIn01Range() > 0.85f) shouldBe true
    return skill.generateOutput(ctx, data)
}

private suspend fun runFromBatch(
    nextSkills: List<Skill<*>>,
    input: String,
    locale: Locale = Locale.ENGLISH,
): SkillOutput? {
    val ranker = SkillRanker(
        defaultSkillBatch = emptyList(),
        fallbackSkill = MockSkill(Specificity.LOW, 0.0f),
    )
    ranker.addBatchToTop(nextSkills)
    val ctx = TestSkillContext(input, locale = locale)
    return ranker.getBest(ctx, input)?.generateOutput(ctx)
}

/**
 * End-to-end JVM tests for [BeeperSkill] and its follow-up sub-skills using real English
 * sentence recognition (`Sentences.Beeper["en"]`) backed by an in-memory [FakeBeeperRepository].
 */
class BeeperSkillTest : StringSpec({

    "recognizes read unread messages and fetches all unread messages per chat" {
        val aliceChat = makeChat("!alice", "Alice", protocol = "whatsapp", unreadCount = 2)
        val bobChat = makeChat("!bob", "Bob", protocol = "signal", unreadCount = 1)
        val aliceOldRead = BeeperMessage(50L, false, false, "TEXT", "Already read", "Alice", isLastRead = true)
        val aliceU1 = BeeperMessage(100L, false, false, "TEXT", "First unread", "Alice")
        val aliceU2 = BeeperMessage(200L, false, false, "TEXT", "Second unread", "Alice")
        val bobU1 = BeeperMessage(300L, false, false, "TEXT", "Bob unread", "Bob")
        val repo = FakeBeeperRepository(
            unreadChatsResult = BeeperResult.Success(listOf(aliceChat, bobChat)),
            messagesByRoom = mapOf(
                "!alice" to BeeperResult.Success(listOf(aliceU2, aliceOldRead, aliceU1)),
                "!bob" to BeeperResult.Success(listOf(bobU1)),
            ),
        )
        val skill = makeSkill(repo)

        val (parsedAll, outAll) = runSkill(skill, "read my unread beeper messages")
        parsedAll.shouldBeInstanceOf<Sentences.Beeper.ReadUnread>()
        repo.lastUnreadProtocol.shouldBeNull()
        val unreadAll = outAll.shouldBeInstanceOf<BeeperOutput.UnreadChats>()
        unreadAll.chats shouldHaveSize 2
        unreadAll.chats[0].chat.roomId shouldBe "!alice"
        unreadAll.chats[0].messages.map { it.textContent } shouldBe listOf("First unread", "Second unread")
        unreadAll.chats[1].chat.roomId shouldBe "!bob"
        unreadAll.chats[1].messages.map { it.textContent } shouldBe listOf("Bob unread")

        val (parsedWa, outWa) = runSkill(skill, "read my unread messages on whatsapp")
        parsedWa.shouldBeInstanceOf<Sentences.Beeper.ReadUnread>()
        repo.lastUnreadProtocol shouldBe "whatsapp"
        val unreadWa = outWa.shouldBeInstanceOf<BeeperOutput.UnreadChats>()
        unreadWa.chats shouldHaveSize 1
        unreadWa.chats[0].chat.roomId shouldBe "!alice"
        unreadWa.chats[0].messages.map { it.textContent } shouldBe listOf("First unread", "Second unread")
        unreadWa.protocolDisplayName shouldBe "WhatsApp"
    }

    "read_from fetches messages chronologically and uses openAtUnread when unreadCount > 0" {
        val aliceChat = makeChat("!alice", "Alice", protocol = "whatsapp", unreadCount = 2)
        val msgNew = BeeperMessage(200L, false, false, "TEXT", "Second", "Alice")
        val msgOld = BeeperMessage(100L, false, false, "TEXT", "First", "Alice")
        val repo = FakeBeeperRepository(
            allChats = listOf(aliceChat),
            messagesByRoom = mapOf("!alice" to BeeperResult.Success(listOf(msgNew, msgOld))),
        )
        val skill = makeSkill(repo)

        val (parsed, output) = runSkill(skill, "read messages from alice")
        val readFrom = parsed.shouldBeInstanceOf<Sentences.Beeper.ReadFrom>()
        readFrom.who?.trim() shouldBe "alice"
        repo.lastMessagesOpenAtUnread shouldBe true

        val messagesOut = output.shouldBeInstanceOf<BeeperOutput.ChatMessages>()
        messagesOut.chat shouldBe aliceChat
        messagesOut.messages.map { it.textContent } shouldBe listOf("First", "Second")
    }

    "recognizes German read_unread and read_from sentences separately" {
        val aliceChat = makeChat("!alice", "Alice", protocol = "whatsapp", unreadCount = 1)
        val msg = BeeperMessage(100L, false, false, "TEXT", "Hallo", "Alice")
        val repo = FakeBeeperRepository(
            unreadChatsResult = BeeperResult.Success(listOf(aliceChat)),
            allChats = listOf(aliceChat),
            messagesByRoom = mapOf("!alice" to BeeperResult.Success(listOf(msg))),
        )
        val skill = makeSkill(repo, lang = "de")

        val (parsedUnread, outUnread) = runSkill(
            skill,
            "lese meine ungelesenen nachrichten auf whatsapp",
            locale = Locale.GERMAN,
        )
        val readUnread = parsedUnread.shouldBeInstanceOf<Sentences.Beeper.ReadUnread>()
        readUnread.protocol?.trim() shouldBe "whatsapp"
        outUnread.shouldBeInstanceOf<BeeperOutput.UnreadChats>().chats shouldHaveSize 1

        val (parsedFrom, outFrom) = runSkill(
            skill,
            "was hat mir alice geschrieben",
            locale = Locale.GERMAN,
        )
        val readFrom = parsedFrom.shouldBeInstanceOf<Sentences.Beeper.ReadFrom>()
        readFrom.who?.trim() shouldBe "alice"
        outFrom.shouldBeInstanceOf<BeeperOutput.ChatMessages>().chat shouldBe aliceChat
    }

    "read_from disambiguates same contact across networks via name and ordinal index" {
        val aliceWa = makeChat("!wa", "Alice", protocol = "whatsapp", timestamp = 200L)
        val aliceSig = makeChat("!sig", "Alice", protocol = "signal", timestamp = 100L)
        val sigMsg = BeeperMessage(500L, false, false, "TEXT", "From Signal", "Alice")
        val repo = FakeBeeperRepository(
            allChats = listOf(aliceWa, aliceSig),
            messagesByRoom = mapOf("!sig" to BeeperResult.Success(listOf(sigMsg))),
        )
        val skill = makeSkill(repo)

        val (_, output) = runSkill(skill, "read messages from alice")
        val choose = output.shouldBeInstanceOf<BeeperOutput.ChooseChat>()
        choose.chats shouldHaveSize 2

        val plan = choose.getInteractionPlan(TestSkillContext("signal"))
            .shouldBeInstanceOf<InteractionPlan.ReplaceSubInteraction>()
        plan.reopenMicrophone shouldBe true

        // Disambiguate by network name
        val nameChooser = plan.nextSkills.filterIsInstance<BeeperChatChooserName>().first()
        val byName = runSubSkill(nameChooser, "signal")
            .shouldBeInstanceOf<BeeperOutput.ChatMessages>()
        byName.chat shouldBe aliceSig
        byName.messages.single().textContent shouldBe "From Signal"

        // Disambiguate by ordinal index
        val indexChooser = plan.nextSkills.filterIsInstance<BeeperChatChooserIndex>().first()
        val byIndex = runSubSkill(indexChooser, "second")
            .shouldBeInstanceOf<BeeperOutput.ChatMessages>()
        byIndex.chat shouldBe aliceSig
    }

    "send with message confirms via yes/no before inserting into Beeper" {
        val bobChat = makeChat("!bob", "Bob", protocol = "telegram")
        val repo = FakeBeeperRepository(allChats = listOf(bobChat))
        val skill = makeSkill(repo)

        val (parsed, output) = runSkill(skill, "send a message to bob saying hello there")
        val send = parsed.shouldBeInstanceOf<Sentences.Beeper.Send>()
        send.who?.trim() shouldBe "bob"
        send.message?.trim() shouldBe "hello there"

        val confirm = output.shouldBeInstanceOf<BeeperOutput.ConfirmSend>()
        confirm.chat shouldBe bobChat
        confirm.message shouldBe "hello there"
        repo.sentMessages shouldHaveSize 0

        val plan = confirm.getInteractionPlan(TestSkillContext("yes"))
            .shouldBeInstanceOf<InteractionPlan.ReplaceSubInteraction>()
        val yesNoSkill = plan.nextSkills.single()

        // Declining cancels without sending
        val cancelled = runSubSkill(yesNoSkill, "no")
            .shouldBeInstanceOf<BeeperOutput.SendResult>()
        cancelled.status shouldBe BeeperOutput.SendStatus.CANCELLED
        repo.sentMessages shouldHaveSize 0

        // Confirming sends the message
        val sent = runSubSkill(yesNoSkill, "yes")
            .shouldBeInstanceOf<BeeperOutput.SendResult>()
        sent.status shouldBe BeeperOutput.SendStatus.SENT
        repo.sentMessages shouldBe listOf("!bob" to "hello there")
    }

    "send without message prompts for message body then confirms and sends" {
        val aliceChat = makeChat("!alice", "Alice", protocol = "whatsapp")
        val repo = FakeBeeperRepository(allChats = listOf(aliceChat))
        val skill = makeSkill(repo)

        val (parsed, output) = runSkill(skill, "message alice")
        val send = parsed.shouldBeInstanceOf<Sentences.Beeper.Send>()
        send.who?.trim() shouldBe "alice"
        send.message.shouldBeNull()

        val askMsg = output.shouldBeInstanceOf<BeeperOutput.AskMessage>()
        val askPlan = askMsg.getInteractionPlan(TestSkillContext("on my way"))
            .shouldBeInstanceOf<InteractionPlan.ReplaceSubInteraction>()
        val inputSkill = askPlan.nextSkills.single()

        val confirm = runSubSkill(inputSkill, "on my way")
            .shouldBeInstanceOf<BeeperOutput.ConfirmSend>()
        confirm.message shouldBe "on my way"

        val confirmPlan = confirm.getInteractionPlan(TestSkillContext("yes"))
            .shouldBeInstanceOf<InteractionPlan.ReplaceSubInteraction>()
        val result = runSubSkill(confirmPlan.nextSkills.single(), "yes")
            .shouldBeInstanceOf<BeeperOutput.SendResult>()
        result.status shouldBe BeeperOutput.SendStatus.SENT
        repo.sentMessages shouldBe listOf("!alice" to "on my way")
    }

    "send allows cancelling at the contact selection stage in English" {
        val aliceWa = makeChat("!wa", "Alice", protocol = "whatsapp", timestamp = 200L)
        val aliceSig = makeChat("!sig", "Alice", protocol = "signal", timestamp = 100L)
        val repo = FakeBeeperRepository(allChats = listOf(aliceWa, aliceSig))
        val skill = makeSkill(repo)

        val (_, output) = runSkill(skill, "send a message to alice saying hello")
        val choose = output.shouldBeInstanceOf<BeeperOutput.ChooseChat>()
        choose.chats shouldHaveSize 2

        val plan = choose.getInteractionPlan(TestSkillContext("no"))
            .shouldBeInstanceOf<InteractionPlan.ReplaceSubInteraction>()
        plan.nextSkills shouldHaveSize 3

        for (phrase in listOf(
            "no",
            "stop",
            "don't",
            "do not",
            "quit",
            "negative",
        )) {
            val cancelled = runFromBatch(plan.nextSkills, phrase)
                .shouldBeInstanceOf<BeeperOutput.SendResult>()
            cancelled.chat.shouldBeNull()
            cancelled.status shouldBe BeeperOutput.SendStatus.CANCELLED
            cancelled.getInteractionPlan(TestSkillContext(phrase)) shouldBe InteractionPlan.FinishInteraction
        }

        // Affirmative "yes" must not cancel the selection
        runFromBatch(plan.nextSkills, "yes").shouldBeNull()

        // Selecting a chat by network or ordinal still advances to ConfirmSend
        val byProtocol = runFromBatch(plan.nextSkills, "signal")
            .shouldBeInstanceOf<BeeperOutput.ConfirmSend>()
        byProtocol.chat shouldBe aliceSig
        byProtocol.message shouldBe "hello"

        val byIndex = runFromBatch(plan.nextSkills, "second")
            .shouldBeInstanceOf<BeeperOutput.ConfirmSend>()
        byIndex.chat shouldBe aliceSig
        byIndex.message shouldBe "hello"

        repo.sentMessages shouldHaveSize 0
    }

    "send allows cancelling at the contact selection stage in German" {
        val aliceWa = makeChat("!wa", "Alice", protocol = "whatsapp", timestamp = 200L)
        val aliceSig = makeChat("!sig", "Alice", protocol = "signal", timestamp = 100L)
        val repo = FakeBeeperRepository(allChats = listOf(aliceWa, aliceSig))
        val skill = makeSkill(repo, lang = "de")

        val (_, output) = runSkill(
            skill,
            "schreib eine nachricht an alice",
            locale = Locale.GERMAN,
        )
        val choose = output.shouldBeInstanceOf<BeeperOutput.ChooseChat>()
        val plan = choose.getInteractionPlan(TestSkillContext("nein", locale = Locale.GERMAN))
            .shouldBeInstanceOf<InteractionPlan.ReplaceSubInteraction>()

        for (phrase in listOf(
            "nein",
            "nein danke",
            "lass mal",
            "stop",
            "halt",
            "negativ",
        )) {
            val cancelled = runFromBatch(plan.nextSkills, phrase, locale = Locale.GERMAN)
                .shouldBeInstanceOf<BeeperOutput.SendResult>()
            cancelled.chat.shouldBeNull()
            cancelled.status shouldBe BeeperOutput.SendStatus.CANCELLED
        }

        // Selecting by network still advances to AskMessage
        val byProtocol = runFromBatch(plan.nextSkills, "signal", locale = Locale.GERMAN)
            .shouldBeInstanceOf<BeeperOutput.AskMessage>()
        byProtocol.chat shouldBe aliceSig
        repo.sentMessages shouldHaveSize 0
    }

    "cancel phrases do not trigger BeeperSkill at top level" {
        val repo = FakeBeeperRepository()
        val enSkill = makeSkill(repo, lang = "en")
        for (phrase in listOf("no", "stop", "don't", "quit")) {
            runFromBatch(listOf(enSkill), phrase).shouldBeNull()
        }

        val deSkill = makeSkill(repo, lang = "de")
        for (phrase in listOf("nein", "stop", "halt", "lass mal")) {
            runFromBatch(listOf(deSkill), phrase, locale = Locale.GERMAN).shouldBeNull()
        }
    }

    "maps provider unavailable and permission denied results cleanly" {
        val unavailableRepo = FakeBeeperRepository(
            unreadChatsResult = BeeperResult.ProviderUnavailable
        )
        runSkill(makeSkill(unavailableRepo), "read my unread beeper messages").second
            .shouldBeInstanceOf<BeeperOutput.Unavailable>()

        val deniedRepo = FakeBeeperRepository(
            findChatsOverride = BeeperResult.PermissionDenied
        )
        runSkill(makeSkill(deniedRepo), "read messages from alice").second
            .shouldBeInstanceOf<BeeperOutput.PermissionDenied>()
    }

    "BeeperChatChooserName uses word-bounded protocol matching and supports short names" {
        val alexWa = makeChat("!wa", "Alex", protocol = "whatsapp", timestamp = 200L)
        val alexX = makeChat("!x", "Alex", protocol = "twitter", timestamp = 100L)
        val maxWa = makeChat("!maxwa", "Max", protocol = "whatsapp", timestamp = 50L)

        val alexChooser = BeeperChatChooserName(
            chats = listOf(alexWa, alexX, maxWa),
            onChatSelected = { BeeperOutput.ChatMessages(it, emptyList()) },
        )

        // "Max" contains 'x' but must NOT match Twitter ("X"); it must match the short name "Max"
        runSubSkill(alexChooser, "Max")
            .shouldBeInstanceOf<BeeperOutput.ChatMessages>()
            .chat shouldBe maxWa

        // Explicit standalone "X" or "Alex on X" must match Twitter/X
        runSubSkill(alexChooser, "Alex on X")
            .shouldBeInstanceOf<BeeperOutput.ChatMessages>()
            .chat shouldBe alexX

        // "Whats App" (with space) must still match WhatsApp when unique among candidates
        val twoAlexChooser = BeeperChatChooserName(
            chats = listOf(alexWa, alexX),
            onChatSelected = { BeeperOutput.ChatMessages(it, emptyList()) },
        )
        runSubSkill(twoAlexChooser, "Whats App")
            .shouldBeInstanceOf<BeeperOutput.ChatMessages>()
            .chat shouldBe alexWa

        // Short 3-char name "Bob" must beat "Bob Work" on the same protocol
        val bob = makeChat("!bob", "Bob", protocol = "whatsapp", timestamp = 100L)
        val bobWork = makeChat("!bobwork", "Bob Work", protocol = "whatsapp", timestamp = 200L)
        val bobChooser = BeeperChatChooserName(
            chats = listOf(bobWork, bob),
            onChatSelected = { BeeperOutput.ChatMessages(it, emptyList()) },
        )
        runSubSkill(bobChooser, "Bob")
            .shouldBeInstanceOf<BeeperOutput.ChatMessages>()
            .chat shouldBe bob
    }
})
