package org.stypox.dicio.skills.notify

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStore
import kotlinx.coroutines.launch
import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.Permission
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillInfo
import org.stypox.dicio.R
import org.stypox.dicio.sentences.Sentences
import org.stypox.dicio.settings.ui.BooleanSetting
import org.stypox.dicio.util.PERMISSION_NOTIFICATION_LISTENER

object NotifyInfo : SkillInfo("notify") {
    override fun name(context: Context) =
        context.getString(R.string.skill_name_notify)

    override fun sentenceExample(context: Context): String =
        context.getString(R.string.skill_sentence_example_notify)

    @Composable
    override fun icon() =
        rememberVectorPainter(Icons.Default.NotificationsActive)

    override val neededPermissions: List<Permission> =
        listOf(PERMISSION_NOTIFICATION_LISTENER)

    override fun build(ctx: SkillContext): Skill<*>? {
        val data = Sentences.Notify[ctx.sentencesLanguage] ?: return null
        val yesNoData = Sentences.UtilYesNo[ctx.sentencesLanguage]
        return NotifySkill(NotifyInfo, data, yesNoData)
    }

    // Skill-scoped Proto DataStore storing user preferences for Notify (mirrors WeatherInfo).
    internal val Context.notifyDataStore by dataStore(
        fileName = "skill_settings_notify.pb",
        serializer = SkillSettingsNotifySerializer,
        corruptionHandler = ReplaceFileCorruptionHandler {
            SkillSettingsNotifySerializer.defaultValue
        },
    )

    // Exposed in Settings -> Skills -> Notify so the user can choose whether Dicio asks to reply
    // automatically after reading notifications aloud.
    override val renderSettings: @Composable () -> Unit
        get() = @Composable {
            val dataStore = LocalContext.current.notifyDataStore
            val data by dataStore.data.collectAsState(SkillSettingsNotifySerializer.defaultValue)
            val scope = rememberCoroutineScope()

            Column {
                BooleanSetting(
                    title = stringResource(R.string.pref_notify_ask_to_reply),
                    icon = Icons.AutoMirrored.Filled.Reply,
                    descriptionOn = stringResource(R.string.pref_notify_ask_to_reply_description_on),
                    descriptionOff = stringResource(R.string.pref_notify_ask_to_reply_description_off),
                ).Render(
                    value = data.askToReply,
                    onValueChange = { askToReply ->
                        scope.launch {
                            dataStore.updateData { settings ->
                                settings.toBuilder()
                                    .setAskToReply(askToReply)
                                    .build()
                            }
                        }
                    },
                )
            }
        }
}
