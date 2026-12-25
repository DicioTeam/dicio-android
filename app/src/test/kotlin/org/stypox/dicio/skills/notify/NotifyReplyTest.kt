package org.stypox.dicio.skills.notify

import android.content.Context
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.dicio.numbers.ParserFormatter
import org.dicio.skill.context.SkillContext
import org.dicio.skill.context.SpeechOutputDevice
import org.dicio.skill.skill.AlwaysBestScore
import org.dicio.skill.skill.AlwaysWorstScore
import org.dicio.skill.skill.InteractionPlan
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillOutput
import org.dicio.skill.standard.util.MatchHelper
import org.stypox.dicio.eval.SkillRanker
import org.stypox.dicio.mocked
import org.stypox.dicio.sentences.Sentences
import java.util.Locale

/** Lightweight [ReplyAction] fake used in JVM unit tests without requiring Android framework stubs. */
private class FakeReplyAction(
    private val result: Boolean = true,
) : ReplyAction {
    var lastReplyText: String? = null
        private set

    override fun send(context: Context, replyText: String): Boolean {
        lastReplyText = replyText
        return result
    }
}

/** Minimal [SkillContext] supporting English sentence matching and number/ordinal parsing on JVM. */
private class TestEnglishSkillContext(
    input: String = "",
) : SkillContext {
    override val android: Context get() = mocked()
    override val locale: Locale = Locale.ENGLISH
    override val sentencesLanguage: String = "en"
    override val parserFormatter: ParserFormatter = ParserFormatter(Locale.ENGLISH)
    override val speechOutputDevice: SpeechOutputDevice get() = mocked()
    override val previousOutput: SkillOutput? = null
    override val standardMatchHelper: MatchHelper = MatchHelper(parserFormatter, input)
}

/** Helper to evaluate a sub-interaction batch with [SkillRanker] just as `SkillEvaluator` does. */
private suspend fun runSubInteraction(
    nextSkills: List<Skill<*>>,
    input: String,
): SkillOutput? {
    val ctx = TestEnglishSkillContext(input)
    val ranker = SkillRanker(defaultSkillBatch = emptyList(), fallbackSkill = mockedFallback())
    ranker.addBatchToTop(nextSkills)
    val best = ranker.getBest(ctx, input) ?: return null
    return best.generateOutput(ctx)
}

private fun mockedFallback(): Skill<Nothing?> =
    object : Skill<Nothing?>(NotifyInfo, org.dicio.skill.skill.Specificity.LOW) {
        override fun score(ctx: SkillContext, input: String) = Pair(AlwaysWorstScore, null)
        override suspend fun generateOutput(ctx: SkillContext, inputData: Nothing?) = mocked()
    }

