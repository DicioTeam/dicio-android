package org.stypox.dicio.skills.beeper

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.util.Log
import org.stypox.dicio.util.StringUtils
import java.util.Locale

/** A chat/room row returned by Beeper's `/chats` Content Provider endpoint. */
data class BeeperChat(
    val roomId: String,
    val title: String,
    val messagePreview: String,
    val senderEntityId: String?,
    val protocol: String?,
    val isMuted: Boolean,
    val unreadCount: Int,
    val timestamp: Long,
    val oneToOne: Boolean,
)

/**
 * A message row returned by Beeper's `/messages` endpoint.
 *
 * [isLastRead] is only populated when queried with `openAtUnread=true`, marking the boundary
 * between already-read and unread messages in the paging window.
 */
data class BeeperMessage(
    val roomId: String,
    val originalId: String,
    val senderContactId: String?,
    val timestamp: Long,
    val isSentByMe: Boolean,
    val isDeleted: Boolean,
    val type: String?,
    val textContent: String?,
    val displayName: String?,
    val isLastRead: Boolean = false,
)

/**
 * A contact row returned by Beeper's `/contacts` FTS5 search endpoint.
 *
 * [roomIds] lists the rooms this contact participates in, and [itsMe] identifies the user's own
 * bridged accounts (which must be ignored during recipient matching).
 */
data class BeeperContact(
    val id: String,
    val roomIds: List<String>,
    val displayName: String?,
    val contactDisplayName: String?,
    val protocol: String?,
    val itsMe: Boolean,
)

/**
 * A [BeeperChat] paired with its fuzzy-match score from [StringUtils.contactStringDistance].
 * Lower (more negative) [distance] values indicate closer matches.
 */
data class RankedBeeperChat(
    val chat: BeeperChat,
    val distance: Int,
    val isExactMatch: Boolean,
)

/** Outcome of a Beeper Content Provider call, distinguishing availability, permissions, and errors. */
sealed interface BeeperResult<out T> {
    data class Success<T>(val data: T) : BeeperResult<T>
    data object ProviderUnavailable : BeeperResult<Nothing>
    data object PermissionDenied : BeeperResult<Nothing>
    data class Error(val message: String?) : BeeperResult<Nothing>
}

/**
 * Abstraction over Beeper's Android Content Provider so [BeeperSkill] can be tested on the JVM
 * with an in-memory fake repository.
 */
interface BeeperRepository {
    fun getUnreadChats(protocol: String? = null, limit: Int = DEFAULT_CHATS_LIMIT): BeeperResult<List<BeeperChat>>
    fun findMatchingChats(query: String, protocol: String? = null): BeeperResult<List<RankedBeeperChat>>
    fun getMessages(roomId: String, openAtUnread: Boolean = false, limit: Int = DEFAULT_MESSAGES_LIMIT): BeeperResult<List<BeeperMessage>>
    fun sendMessage(roomId: String, text: String): BeeperResult<String>

    companion object {
        const val DEFAULT_CHATS_LIMIT = 50
        const val DEFAULT_MESSAGES_LIMIT = 5
    }
}

/**
 * [BeeperRepository] implementation backed by Beeper Android's Content Provider API
 * (`content://com.beeper.api`).
 *
 * Endpoints used (see https://developers.beeper.com/android/content-providers/api-reference/):
 * - `query /chats` (recent, unread, or roomId-filtered rooms)
 * - `query /contacts` (FTS5 contact lookup used to match rooms whose title is a phone number or
 *   older chats outside the recent-chats window)
 * - `query /messages` (recent messages or centered unread window via `openAtUnread=true`)
 * - `insert /messages` (send a plain text message to a room)
 */
