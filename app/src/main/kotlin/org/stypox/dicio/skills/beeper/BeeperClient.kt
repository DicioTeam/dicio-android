package org.stypox.dicio.skills.beeper

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stypox.dicio.util.StringUtils
import java.util.Locale

/** A chat/room row returned by Beeper's `/chats` Content Provider endpoint. */
data class BeeperChat(
    val roomId: String,
    val title: String,
    val messagePreview: String,
    val protocol: String?,
    val unreadCount: Int,
    val timestamp: Long,
    val oneToOne: Boolean,
) {
    val displayTitle: String
        get() = title.ifBlank { roomId }
}

/**
 * A message row returned by Beeper's `/messages` endpoint.
 *
 * [isLastRead] is only populated when queried with `openAtUnread=true`, marking the boundary
 * between already-read and unread messages in the paging window.
 */
data class BeeperMessage(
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
    val roomIds: List<String>,
    val displayName: String?,
    val contactDisplayName: String?,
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
    suspend fun getUnreadChats(protocol: String? = null): BeeperResult<List<BeeperChat>>
    suspend fun findMatchingChats(query: String): BeeperResult<List<RankedBeeperChat>>
    suspend fun getMessages(
        roomId: String,
        openAtUnread: Boolean = false,
        limit: Int = DEFAULT_MESSAGES_LIMIT,
    ): BeeperResult<List<BeeperMessage>>
    suspend fun sendMessage(roomId: String, text: String): BeeperResult<Unit>

    companion object {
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : BeeperRepository {

    private val contentResolver: ContentResolver
        get() = context.contentResolver

    override suspend fun getUnreadChats(protocol: String?): BeeperResult<List<BeeperChat>> =
        withContext(ioDispatcher) {
            queryChats(
                buildChatsUri(
                    limit = UNREAD_CHATS_LIMIT,
                    isUnread = true,
                    isArchived = false,
                    protocol = protocol,
                )
            )
        }

    override suspend fun findMatchingChats(query: String): BeeperResult<List<RankedBeeperChat>> =
        withContext(ioDispatcher) {
            val chatsResult = queryChats(
                buildChatsUri(
                    limit = SEARCH_CHATS_LIMIT,
                    isArchived = false,
                )
            )
            val chats = when (chatsResult) {
                is BeeperResult.Success -> chatsResult.data
                is BeeperResult.ProviderUnavailable -> return@withContext chatsResult
                is BeeperResult.PermissionDenied -> return@withContext chatsResult
                is BeeperResult.Error -> return@withContext chatsResult
            }

            // Combine recent chats with FTS5 contact search so we can also find:
            // 1) chats titled with a phone number/handle whose contact displayName matches the query,
            // 2) older chats outside the top SEARCH_CHATS_LIMIT recent rooms.
            val contacts = queryContacts(buildContactsUri(query))

            val chatsByRoomId = chats.associateByTo(LinkedHashMap()) { it.roomId }
            val missingRoomIds = contacts
                .flatMap { it.roomIds }
                .filter { it.isNotBlank() && it !in chatsByRoomId }
                .distinct()
                .take(MAX_EXTRA_ROOMS_FETCH)

            // Backfill chat metadata for non-archived rooms discovered only via /contacts.
            if (missingRoomIds.isNotEmpty()) {
                val extraChatsResult = queryChats(
                    buildChatsUri(
                        limit = missingRoomIds.size,
                        isArchived = false,
                        roomIds = missingRoomIds,
                    )
                )
                if (extraChatsResult is BeeperResult.Success) {
                    for (chat in extraChatsResult.data) {
                        chatsByRoomId.putIfAbsent(chat.roomId, chat)
                    }
                }
            }

            BeeperResult.Success(
                rankMatchingChats(
                    query = query,
                    chats = chatsByRoomId.values.toList(),
                    contacts = contacts,
                )
            )
        }

    override suspend fun getMessages(
        roomId: String,
        openAtUnread: Boolean,
        limit: Int,
    ): BeeperResult<List<BeeperMessage>> = withContext(ioDispatcher) {
        queryCursor(
            uri = buildMessagesUri(roomId = roomId, openAtUnread = openAtUnread, limit = limit),
            label = "messages",
        ) { c ->
            val isDeleted = c.getBooleanOrDefault("isDeleted")
            val isLastRead = openAtUnread && c.getBooleanOrDefault("last_read")
            // Keep a deleted row only when it carries the `last_read` marker so
            // extractUnreadMessages() still knows where the unread slice begins.
            if (isDeleted && !isLastRead) {
                null
            } else {
                BeeperMessage(
                    timestamp = c.getLongOrDefault("timestamp"),
                    isSentByMe = c.getBooleanOrDefault("isSentByMe"),
                    isDeleted = isDeleted,
                    type = c.getStringOrNull("type"),
                    textContent = c.getStringOrNull("text_content"),
                    displayName = c.getStringOrNull("displayName"),
                    isLastRead = isLastRead,
                )
            }
        }
    }

    override suspend fun sendMessage(roomId: String, text: String): BeeperResult<Unit> =
        withContext(ioDispatcher) {
            val uri = buildSendMessageUri(roomId = roomId, text = text)
            try {
                // Pass an empty ContentValues rather than null to avoid Android Binder NPE in
                // ContentValues.writeToParcel() when invoking ContentResolver.insert().
                val resultUri = contentResolver.insert(uri, ContentValues())
                if (resultUri == null) {
                    if (!isProviderAvailable(context)) {
                        return@withContext BeeperResult.ProviderUnavailable
                    }
                    Log.w(TAG, "Beeper insert returned null for roomId=$roomId")
                    return@withContext BeeperResult.Error("Beeper rejected the message (insert returned null)")
                }
                BeeperResult.Success(Unit)
            } catch (e: SecurityException) {
                Log.w(TAG, "Permission denied while sending Beeper message", e)
                BeeperResult.PermissionDenied
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send Beeper message for roomId=$roomId", e)
                BeeperResult.Error("${e.javaClass.simpleName}: ${e.message ?: "unknown error"}")
            }
        }

    private fun queryChats(uri: Uri): BeeperResult<List<BeeperChat>> {
        return queryCursor(uri = uri, label = "chats") { c ->
            val roomId = c.getStringOrNull("roomId") ?: return@queryCursor null
            BeeperChat(
                roomId = roomId,
                title = c.getStringOrNull("title")?.trim().orEmpty(),
                messagePreview = c.getStringOrNull("messagePreview")?.trim().orEmpty(),
                protocol = c.getStringOrNull("protocol")?.trim()?.ifEmpty { null },
                unreadCount = c.getIntOrDefault("unreadCount"),
                timestamp = c.getLongOrDefault("timestamp"),
                oneToOne = c.getBooleanOrDefault("oneToOne"),
            )
        }
    }

    private fun queryContacts(uri: Uri): List<BeeperContact> {
        val result = queryCursor(uri = uri, label = "contacts") { c ->
            // Exclude self-contacts (`itsMe`) because they belong to every room the user is in.
            if (c.getBooleanOrDefault("itsMe")) return@queryCursor null
            val rawRoomIds = c.getStringOrNull("roomIds").orEmpty()
            val roomIds = rawRoomIds.split(',')
                .mapNotNull { it.trim().ifEmpty { null } }
            BeeperContact(
                roomIds = roomIds,
                displayName = c.getStringOrNull("displayName")?.trim()?.ifEmpty { null },
                contactDisplayName = c.getStringOrNull("contactDisplayName")?.trim()?.ifEmpty { null },
                itsMe = false,
            )
        }
        return (result as? BeeperResult.Success)?.data ?: emptyList()
    }

    private inline fun <T> queryCursor(
        uri: Uri,
        label: String,
        parseRow: (Cursor) -> T?,
    ): BeeperResult<List<T>> {
        return try {
            val cursor = contentResolver.query(uri, null, null, null, null)
                ?: return BeeperResult.ProviderUnavailable
            val rows = cursor.use { c ->
                val result = ArrayList<T>()
                while (c.moveToNext()) {
                    parseRow(c)?.let { result.add(it) }
                }
                result
            }
            BeeperResult.Success(rows)
        } catch (e: SecurityException) {
            Log.w(TAG, "Permission denied while querying Beeper $label", e)
            BeeperResult.PermissionDenied
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query Beeper $label", e)
            BeeperResult.Error("${e.javaClass.simpleName}: ${e.message ?: "unknown error"}")
        }
    }

    companion object {
        private const val TAG = "BeeperClient"
        private const val AUTHORITY = "com.beeper.api"
        private const val UNREAD_CHATS_LIMIT = 50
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
            return maxOf(DEFAULT_UNREAD_FETCH_LIMIT, (unreadCount.coerceAtLeast(0) * 2) + 10)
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

        private fun buildChatsUri(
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

        private fun buildMessagesUri(
            roomId: String,
            openAtUnread: Boolean,
            limit: Int,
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

        private fun buildContactsUri(query: String): Uri {
            return Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("contacts")
                .appendQueryParameter("query", query)
                .appendQueryParameter("limit", SEARCH_CONTACTS_LIMIT.toString())
                .build()
        }

        private fun buildSendMessageUri(roomId: String, text: String): Uri {
            // Keep ':' unencoded in roomId (e.g. "!room:beeper.local") to match Beeper's documented
            // insert URI format while still percent-encoding query delimiters and message text.
            val encodedRoomId = Uri.encode(roomId, ":")
            val encodedText = Uri.encode(text)
            return "content://$AUTHORITY/messages?roomId=$encodedRoomId&text=$encodedText".toUri()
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
                "instagram", "insta", "ig" -> "instagram"
                "facebook", "messenger", "fbmessenger", "facebookmessenger" -> "facebook"
                "sms", "androidsms", "googlemessages", "texts" -> "androidsms"
                "twitter", "x" -> "twitter"
                "googlechat", "gchat" -> "googlechat"
                else -> cleaned
            }
        }

        /** Formats an internal Beeper protocol id (e.g. `"androidsms"`) for UI and TTS output. */
        fun formatProtocolDisplayName(protocol: String?): String? {
            val lowered = protocol?.trim()?.ifEmpty { null }?.lowercase(Locale.ROOT) ?: return null
            return when (lowered) {
                "whatsapp" -> "WhatsApp"
                "facebook", "meta" -> "Messenger"
                "imessage" -> "iMessage"
                "androidsms", "sms" -> "SMS"
                "linkedin" -> "LinkedIn"
                "twitter" -> "X"
                "googlechat" -> "Google Chat"
                else -> lowered.replaceFirstChar { it.titlecase(Locale.ROOT) }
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
                // Only attach contact names to 1:1 DMs; otherwise a contact's name would attach to
                // every group chat they participate in and tie with their 1:1 DM.
                if (chat.oneToOne) {
                    contactNamesByRoom[chat.roomId]?.let { candidateNames.addAll(it) }
                }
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
