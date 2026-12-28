package org.stypox.dicio.skills.translation

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import com.google.protobuf.InvalidProtocolBufferException
import org.stypox.dicio.skills.translate.TranslateService
import java.io.InputStream
import java.io.OutputStream

object SkillSettingsTranslationSerializer : Serializer<SkillSettingsTranslation> {
    const val DEFAULT_API_LINGVA_URL = "https://lingva.ml/api/v1"
    const val DEFAULT_API_MOZHI_URL = "https://mozhi.pussthecat.org/api/translate"

    fun getDefaultApiUrl(service: TranslateService): String =
        when (service) {
            TranslateService.SERVICE_LINGVA -> DEFAULT_API_LINGVA_URL
            TranslateService.SERVICE_MOZHI,
            TranslateService.UNRECOGNIZED -> DEFAULT_API_MOZHI_URL
        }
    override val defaultValue: SkillSettingsTranslation =
        SkillSettingsTranslation.newBuilder()
            .setTranslateService(TranslateService.SERVICE_MOZHI)
            .setApiUrl(getDefaultApiUrl(TranslateService.SERVICE_MOZHI))
            .build()

    override suspend fun readFrom(input: InputStream): SkillSettingsTranslation {
        try {
            return SkillSettingsTranslation.parseFrom(input)
        } catch (exception: InvalidProtocolBufferException) {
            throw CorruptionException("Cannot read proto", exception)
        }
    }

    override suspend fun writeTo(t: SkillSettingsTranslation, output: OutputStream) {
        t.writeTo(output)
    }
}
