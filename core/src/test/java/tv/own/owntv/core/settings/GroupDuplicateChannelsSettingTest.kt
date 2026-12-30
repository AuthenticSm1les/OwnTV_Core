package tv.own.owntv.core.settings

import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import tv.own.owntv.core.i18n.LocaleStore

/** Logical channel grouping is opt-in: off until the user turns it on. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GroupDuplicateChannelsSettingTest {

    @Test
    fun `group duplicate channels defaults off and persists the opt-in`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val settings = SettingsRepository(context, LocaleStore(context.getSharedPreferences("locale", 0), null))
        context.dataStore.edit { it.remove(SettingsRepository.Keys.GROUP_DUPLICATE_CHANNELS) }
        assertEquals(false, settings.groupDuplicateChannels.first())
        settings.setGroupDuplicateChannels(true)
        assertEquals(true, settings.groupDuplicateChannels.first())
        settings.setGroupDuplicateChannels(false)
    }
}
