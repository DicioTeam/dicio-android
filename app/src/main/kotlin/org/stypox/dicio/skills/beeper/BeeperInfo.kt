package org.stypox.dicio.skills.beeper

import android.content.Context
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import org.dicio.skill.context.SkillContext
import org.dicio.skill.skill.Permission
import org.dicio.skill.skill.Skill
import org.dicio.skill.skill.SkillInfo
import org.stypox.dicio.R
import org.stypox.dicio.sentences.Sentences
import org.stypox.dicio.util.PERMISSION_BEEPER_READ
import org.stypox.dicio.util.PERMISSION_BEEPER_SEND

/**
 * Skill metadata and factory for the Beeper integration.
 *
 * Declares Beeper's custom runtime permissions (`READ_PERMISSION` and `SEND_PERMISSION`) so Dicio
 * prompts the user to grant them before executing the skill.
 */
object BeeperInfo : SkillInfo("beeper") {
    override fun name(context: Context) =
        context.getString(R.string.skill_name_beeper)

    override fun sentenceExample(context: Context) =
        context.getString(R.string.skill_sentence_example_beeper)

    @Composable
    override fun icon() =
        rememberVectorPainter(Icons.AutoMirrored.Filled.Chat)

    override val neededPermissions: List<Permission> =
        listOf(PERMISSION_BEEPER_READ, PERMISSION_BEEPER_SEND)

    override fun build(ctx: SkillContext): Skill<*>? {
        val data = Sentences.Beeper[ctx.sentencesLanguage] ?: return null
        val yesNoData = Sentences.UtilYesNo[ctx.sentencesLanguage] ?: return null
        // Disable the skill when Beeper is not installed (or its Content Provider is unavailable)
        // so Dicio does not prompt for third-party permissions that Android cannot grant.
        if (!BeeperContentProviderClient.isProviderAvailable(ctx.android)) {
            return null
        }
        return BeeperSkill(
            correspondingSkillInfo = BeeperInfo,
            data = data,
            yesNoData = yesNoData,
            repository = BeeperContentProviderClient(ctx.android),
        )
    }
}