class BeeperContentProviderClient(
    private val context: Context,
) : BeeperRepository {

    private val contentResolver: ContentResolver
        get() = context.contentResolver

    override fun getUnreadChats(protocol: String?, limit: Int): BeeperResult<List<BeeperChat>> {
        if (!isProviderAvailable(context)) {
            return BeeperResult.ProviderUnavailable
        }
        val uri = buildChatsUri(
            limit = limit,
            isUnread = true,
            isArchived = false,
            protocol = protocol,
        )
        return queryChats(uri)
    }

    override fun findMatchingChats(query: String, protocol: String?): BeeperResult<List<RankedBeeperChat>> {
        if (!isProviderAvailable(context)) {
            return BeeperResult.ProviderUnavailable
        }

        val chatsResult = queryChats(
            buildChatsUri(
                limit = SEARCH_CHATS_LIMIT,
                isArchived = false,
                protocol = protocol,
            )
        )
        val chats = when (chatsResult) {
            is BeeperResult.Success -> chatsResult.data
            is BeeperResult.ProviderUnavailable -> return chatsResult
            is BeeperResult.PermissionDenied -> return chatsResult
            is BeeperResult.Error -> return chatsResult
        }

        // Combine recent chats with FTS5 contact search so we can also find:
        // 1) chats titled with a phone number/handle whose contact displayName matches the query,
        // 2) older chats outside the top SEARCH_CHATS_LIMIT recent rooms.
        val contactsResult = queryContacts(
            buildContactsUri(
                query = query,
                protocol = protocol,
                limit = SEARCH_CONTACTS_LIMIT,
            )
        )
        val contacts = (contactsResult as? BeeperResult.Success)?.data ?: emptyList()

        // Exclude self-contacts (`itsMe`) because they belong to every room the user is in.
        val chatsByRoomId = chats.associateByTo(LinkedHashMap()) { it.roomId }
        val missingRoomIds = contacts
            .filter { !it.itsMe }
            .flatMap { it.roomIds }
            .filter { it.isNotBlank() && it !in chatsByRoomId }
            .distinct()
            .take(MAX_EXTRA_ROOMS_FETCH)

        // Backfill chat metadata for rooms discovered only via /contacts.
        if (missingRoomIds.isNotEmpty()) {
            val extraChatsResult = queryChats(
                buildChatsUri(
                    limit = missingRoomIds.size,
                    roomIds = missingRoomIds,
                    protocol = protocol,
                )
            )
            if (extraChatsResult is BeeperResult.Success) {
                for (chat in extraChatsResult.data) {
                    chatsByRoomId.putIfAbsent(chat.roomId, chat)
                }
            }
        }

        return BeeperResult.Success(
            rankMatchingChats(
                query = query,
                chats = chatsByRoomId.values.toList(),
                contacts = contacts,
            )
        )
    }

    override fun getMessages(
        roomId: String,
        openAtUnread: Boolean,
        limit: Int,
    ): BeeperResult<List<BeeperMessage>> {
        if (!isProviderAvailable(context)) {
            return BeeperResult.ProviderUnavailable
        }
        val uri = buildMessagesUri(
            roomId = roomId,
            openAtUnread = openAtUnread,
            limit = limit,
        )
        return try {
            val cursor = contentResolver.query(uri, null, null, null, null)
                ?: return BeeperResult.ProviderUnavailable
            val messages = cursor.use { c ->
                val result = ArrayList<BeeperMessage>()
                while (c.moveToNext()) {
                    val isDeleted = c.getBooleanOrDefault("isDeleted")
                    val isLastRead = openAtUnread && c.getBooleanOrDefault("last_read")
                    // Keep a deleted row only when it carries the `last_read` marker so
                    // extractUnreadMessages() still knows where the unread slice begins.
                    if (isDeleted && !isLastRead) continue
                    result.add(
                        BeeperMessage(
                            roomId = c.getStringOrNull("roomId") ?: roomId,
                            originalId = c.getStringOrNull("originalId") ?: "",
                            senderContactId = c.getStringOrNull("senderContactId"),
                            timestamp = c.getLongOrDefault("timestamp"),
                            isSentByMe = c.getBooleanOrDefault("isSentByMe"),
                            isDeleted = isDeleted,
                            type = c.getStringOrNull("type"),
                            textContent = c.getStringOrNull("text_content"),
                            displayName = c.getStringOrNull("displayName"),
                            isLastRead = isLastRead,
                        )
                    )
                }
                result
            }
            BeeperResult.Success(messages)
        } catch (e: SecurityException) {
            Log.w(TAG, "Permission denied while querying Beeper messages", e)
            BeeperResult.PermissionDenied
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query Beeper messages", e)
            BeeperResult.Error("${e.javaClass.simpleName}: ${e.message ?: "unknown error"}")
        }
    }

    override fun sendMessage(roomId: String, text: String): BeeperResult<String> {
        if (!isProviderAvailable(context)) {
            return BeeperResult.ProviderUnavailable
        }
        val uri = buildSendMessageUri(roomId = roomId, text = text)
        Log.d(TAG, "Sending Beeper message: roomId=$roomId uri=$uri")
        return try {
            // Pass an empty ContentValues rather than null to avoid Android Binder NPE in
            // ContentValues.writeToParcel() when invoking ContentResolver.insert().
            val resultUri = contentResolver.insert(uri, ContentValues())
            Log.d(TAG, "Beeper insert resultUri=$resultUri")
            if (resultUri == null) {
                Log.w(TAG, "Beeper insert returned null for roomId=$roomId uri=$uri")
                return BeeperResult.Error("Beeper rejected the message (insert returned null)")
            }
            // Beeper documents returning a URI with a `messageId` query param, but fall back
            // gracefully if another URI shape is returned across Beeper versions.
            val messageId = resultUri.getQueryParameter("messageId")
                ?: resultUri.lastPathSegment
                ?: resultUri.toString()
            BeeperResult.Success(messageId)
        } catch (e: SecurityException) {
            Log.w(TAG, "Permission denied while sending Beeper message", e)
            BeeperResult.PermissionDenied
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send Beeper message for roomId=$roomId uri=$uri", e)
            BeeperResult.Error("${e.javaClass.simpleName}: ${e.message ?: "unknown error"}")
        }
    }

    private fun queryChats(uri: Uri): BeeperResult<List<BeeperChat>> {
        return try {
            val cursor = contentResolver.query(uri, null, null, null, null)
                ?: return BeeperResult.ProviderUnavailable
            val chats = cursor.use { c ->
                val result = ArrayList<BeeperChat>()
                while (c.moveToNext()) {
                    val roomId = c.getStringOrNull("roomId") ?: continue
                    result.add(
                        BeeperChat(
                            roomId = roomId,
                            title = c.getStringOrNull("title")?.trim().orEmpty(),
                            messagePreview = c.getStringOrNull("messagePreview")?.trim().orEmpty(),
                            senderEntityId = c.getStringOrNull("senderEntityId"),
                            protocol = c.getStringOrNull("protocol")?.trim()?.ifEmpty { null },
                            isMuted = c.getBooleanOrDefault("isMuted"),
                            unreadCount = c.getIntOrDefault("unreadCount"),
                            timestamp = c.getLongOrDefault("timestamp"),
                            oneToOne = c.getBooleanOrDefault("oneToOne"),
                        )
                    )
                }
                result
            }
            BeeperResult.Success(chats)
        } catch (e: SecurityException) {
            Log.w(TAG, "Permission denied while querying Beeper chats", e)
            BeeperResult.PermissionDenied
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query Beeper chats", e)
            BeeperResult.Error("${e.javaClass.simpleName}: ${e.message ?: "unknown error"}")
        }
    }

    private fun queryContacts(uri: Uri): BeeperResult<List<BeeperContact>> {
        return try {
            val cursor = contentResolver.query(uri, null, null, null, null)
                ?: return BeeperResult.ProviderUnavailable
            val contacts = cursor.use { c ->
                val result = ArrayList<BeeperContact>()
                while (c.moveToNext()) {
                    val id = c.getStringOrNull("id") ?: continue
                    val rawRoomIds = c.getStringOrNull("roomIds").orEmpty()
                    val roomIds = rawRoomIds.split(',')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    result.add(
                        BeeperContact(
                            id = id,
                            roomIds = roomIds,
                            displayName = c.getStringOrNull("displayName")?.trim()?.ifEmpty { null },
                            contactDisplayName = c.getStringOrNull("contactDisplayName")?.trim()?.ifEmpty { null },
                            protocol = c.getStringOrNull("protocol")?.trim()?.ifEmpty { null },
                            itsMe = c.getBooleanOrDefault("itsMe"),
                        )
                    )
                }
                result
            }
            BeeperResult.Success(contacts)
        } catch (e: SecurityException) {
            Log.w(TAG, "Permission denied while querying Beeper contacts", e)
            BeeperResult.PermissionDenied
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query Beeper contacts", e)
            BeeperResult.Error(e.message)
        }
    }

    companion object {
        private const val TAG = "BeeperClient"
        const val AUTHORITY = "com.beeper.api"
        private const val SEARCH_CHATS_LIMIT = 100
        private const val SEARCH_CONTACTS_LIMIT = 50
        private const val MAX_EXTRA_ROOMS_FETCH = 20
        private const val DEFAULT_UNREAD_FETCH_LIMIT = 50
        private const val MAX_UNREAD_FETCH_LIMIT = 250

        /**
         * Computes a `limit` large enough for Beeper's `openAtUnread=true` centered paging window
         * to contain both the `last_read` marker and all [unreadCount] unread messages.
         */
        fun computeUnreadFetchLimit(unreadCount: Int): Int {
            return maxOf(DEFAULT_UNREAD_FETCH_LIMIT, unreadCount.coerceAtLeast(0) * 2 + 10)
                .coerceAtMost(MAX_UNREAD_FETCH_LIMIT)
        }

        /**
         * Extracts all unread messages in chronological order from a window returned by Beeper's
         * `/messages` endpoint. Uses the `last_read` marker when present, falling back to the last
         * [unreadCount] incoming messages when no read marker is in the window.
         */
        fun extractUnreadMessages(
            messages: List<BeeperMessage>,
            unreadCount: Int,
        ): List<BeeperMessage> {
            if (messages.isEmpty()) return emptyList()

            val sorted = messages.sortedBy { it.timestamp }
            val lastReadIndex = sorted.indexOfLast { it.isLastRead }
            if (lastReadIndex >= 0) {
                val afterLastRead = sorted.subList(lastReadIndex + 1, sorted.size)
                    .filter { !it.isDeleted }
                if (afterLastRead.isNotEmpty()) {
                    return afterLastRead
                }
            }

            val nonDeleted = sorted.filter { !it.isDeleted }
            val targetCount = unreadCount.coerceAtLeast(1)
            val incoming = nonDeleted.filter { !it.isSentByMe }
            return if (incoming.isNotEmpty()) {
                incoming.takeLast(targetCount)
            } else {
                nonDeleted.takeLast(targetCount)
            }
        }

        /**
         * Returns `true` if Beeper's Content Provider is installed and resolvable on this device
         * (visible on Android 11+ via Dicio's `QUERY_ALL_PACKAGES` permission).
         */
        fun isProviderAvailable(context: Context): Boolean {
            return context.packageManager.resolveContentProvider(AUTHORITY, 0) != null
        }

        internal fun buildChatsUri(
            limit: Int,
            isUnread: Boolean? = null,
            isArchived: Boolean? = null,
            roomIds: List<String>? = null,
            protocol: String? = null,
        ): Uri {
            val builder = Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("chats")
                .appendQueryParameter("limit", limit.toString())
            if (isUnread != null) {
                builder.appendQueryParameter("isUnread", if (isUnread) "1" else "0")
            }
            if (isArchived != null) {
                builder.appendQueryParameter("isArchived", if (isArchived) "1" else "0")
            }
            if (!roomIds.isNullOrEmpty()) {
                builder.appendQueryParameter("roomIds", roomIds.joinToString(","))
            }
            if (!protocol.isNullOrBlank()) {
                builder.appendQueryParameter("protocol", protocol)
            }
            return builder.build()
        }

        internal fun buildMessagesUri(
            roomId: String,
            openAtUnread: Boolean = false,
            limit: Int = BeeperRepository.DEFAULT_MESSAGES_LIMIT,
        ): Uri {
            val builder = Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("messages")
                .appendQueryParameter("roomIds", roomId)
                .appendQueryParameter("limit", limit.toString())
            if (openAtUnread) {
                builder.appendQueryParameter("openAtUnread", "true")
            }
            return builder.build()
        }

        internal fun buildContactsUri(
            query: String,
            protocol: String? = null,
            limit: Int = SEARCH_CONTACTS_LIMIT,
        ): Uri {
            val builder = Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("contacts")
                .appendQueryParameter("query", query)
                .appendQueryParameter("limit", limit.toString())
            if (!protocol.isNullOrBlank()) {
                builder.appendQueryParameter("protocol", protocol)
            }
            return builder.build()
        }

        internal fun buildSendMessageUri(roomId: String, text: String): Uri {
            // Keep ':' unencoded in roomId (e.g. "!room:beeper.local") to match Beeper's documented
            // insert URI format while still percent-encoding query delimiters and message text.
            val encodedRoomId = Uri.encode(roomId, ":")
            val encodedText = Uri.encode(text)
            return Uri.parse("content://$AUTHORITY/messages?roomId=$encodedRoomId&text=$encodedText")
        }

        /**
         * Normalizes a spoken or user-provided protocol name (e.g. "Whats App", "Signal") into the
         * identifier expected by Beeper's `protocol` query parameter. Returns `null` when no filter
         * should be applied (e.g. blank or "beeper").
         */
        fun normalizeProtocol(raw: String?): String? {
            val cleaned = raw?.trim()?.lowercase(Locale.ROOT)
                ?.replace(Regex("[^a-z0-9]"), "")
                ?: return null
            if (cleaned.isEmpty() || cleaned == "beeper") {
                return null
            }
            return when (cleaned) {
                "whatsapp", "wa" -> "whatsapp"
                "telegram", "tg" -> "telegram"
                "signal" -> "signal"
                "instagram", "insta", "ig" -> "instagram"
                "facebook", "messenger", "fbmessenger", "facebookmessenger" -> "facebook"
                "discord" -> "discord"
                "slack" -> "slack"
                "imessage" -> "imessage"
                "sms", "androidsms", "googlemessages", "texts" -> "androidsms"
                "linkedin" -> "linkedin"
                "twitter", "x" -> "twitter"
                "googlechat", "gchat" -> "googlechat"
                "matrix" -> "matrix"
                else -> cleaned
            }
        }

        /** Formats an internal Beeper protocol id (e.g. `"androidsms"`) for UI and TTS output. */
        fun formatProtocolDisplayName(protocol: String?): String? {
            val trimmed = protocol?.trim()?.ifEmpty { null } ?: return null
            return when (trimmed.lowercase(Locale.ROOT)) {
                "whatsapp" -> "WhatsApp"
                "telegram" -> "Telegram"
                "signal" -> "Signal"
                "instagram" -> "Instagram"
                "facebook", "meta" -> "Messenger"
                "discord" -> "Discord"
                "slack" -> "Slack"
                "imessage" -> "iMessage"
                "androidsms", "sms" -> "SMS"
                "linkedin" -> "LinkedIn"
                "twitter" -> "X"
                "googlechat" -> "Google Chat"
                "matrix" -> "Matrix"
                "beeper" -> "Beeper"
                else -> trimmed.replaceFirstChar { it.titlecase(Locale.ROOT) }
            }
        }

        /**
         * Ranks Beeper chats matching [query] using fuzzy contact string distance on both chat
         * titles and linked non-self contact display names.
         */
        fun rankMatchingChats(
            query: String,
            chats: List<BeeperChat>,
            contacts: List<BeeperContact> = emptyList(),
        ): List<RankedBeeperChat> {
            val trimmedQuery = query.trim()
            if (trimmedQuery.isEmpty()) {
                return emptyList()
            }

            val contactNamesByRoom = HashMap<String, MutableList<String>>()
            for (contact in contacts) {
                if (contact.itsMe) continue
                val names = listOfNotNull(contact.displayName, contact.contactDisplayName)
                    .filter { it.isNotBlank() }
                if (names.isEmpty()) continue
                for (roomId in contact.roomIds) {
                    contactNamesByRoom.getOrPut(roomId) { ArrayList() }.addAll(names)
                }
            }

            val ranked = ArrayList<RankedBeeperChat>()
            for (chat in chats) {
                val candidateNames = ArrayList<String>()
                if (chat.title.isNotBlank()) {
                    candidateNames.add(chat.title)
                }
                contactNamesByRoom[chat.roomId]?.let { candidateNames.addAll(it) }
                if (candidateNames.isEmpty()) continue

                val bestDistance = candidateNames.minOf { name ->
                    StringUtils.contactStringDistance(name, trimmedQuery)
                }
                val isExact = candidateNames.any { name ->
                    name.equals(trimmedQuery, ignoreCase = true)
                }
                // contactStringDistance returns negative values for matches (more negative = better)
                // and >= 0 for non-matches.
                if (bestDistance < 0) {
                    ranked.add(
                        RankedBeeperChat(
                            chat = chat,
                            distance = bestDistance,
                            isExactMatch = isExact,
                        )
                    )
                }
            }

            // Sort priority: best fuzzy distance -> exact name match -> 1:1 DM over group -> newest.
            ranked.sortWith(
                compareBy<RankedBeeperChat> { it.distance }
                    .thenByDescending { it.isExactMatch }
                    .thenByDescending { it.chat.oneToOne }
                    .thenByDescending { it.chat.timestamp }
            )
            return ranked
        }

        /**
         * Returns the single unambiguously matched chat if [ranked] has a clear winner, or `null`
         * if the user should disambiguate between candidates (e.g., same contact on multiple
         * networks or close distance ties).
         */
        fun selectUnambiguousChat(ranked: List<RankedBeeperChat>): BeeperChat? {
            if (ranked.isEmpty()) return null
            if (ranked.size == 1) return ranked[0].chat

            val first = ranked[0]
            val second = ranked[1]
            // Require either a strong fuzzy lead (distance < -3 and at least 3 points ahead of the
            // runner-up) or a unique exact match; identical names across networks tie and return null.
            val clearlyBetterDistance = second.distance - 2 > first.distance
            val onlyFirstExact = first.isExactMatch && !second.isExactMatch
            return if ((first.distance < -3 && clearlyBetterDistance) || onlyFirstExact) {
                first.chat
            } else {
                null
            }
        }
    }
}

