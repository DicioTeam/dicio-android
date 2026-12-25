package org.stypox.dicio.skills.beeper

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.stypox.dicio.skills.beeper.BeeperContentProviderClient.Companion.computeUnreadFetchLimit
import org.stypox.dicio.skills.beeper.BeeperContentProviderClient.Companion.extractUnreadMessages
import org.stypox.dicio.skills.beeper.BeeperContentProviderClient.Companion.formatProtocolDisplayName
import org.stypox.dicio.skills.beeper.BeeperContentProviderClient.Companion.normalizeProtocol
import org.stypox.dicio.skills.beeper.BeeperContentProviderClient.Companion.rankMatchingChats
import org.stypox.dicio.skills.beeper.BeeperContentProviderClient.Companion.selectUnambiguousChat

private fun sampleChat(
    roomId: String,
    title: String,
    protocol: String? = "whatsapp",
    oneToOne: Boolean = true,
    timestamp: Long = 1000L,
    unreadCount: Int = 0,
) = BeeperChat(
    roomId = roomId,
    title = title,
    messagePreview = "Preview",
    protocol = protocol,
    unreadCount = unreadCount,
    timestamp = timestamp,
    oneToOne = oneToOne,
)

/**
 * Pure-JVM unit tests for [BeeperContentProviderClient]'s companion helpers: protocol
 * normalization/formatting, fuzzy chat ranking, ambiguity detection, and unread-window slicing.
 */
