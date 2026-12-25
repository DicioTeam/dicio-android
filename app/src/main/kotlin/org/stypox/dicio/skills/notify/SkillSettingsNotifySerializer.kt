package org.stypox.dicio.skills.notify

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import com.google.protobuf.InvalidProtocolBufferException
import java.io.InputStream
import java.io.OutputStream

/**
 * Proto DataStore [Serializer] for [SkillSettingsNotify].
 */
object SkillSettingsNotifySerializer : Serializer<SkillSettingsNotify> {
    // Default to asking whether the user wants to reply after reading notifications;
    // users can turn this off in Settings -> Skills -> Notify.
    override val defaultValue: SkillSettingsNotify = SkillSettingsNotify.getDefaultInstance()
        .toBuilder()
        .setAskToReply(true)
        .build()

    override suspend fun readFrom(input: InputStream): SkillSettingsNotify {
        try {
            return SkillSettingsNotify.parseFrom(input)
        } catch (exception: InvalidProtocolBufferException) {
            throw CorruptionException("Cannot read proto", exception)
        }
    }

    override suspend fun writeTo(t: SkillSettingsNotify, output: OutputStream) {
        t.writeTo(output)
    }
}