// Defensive Cursor helpers: Beeper's experimental Content Provider may omit optional columns
// (e.g. `last_read` when `openAtUnread` is false) or encode booleans as 0/1 ints or strings.
private fun Cursor.getStringOrNull(columnName: String): String? {
    val idx = getColumnIndex(columnName)
    if (idx < 0 || isNull(idx)) return null
    return getString(idx)
}

private fun Cursor.getIntOrDefault(columnName: String, default: Int = 0): Int {
    val idx = getColumnIndex(columnName)
    if (idx < 0 || isNull(idx)) return default
    return getInt(idx)
}

private fun Cursor.getLongOrDefault(columnName: String, default: Long = 0L): Long {
    val idx = getColumnIndex(columnName)
    if (idx < 0 || isNull(idx)) return default
    return getLong(idx)
}

private fun Cursor.getBooleanOrDefault(columnName: String, default: Boolean = false): Boolean {
    val idx = getColumnIndex(columnName)
    if (idx < 0 || isNull(idx)) return default
    return when (getType(idx)) {
        Cursor.FIELD_TYPE_INTEGER -> getInt(idx) != 0
        Cursor.FIELD_TYPE_STRING -> {
            val v = getString(idx)?.trim()?.lowercase(Locale.ROOT)
            v == "true" || v == "1"
        }
        else -> default
    }
}
