package io.github.felixclements.ownwave

import android.app.UiModeManager
import android.os.Build
import androidx.core.view.WindowCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The app is always dark, so the icons of the status bar and the navigation bar are light, also when
 * the theme of the phone is light. Manual only, like [AutoBrowseSmokeTest]. It needs no sign-in.
 */
@RunWith(AndroidJUnit4::class)
class BarsSmokeTest {
    private val modes = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(UiModeManager::class.java)

    @After fun reset() {
        if (Build.VERSION.SDK_INT >= 31) modes.setApplicationNightMode(UiModeManager.MODE_NIGHT_AUTO)
    }

    @Test fun iconsAreLightInTheLightTheme() = iconsAreLight(UiModeManager.MODE_NIGHT_NO)

    @Test fun iconsAreLightInTheDarkTheme() = iconsAreLight(UiModeManager.MODE_NIGHT_YES)

    private fun iconsAreLight(mode: Int) {
        assumeTrue("An app has a theme of its own since Android 12", Build.VERSION.SDK_INT >= 31)
        modes.setApplicationNightMode(mode)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity {
                val bars = WindowCompat.getInsetsController(it.window, it.window.decorView)
                assertFalse("status bar", bars.isAppearanceLightStatusBars)
                assertFalse("navigation bar", bars.isAppearanceLightNavigationBars)
            }
        }
    }
}
