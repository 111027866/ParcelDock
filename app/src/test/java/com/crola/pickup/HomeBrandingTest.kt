package com.crola.pickup

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.crola.pickup.ui.home.HomeTopBar
import com.crola.pickup.ui.theme.PickupTheme
import com.crola.pickup.ui.theme.Tokens
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Render only the public header with a synthetic count. No app data or phone connection. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "sw411dp-w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HomeBrandingTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun headerRendersFullColorArtwork() {
        Robolectric.buildActivity(ComponentActivity::class.java).setup().use { activity ->
            activity.get().setContent {
                PickupTheme(darkTheme = true) {
                    Box(Modifier.testTag("header").background(Tokens.colors.paper).padding(vertical = 10.dp)) {
                        HomeTopBar(0, 1, false, false, {}, {})
                    }
                }
            }
            ui.onNodeWithText("取件码").assertIsDisplayed()
            val bounds = ui.onNodeWithTag("header").fetchSemanticsNode().boundsInRoot
            // Draw the isolated Compose host, avoiding a PixelCopy request to a simulated window.
            val bitmap = ui.runOnIdle {
                val host = activity.get().findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                Bitmap.createBitmap(bounds.width.toInt(), bounds.height.toInt(), Bitmap.Config.ARGB_8888).also {
                    val canvas = Canvas(it)
                    canvas.translate(-bounds.left, -bounds.top)
                    host.draw(canvas)
                }
            }
            System.getProperty("parceldock.headerPreview")?.let { output ->
                java.io.File(output).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            val colors = mutableSetOf<Int>()
            for (x in 0 until bitmap.width / 7) for (y in 0 until bitmap.height) {
                val color = bitmap.getPixel(x, y)
                if (android.graphics.Color.blue(color) - android.graphics.Color.red(color) > 25) colors.add(color)
            }
            assertTrue("Header should contain the blue highlights of the launcher artwork", colors.size > 40)
        }
    }
}
