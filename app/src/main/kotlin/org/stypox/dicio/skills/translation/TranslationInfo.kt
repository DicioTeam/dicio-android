package org.stypox.dicio.skills.translation

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Language
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStore
import androidx.datastore.migrations.SharedPreferencesMigration
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillInfo
import org.stypox.dicio.R
import org.stypox.dicio.sentences.Sentences
import org.stypox.dicio.settings.ui.ListSetting
import org.stypox.dicio.settings.ui.StringSetting
import org.stypox.dicio.skills.translate.TranslateService
import org.stypox.dicio.util.LocaleUtils

object TranslationInfo : SkillInfo("translation") {
    override fun name(context: Context) =
        context.getString(R.string.skill_name_translation)

    override fun sentenceExample(context: Context) =
        context.getString(R.string.skill_sentence_example_translation)

    @Composable
    override fun icon() =
        rememberVectorPainter(Icons.Default.Language)

    override fun build(ctx: SkillContext): Skill<*>? {
        val data = Sentences.Translation[ctx.sentencesLanguage] ?: return null
        val prefs = runBlocking {
            ctx.android.translationDataStore.data.first()
        }
        if (!LocaleUtils.isLocaleSupported(ctx.locale, TranslationSkill.getSupportedLocales(prefs.translateService)))
            return null
        return TranslationSkill(TranslationInfo, data)
    }
    internal val Context.translationDataStore by dataStore(
        fileName = "skill_settings_Translation.pb",
        serializer = SkillSettingsTranslationSerializer,
        corruptionHandler = ReplaceFileCorruptionHandler {
            SkillSettingsTranslationSerializer.defaultValue
        },
        produceMigrations = { context ->
            listOf(
                SharedPreferencesMigration(
                    context,
                    context.packageName + "_preferences",
                ) { _, skillSettingsTranslation ->
                    skillSettingsTranslation.toBuilder()
                        .setTranslateService(TranslateService.SERVICE_MOZHI)
                        .setApiUrl(SkillSettingsTranslationSerializer
                            .getDefaultApiUrl(TranslateService.SERVICE_MOZHI)
                        )
                        .build()
                }
            )
        },
    )
    override val renderSettings: @Composable () -> Unit get() = @Composable {
        val dataStore = LocalContext.current.translationDataStore
        val data by dataStore.data.collectAsState(SkillSettingsTranslationSerializer.defaultValue)
        val scope = rememberCoroutineScope()
        ListSetting(
            title = stringResource(R.string.pref_translation_service),
            descriptionForDialog = stringResource(R.string.pref_translation_service_description),
            possibleValues = listOf(
                ListSetting.Value(
                    value = TranslateService.SERVICE_MOZHI,
                    name = stringResource(R.string.pref_translation_service_mozhi)
                ),
                ListSetting.Value(
                    value = TranslateService.SERVICE_LINGVA,
                    name = stringResource(R.string.pref_translation_service_lingva)
                ),
            )
        ).Render(
            value = when (val translateService = data.translateService) {
                TranslateService.UNRECOGNIZED -> TranslateService.SERVICE_MOZHI
                else -> translateService
            },
            onValueChange = { translateService ->
                scope.launch {
                    dataStore.updateData { skillSettingsTranslation ->
                        skillSettingsTranslation.toBuilder()
                            .setTranslateService(translateService)
                            .setApiUrl(SkillSettingsTranslationSerializer.getDefaultApiUrl(translateService))
                            .build()
                    }
                }
            },
        )
        val serviceName = when (data.translateService) {
            TranslateService.SERVICE_MOZHI -> stringResource(R.string.pref_translation_service_mozhi)
            TranslateService.SERVICE_LINGVA -> stringResource(R.string.pref_translation_service_lingva)
            TranslateService.UNRECOGNIZED -> stringResource(R.string.pref_translation_service_mozhi)
        }
        Column {
            StringSetting(
                title = stringResource(R.string.pref_translation_api, serviceName),
                description = if (data.translateService == TranslateService.SERVICE_LINGVA) {
                    stringResource(R.string.pref_translation_api_lingva_description)
                } else {
                    stringResource(R.string.pref_translation_api_mozhi_description)
                }
            ).Render(
                value = data.apiUrl.ifBlank {
                    SkillSettingsTranslationSerializer.getDefaultApiUrl(data.translateService)
                },
                onValueChange = { apiUrl ->
                    scope.launch {
                        dataStore.updateData { settings ->
                            settings.toBuilder()
                                .setApiUrl(
                                    apiUrl.ifBlank {
                                        SkillSettingsTranslationSerializer.getDefaultApiUrl(data.translateService)
                                    }
                                )
                                .build()
                        }
                    }
                },
            )
        }
    }
}