class BeeperClientTest : StringSpec({

    "normalizeProtocol maps spoken network names and ignores beeper or blank" {
        normalizeProtocol(null).shouldBeNull()
        normalizeProtocol("   ").shouldBeNull()
        normalizeProtocol("Beeper").shouldBeNull()
        normalizeProtocol("Whats App") shouldBe "whatsapp"
        normalizeProtocol("WhatsApp") shouldBe "whatsapp"
        normalizeProtocol("Signal") shouldBe "signal"
        normalizeProtocol("Telegram") shouldBe "telegram"
        normalizeProtocol("Facebook Messenger") shouldBe "facebook"
        normalizeProtocol("SMS") shouldBe "androidsms"
        normalizeProtocol("iMessage") shouldBe "imessage"
        normalizeProtocol("CustomBridge") shouldBe "custombridge"
    }

    "formatProtocolDisplayName formats known and unknown protocols" {
        formatProtocolDisplayName(null).shouldBeNull()
        formatProtocolDisplayName("  ").shouldBeNull()
        formatProtocolDisplayName("whatsapp") shouldBe "WhatsApp"
        formatProtocolDisplayName("imessage") shouldBe "iMessage"
        formatProtocolDisplayName("androidsms") shouldBe "SMS"
        formatProtocolDisplayName("facebook") shouldBe "Messenger"
        formatProtocolDisplayName("signal") shouldBe "Signal"
        formatProtocolDisplayName("SIGNAL") shouldBe "Signal"
        formatProtocolDisplayName("bluesky") shouldBe "Bluesky"
    }

    "rankMatchingChats ranks exact 1:1 chat above group chat and ignores self contacts" {
        val aliceDm = sampleChat(roomId = "!dm:beeper", title = "Alice", oneToOne = true, timestamp = 100L)
        val aliceGroup = sampleChat(roomId = "!grp:beeper", title = "Alice & Bob", oneToOne = false, timestamp = 200L)
        val bobDm = sampleChat(roomId = "!bob:beeper", title = "Bob", oneToOne = true, timestamp = 300L)

        val selfContact = BeeperContact(
            roomIds = listOf("!bob:beeper"),
            displayName = "Alice",
            contactDisplayName = null,
            itsMe = true,
        )

        val ranked = rankMatchingChats(
            query = "Alice",
            chats = listOf(bobDm, aliceGroup, aliceDm),
            contacts = listOf(selfContact),
        )

        ranked shouldHaveSize 2
        ranked[0].chat.roomId shouldBe "!dm:beeper"
        ranked[0].isExactMatch shouldBe true
        ranked[1].chat.roomId shouldBe "!grp:beeper"
        selectUnambiguousChat(ranked) shouldBe aliceDm
    }

    "rankMatchingChats matches chats via linked non-self contact display name" {
        val chat = sampleChat(roomId = "!room1:beeper", title = "+15551234567")
        val contact = BeeperContact(
            roomIds = listOf("!room1:beeper"),
            displayName = "Charlie",
            contactDisplayName = "Charlie Brown",
            itsMe = false,
        )

        val ranked = rankMatchingChats(
            query = "Charlie",
            chats = listOf(chat),
            contacts = listOf(contact),
        )

        ranked shouldHaveSize 1
        ranked[0].chat shouldBe chat
        selectUnambiguousChat(ranked) shouldBe chat
    }

    "rankMatchingChats does not attach linked contact names to group chats" {
        val aliceDm = sampleChat(roomId = "!dm:beeper", title = "Alice", oneToOne = true, timestamp = 100L)
        val familyGroup = sampleChat(roomId = "!grp:beeper", title = "Family", oneToOne = false, timestamp = 200L)
        val contact = BeeperContact(
            roomIds = listOf("!dm:beeper", "!grp:beeper"),
            displayName = "Alice",
            contactDisplayName = "Alice",
            itsMe = false,
        )

        val ranked = rankMatchingChats(
            query = "Alice",
            chats = listOf(familyGroup, aliceDm),
            contacts = listOf(contact),
        )

        ranked shouldHaveSize 1
        ranked[0].chat shouldBe aliceDm
        selectUnambiguousChat(ranked) shouldBe aliceDm
    }

    "selectUnambiguousChat returns null when same contact exists on two networks" {
        val aliceWhatsapp = sampleChat(roomId = "!wa:beeper", title = "Alice", protocol = "whatsapp", timestamp = 200L)
        val aliceSignal = sampleChat(roomId = "!sig:beeper", title = "Alice", protocol = "signal", timestamp = 100L)

        val ranked = rankMatchingChats(
            query = "Alice",
            chats = listOf(aliceSignal, aliceWhatsapp),
        )

        ranked shouldHaveSize 2
        ranked[0].chat shouldBe aliceWhatsapp
        ranked[1].chat shouldBe aliceSignal
        selectUnambiguousChat(ranked).shouldBeNull()
    }

    "rankMatchingChats returns empty for blank query" {
        val ranked = rankMatchingChats(
            query = "   ",
            chats = listOf(sampleChat(roomId = "!1", title = "Alice")),
        )
        ranked.shouldBeEmpty()
    }

    "extractUnreadMessages slices strictly after last_read in chronological order" {
        val m1 = BeeperMessage(100L, isSentByMe = false, isDeleted = false, "TEXT", "Old read", "Alice", isLastRead = false)
        val m2 = BeeperMessage(200L, isSentByMe = false, isDeleted = false, "TEXT", "Last read", "Alice", isLastRead = true)
        val m3 = BeeperMessage(300L, isSentByMe = false, isDeleted = false, "TEXT", "Unread 1", "Alice", isLastRead = false)
        val m4 = BeeperMessage(400L, isSentByMe = false, isDeleted = true, "TEXT", "Deleted", "Alice", isLastRead = false)
        val m5 = BeeperMessage(500L, isSentByMe = false, isDeleted = false, "TEXT", "Unread 2", "Alice", isLastRead = false)

        val unread = extractUnreadMessages(listOf(m5, m2, m4, m1, m3), unreadCount = 2)
        unread.map { it.textContent } shouldBe listOf("Unread 1", "Unread 2")
    }

    "extractUnreadMessages falls back to last unreadCount incoming messages when no last_read marker" {
        val m1 = BeeperMessage(100L, isSentByMe = true, isDeleted = false, "TEXT", "My msg", "Me")
        val m2 = BeeperMessage(200L, isSentByMe = false, isDeleted = false, "TEXT", "Unread 1", "Alice")
        val m3 = BeeperMessage(300L, isSentByMe = false, isDeleted = false, "TEXT", "Unread 2", "Alice")
        val m4 = BeeperMessage(400L, isSentByMe = false, isDeleted = false, "TEXT", "Unread 3", "Alice")

        val unread = extractUnreadMessages(listOf(m4, m1, m3, m2), unreadCount = 3)
        unread.map { it.textContent } shouldBe listOf("Unread 1", "Unread 2", "Unread 3")
    }

    "computeUnreadFetchLimit scales with unreadCount to fit centered paging window" {
        computeUnreadFetchLimit(1) shouldBe 50
        computeUnreadFetchLimit(30) shouldBe 70
        computeUnreadFetchLimit(500) shouldBe 250
    }
})
