package com.victorpolitakis.pesto.ui.intro

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.victorpolitakis.pesto.R
import com.victorpolitakis.pesto.ui.assertAccessible
import com.victorpolitakis.pesto.ui.assertLayout
import com.victorpolitakis.pesto.ui.theme.PestoTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.GraphicsMode

/**
 * The startup intro (MainActivity shows it until MainViewModel.introVisible turns false):
 * the Pesto name on the launcher background, filling the screen, with nothing to press and
 * nothing that fails the contrast and semantics checks.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IntroScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun show() {
        rule.setContent {
            PestoTheme {
                IntroScreen()
            }
        }
    }

    @Test
    fun `the intro renders its screen tag with the Pesto name`() {
        show()
        rule.onNodeWithTag("screen_intro").assertIsDisplayed()
        rule.onNodeWithText(rule.activity.getString(R.string.app_name)).assertIsDisplayed().assertTextEquals("Pesto")
    }

    @Test
    fun `the intro covers the whole screen, with the name in the middle`() {
        show()
        val screen = rule.onRoot().getUnclippedBoundsInRoot()
        val intro = rule.onNodeWithTag("screen_intro").getUnclippedBoundsInRoot()
        assertEquals(screen.left.value, intro.left.value, 1f)
        assertEquals(screen.top.value, intro.top.value, 1f)
        assertEquals(screen.right.value, intro.right.value, 1f)
        assertEquals(screen.bottom.value, intro.bottom.value, 1f)

        val name = rule.onNodeWithText("Pesto").getUnclippedBoundsInRoot()
        assertEquals("the name is centered", (screen.left + screen.right).value / 2, (name.left + name.right).value / 2, 1f)
        assertTrue("the name is inside the screen", name.top > screen.top && name.bottom < screen.bottom)
    }

    @Test
    fun `the intro has nothing to press - it goes away on its own`() {
        show()
        val controls = rule.onAllNodes(hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals("no controls on the intro", 0, controls.size)
    }

    @Test
    fun `levels 2 and 3 - layout and accessibility, contrast and semantics clean`() {
        show()
        rule.assertLayout()
        rule.assertAccessible()
    }
}