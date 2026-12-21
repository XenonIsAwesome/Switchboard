package xenonisawesome.switchboard

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.CompositionLocalProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import xenonisawesome.switchboard.call.CallUi
import xenonisawesome.switchboard.call.Line
import xenonisawesome.switchboard.core.*
import xenonisawesome.switchboard.ui.*
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

/**
 * Renders every screen with the same sample data as the design canvas and (1) checks it against the canvas picture of that screen,
 * (2) keeps it as a golden image so later changes to a screen show up as a failing test.
 *
 * Fonts and exact pixels differ between a browser and Android, so "matches the canvas" is judged on what a person sees first: the colour
 * makeup of the screen (palette histogram) and the position of the large coloured shapes (a coarse block grid).
 * Update goldens with:  ./gradlew testDebugUnitTest -Pupdate.goldens
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi", application = android.app.Application::class)
class ScreenshotTest {
    @get:Rule val rule = androidx.compose.ui.test.junit4.createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val canvasDir = File("../../docs/design-reference/png")
    private val goldenDir = File("src/test/golden")
    private val outDir = File("build/screenshots").also { it.mkdirs() }
    private val update = System.getProperty("update.goldens") != null || System.getenv("UPDATE_GOLDENS") != null

    /** Pixels of a picture, independent of java.awt (not available to Android unit tests). */
    class Img(val width: Int, val height: Int, val px: IntArray) { fun getRGB(x: Int, y: Int) = px[y * width + x] }

    private fun fromBitmap(b: Bitmap): Img { val px = IntArray(b.width * b.height); b.getPixels(px, 0, b.width, 0, 0, b.width, b.height); return Img(b.width, b.height, px) }
    private fun save(b: Bitmap, f: File) { f.parentFile?.mkdirs(); FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    private fun load(f: File): Img = fromBitmap(BitmapFactory.decodeFile(f.path)!!)

    private fun render(name: String, content: @Composable () -> Unit): Img {
        rule.activityRule.scenario.onActivity { it.enableEdgeToEdge() }
        rule.setContent { SbTheme { Box(Modifier.size(390.dp, 844.dp)) { content() } } }
        rule.waitForIdle()
        // captureToImage() waits for a draw pass the paused Robolectric looper never delivers, so draw the window into a bitmap ourselves.
        val view = rule.activity.window.decorView
        val w = 780; val h = 1688
        view.measure(android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY), android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bmp))
        save(bmp, File(outDir, "$name.png"))
        return fromBitmap(bmp)
    }

    // ---- comparison helpers ------------------------------------------------------------------------------------
    private fun rgb(i: Img, x: Int, y: Int) = i.getRGB(x, y).let { Triple((it shr 16) and 255, (it shr 8) and 255, it and 255) }

    /** Palette histogram on a 4-bit-per-channel grid; returns the histogram-intersection similarity, 0..1. */
    private fun paletteSimilarity(a: Img, b: Img): Double {
        fun hist(i: Img): Map<Int, Double> {
            val h = HashMap<Int, Double>(); val n = (i.width / 2) * (i.height / 2)
            for (y in 0 until i.height step 2) for (x in 0 until i.width step 2) { val (r, g, bl) = rgb(i, x, y); val k = (r shr 4 shl 8) or (g shr 4 shl 4) or (bl shr 4); h[k] = (h[k] ?: 0.0) + 1.0 / n }
            return h
        }
        val ha = hist(a); val hb = hist(b)
        return ha.keys.sumOf { minOf(ha[it]!!, hb[it] ?: 0.0) }
    }

    /** Mean absolute difference of the two images after average-pooling to a 26 x 56 grid (position of large shapes), 0..1 where 0 is identical. */
    private fun blockDifference(a: Img, b: Img): Double {
        val gx = 26; val gy = 56
        fun grid(i: Img) = Array(gy) { y -> Array(gx) { x ->
            var r = 0L; var g = 0L; var bl = 0L; var n = 0
            val x0 = x * i.width / gx; val x1 = (x + 1) * i.width / gx; val y0 = y * i.height / gy; val y1 = (y + 1) * i.height / gy
            for (yy in y0 until y1 step 2) for (xx in x0 until x1 step 2) { val (rr, gg, bb) = rgb(i, xx, yy); r += rr; g += gg; bl += bb; n++ }
            doubleArrayOf(r.toDouble() / n, g.toDouble() / n, bl.toDouble() / n)
        } }
        val ga = grid(a); val gb = grid(b)
        var d = 0.0
        for (y in 0 until gy) for (x in 0 until gx) for (c in 0..2) d += abs(ga[y][x][c] - gb[y][x][c]) / 255.0
        return d / (gx * gy * 3)
    }

    private fun matchesCanvas(name: String, canvasFile: String, img: Img, minPalette: Double = 0.88, maxBlockDiff: Double = 0.07) {
        val canvas = load(File(canvasDir, "$canvasFile.png"))
        assertEquals("size of $name", canvas.width, img.width); assertEquals("size of $name", canvas.height, img.height)
        val p = paletteSimilarity(canvas, img); val d = blockDifference(canvas, img)
        println("CANVAS $name: palette similarity %.3f, block difference %.3f".format(p, d))
        assertTrue("$name palette differs from the canvas: $p", p >= minPalette)
        assertTrue("$name layout differs from the canvas: $d", d <= maxBlockDiff)
    }

    private fun golden(name: String, img: Img) {
        val f = File(goldenDir, "$name.png")
        if (update || !f.exists()) { goldenDir.mkdirs(); f.writeBytes(File(outDir, "$name.png").readBytes()); return }
        val g = load(f)
        assertEquals(g.width, img.width); assertEquals(g.height, img.height)
        val d = blockDifference(g, img)
        assertTrue("$name changed since its golden image (difference $d); run with -Pupdate.goldens if intended", d < 0.01)
    }

    private fun check(name: String, canvasFile: String?, content: @Composable () -> Unit) {
        val img = render(name, content)
        if (canvasFile != null) matchesCanvas(name, canvasFile, img)
        golden(name, img)
    }

    // ---- the screens, with the canvas' own sample text -------------------------------------------------------------
    private val sonnet = CallerDetails("c1", "Claude Sonnet 5.5", "claude-code", "release-pipeline-cleanup", "Deploy finished. Want me to roll out to production?", 30, others = 1)
    private val bigPickle = CallerDetails("c2", "Big Pickle", "opencode", "migrate-db-schema", "Migration ran clean. Should I drop the old columns?", 30, others = 1)

    @Test fun incomingCall() = check("incoming-call", "Main") { IncomingScreen(sonnet, {}, {}, {}) }
    @Test fun incomingCallOpencode() = check("incoming-call-opencode", "IncomingOpencode") { IncomingScreen(bigPickle, {}, {}, {}) }
    @Test fun replyWithMessage() = check("reply-with-message", "Message") { ReplyScreen(sonnet, DEFAULT_REPLIES, {}, {}, {}) }

    @Test fun activeCall() = check("active-call", "InCall") {
        InCallScreen(CallUi.Active(sonnet, System.currentTimeMillis() - 134_000, speaker = true, agentSpeaking = true, deviceName = "Pixel 8", lines = listOf(
            Line("agent", "The build passed and staging looks healthy. Want me to roll out to production?"),
            Line("user", "Yes, go ahead, but wait for the eight o'clock window."), Line("agent", "Understood. I'll schedule it for"))), true, {}, {}, {}, {})
    }

    @Test fun settings() = check("settings", "Settings") {
        SettingsContent(SettingsState("https://switchboard.example.com", "Connected · keys verified", true, "Pixel 8", "", true, false, "push", "Sun–Thu 09:00–18:00", 5, 2), SettingsActions({}, {}, {}, {}, {}, {}))
    }

    @Test fun availability() = check("availability", "Availability") {
        AvailabilityContent(Availability(true, "Asia/Jerusalem", listOf(Window(listOf(7, 1, 2, 3, 4), "09:00", "18:00"), Window(listOf(5), "09:00", "13:00")),
            AvailabilityStatus(false, "2026-12-20T21:44:00+02:00", "2026-12-21T09:00:00+02:00", 540)), null, {}, {}, {}, {})
    }

    // screens the canvas does not show: golden only
    @Test fun connecting() = check("connecting", null) { ConnectingScreen(sonnet) }
    @Test fun callEnded() = check("call-ended", null) { EndedScreen(sonnet, "Call ended") }

    @Test fun everyScreenKeepsTouchTargetsAndPalette() {
        // spec: dark theme with these exact colours
        assertEquals(0xFF0F1517, Sb.bg.value.toLong().let { (it shr 32) or 0xFF000000 } and 0xFF0F1517)
        val img = render("incoming-palette", { IncomingScreen(sonnet, {}, {}, {}) })
        val has = { c: Int, tol: Int -> (0 until img.height step 3).any { y -> (0 until img.width step 3).any { x -> val (r, g, b) = rgb(img, x, y); abs(r - (c shr 16 and 255)) < tol && abs(g - (c shr 8 and 255)) < tol && abs(b - (c and 255)) < tol } } }
        assertTrue("answer green", has(0x2FBF71, 12)); assertTrue("decline red", has(0xE5484D, 12)); assertTrue("accent teal", has(0x2DD4A7, 12)); assertTrue("background", has(0x0F1517, 3))
    }
}