class NotifyReplyTest : StringSpec({
    val enNotifyData = Sentences.Notify["en"].shouldNotBeNull()
    val enYesNoData = Sentences.UtilYesNo["en"].shouldNotBeNull()

    val aliceWhatsApp = Notification(
        appName = "WhatsApp",
        title = "Alice Johnson",
        message = "Are you coming tonight?",
        key = "key-alice",
        replyAction = FakeReplyAction(),
    )
    val bobWhatsApp = Notification(
        appName = "WhatsApp",
        title = "Bob",
        message = "See you at 8",
        key = "key-bob",
        replyAction = FakeReplyAction(),
    )
    val signalGroup = Notification(
        appName = "Signal",
        title = "Family Chat",
        message = "Dinner is ready",
        key = "key-signal",
        replyAction = FakeReplyAction(),
    )
    val nonReplyable = Notification(
        appName = "Calendar",
        title = "Team Standup",
        message = "Starts in 10 minutes",
        key = "key-calendar",
        replyAction = null,
    )

    "English notify sentences match direct reply variations with expected captures" {
        val (score1, res1) = enNotifyData.score(
            TestEnglishSkillContext("reply to Alice saying I am on my way"),
            "reply to Alice saying I am on my way",
        )
        (score1.scoreIn01Range() > 0.85f).shouldBeTrue()
        val reply1 = res1.shouldBeInstanceOf<Sentences.Notify.Reply>()
        reply1.who?.trim() shouldBe "Alice"
        reply1.message?.trim() shouldBe "I am on my way"

        val (score2, res2) = enNotifyData.score(
            TestEnglishSkillContext("reply to WhatsApp"),
            "reply to WhatsApp",
        )
        (score2.scoreIn01Range() > 0.85f).shouldBeTrue()
        val reply2 = res2.shouldBeInstanceOf<Sentences.Notify.Reply>()
        reply2.who?.trim() shouldBe "WhatsApp"
        reply2.message shouldBe null

        val (score3, res3) = enNotifyData.score(
            TestEnglishSkillContext("answer the message"),
            "answer the message",
        )
        (score3.scoreIn01Range() > 0.85f).shouldBeTrue()
        res3.shouldBeInstanceOf<Sentences.Notify.Reply>()
    }

    "filterNotificationsForDirectReply resolves unique sender, short exact name, and ambiguous app name" {
        val all = listOf(aliceWhatsApp, bobWhatsApp, signalGroup)

        // Unique sender name resolves directly to a single notification.
        filterNotificationsForDirectReply(all, "Alice") shouldContainExactly listOf(aliceWhatsApp)

        // Short 3-letter exact name ("Bob") matches reliably via exact-match boost.
        filterNotificationsForDirectReply(all, "Bob") shouldContainExactly listOf(bobWhatsApp)

        // Ambiguous app name shared by two notifications returns both for disambiguation.
        filterNotificationsForDirectReply(all, "WhatsApp") shouldHaveSize 2

        // Unique app name resolves directly.
        filterNotificationsForDirectReply(all, "Signal") shouldContainExactly listOf(signalGroup)

        // Unrelated query returns no matches.
        filterNotificationsForDirectReply(all, "Telegram") shouldHaveSize 0
    }

    "NotificationChooserIndex selects 1-based ordinal/number and honors prefilledMessage" {
        val chooserNoPrefill = NotificationChooserIndex(
            notifications = listOf(aliceWhatsApp, bobWhatsApp),
            prefilledMessage = null,
            yesNoData = enYesNoData,
        )
        val ctxFirst = TestEnglishSkillContext("the first one")
        val (scoreFirst, idxFirst) = chooserNoPrefill.score(ctxFirst, "the first one")
        scoreFirst shouldBe AlwaysBestScore
        idxFirst shouldBe 1
        chooserNoPrefill.generateOutput(ctxFirst, idxFirst)
            .shouldBeInstanceOf<NotifyOutput.AskReplyMessage>()
            .notification shouldBe aliceWhatsApp

        val (scoreOutOfBounds, _) = chooserNoPrefill.score(
            TestEnglishSkillContext("5"),
            "5",
        )
        scoreOutOfBounds shouldBe AlwaysWorstScore

        // With a prefilled message, selecting the second notification skips directly to ConfirmReply.
        val chooserWithPrefill = NotificationChooserIndex(
            notifications = listOf(aliceWhatsApp, bobWhatsApp),
            prefilledMessage = "On my way",
            yesNoData = enYesNoData,
        )
        val ctxSecond = TestEnglishSkillContext("second")
        val (scoreSecond, idxSecond) = chooserWithPrefill.score(ctxSecond, "second")
        scoreSecond shouldBe AlwaysBestScore
        val confirm = chooserWithPrefill.generateOutput(ctxSecond, idxSecond)
            .shouldBeInstanceOf<NotifyOutput.ConfirmReply>()
        confirm.notification shouldBe bobWhatsApp
        confirm.replyText shouldBe "On my way"
    }

    "Notifications output respects askToReply setting and replyable availability" {
        val ctx = TestEnglishSkillContext()

        // Setting disabled: finishes immediately even when replyable notifications exist.
        NotifyOutput.Notifications(
            notifications = listOf(aliceWhatsApp),
            askToReply = false,
            yesNoData = enYesNoData,
        ).getInteractionPlan(ctx) shouldBe InteractionPlan.FinishInteraction

        // Setting enabled, but no notification supports Direct Reply: finishes immediately.
        NotifyOutput.Notifications(
            notifications = listOf(nonReplyable),
            askToReply = true,
            yesNoData = enYesNoData,
        ).getInteractionPlan(ctx) shouldBe InteractionPlan.FinishInteraction

        // Setting enabled with 1 replyable notification: prompts and routes Yes -> AskReplyMessage, No -> ReplyCanceled.
        val singlePlan = NotifyOutput.Notifications(
            notifications = listOf(nonReplyable, aliceWhatsApp),
            askToReply = true,
            yesNoData = enYesNoData,
        ).getInteractionPlan(ctx).shouldBeInstanceOf<InteractionPlan.StartSubInteraction>()
        singlePlan.reopenMicrophone.shouldBeTrue()

        runSubInteraction(singlePlan.nextSkills, "yes")
            .shouldBeInstanceOf<NotifyOutput.AskReplyMessage>()
            .notification shouldBe aliceWhatsApp
        runSubInteraction(singlePlan.nextSkills, "no") shouldBe NotifyOutput.ReplyCanceled

        // Setting enabled with >1 replyable notifications: Yes -> ChooseNotification, direct name/index skips a turn.
        val multiPlan = NotifyOutput.Notifications(
            notifications = listOf(aliceWhatsApp, bobWhatsApp),
            askToReply = true,
            yesNoData = enYesNoData,
        ).getInteractionPlan(ctx).shouldBeInstanceOf<InteractionPlan.StartSubInteraction>()
        multiPlan.reopenMicrophone.shouldBeTrue()

        runSubInteraction(multiPlan.nextSkills, "yes")
            .shouldBeInstanceOf<NotifyOutput.ChooseNotification>()
            .notifications shouldContainExactly listOf(aliceWhatsApp, bobWhatsApp)
        runSubInteraction(multiPlan.nextSkills, "second")
            .shouldBeInstanceOf<NotifyOutput.AskReplyMessage>()
            .notification shouldBe bobWhatsApp
        runSubInteraction(multiPlan.nextSkills, "no") shouldBe NotifyOutput.ReplyCanceled
    }

    "AskReplyMessage captures literal 'no' and ConfirmReply sends or cancels based on confirmation" {
        var sentTarget: Notification? = null
        var sentText: String? = null
        var sendResult = true
        val fakeSender: (SkillContext, Notification, String) -> Boolean = { _, target, text ->
            sentTarget = target
            sentText = text
            sendResult
        }

        // Dictating "No" as the actual reply message must be captured, not treated as cancellation.
        val askPlan = NotifyOutput.AskReplyMessage(
            notification = aliceWhatsApp,
            yesNoData = enYesNoData,
            replySender = fakeSender,
        ).getInteractionPlan(TestEnglishSkillContext())
            .shouldBeInstanceOf<InteractionPlan.ReplaceSubInteraction>()
        askPlan.reopenMicrophone.shouldBeTrue()

        val confirmOutput = runSubInteraction(askPlan.nextSkills, "No")
            .shouldBeInstanceOf<NotifyOutput.ConfirmReply>()
        confirmOutput.replyText shouldBe "No"

        // Saying "yes" at confirmation dispatches the reply and reports success.
        val confirmPlan = confirmOutput.getInteractionPlan(TestEnglishSkillContext())
            .shouldBeInstanceOf<InteractionPlan.ReplaceSubInteraction>()
        val sentOutput = runSubInteraction(confirmPlan.nextSkills, "yes")
            .shouldBeInstanceOf<NotifyOutput.ReplySent>()
        sentOutput.success.shouldBeTrue()
        sentTarget shouldBe aliceWhatsApp
        sentText shouldBe "No"

        // If the underlying send fails (e.g. PendingIntent canceled), ReplySent reports failure.
        sendResult = false
        val failedOutput = runSubInteraction(confirmPlan.nextSkills, "yes")
            .shouldBeInstanceOf<NotifyOutput.ReplySent>()
        failedOutput.success.shouldBeFalse()

        // Saying "no" at confirmation aborts without sending.
        sentText = null
        runSubInteraction(confirmPlan.nextSkills, "no") shouldBe NotifyOutput.ReplyCanceled
        sentText shouldBe null
    }
})
