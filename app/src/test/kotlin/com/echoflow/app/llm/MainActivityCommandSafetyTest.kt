package com.echoflow.app.llm

import com.echoflow.app.orchestrator.MainActivityCommandEntry
import com.echoflow.core.flow.Flow
import com.echoflow.core.model.CaptureDiagnostics
import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.model.UiElement
import com.echoflow.core.model.WindowInfo
import com.echoflow.core.model.WindowType
import com.echoflow.core.nlu.IntentMatcher
import com.echoflow.core.nlu.LlmIntent
import com.echoflow.core.safety.AiScreenPolicy
import com.echoflow.core.safety.SafetyGuard
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal class MainActivityCommandSafetyTest {
    private val ownPackage = "app.tryechoflow"
    private val homeWindow = WindowInfo(1, WindowType.APPLICATION, ownPackage, isActive = true, isFocused = true)
    private val home = CommandScreenCapture.mainActivity(ownPackage, ownPackage, listOf(homeWindow))
    private val flow = Flow("search", "Search music", "example.app", template = "search music", examples = listOf("search music"), slots = emptyList(), steps = emptyList())
    private fun external(text: String) = CommandScreenCapture.External(
        ScreenSnapshot(1, 0, "example.app", elements = listOf(UiElement(0, text = text))),
    )

    @Test fun `focused main activity allows exact and AI-assisted command matching`() = runTest {
        val entry = MainActivityCommandEntry()
        var requests = 0
        val matching = CommandMatching(IntentMatcher(), { CommandScreenSafety.allowsCommand(home, SafetyGuard(), entry) }) { _, _ ->
            requests++
            LlmIntent("search", 0.95, emptyMap())
        }
        assertTrue(matching.match("search music", listOf(flow)).isNotEmpty())
        assertEquals(0, requests)
        assertTrue(matching.match("please find some tunes", listOf(flow)).isNotEmpty())
        assertEquals(1, requests)
    }

    @Test fun `missing capture cannot use main activity trust or a previous successful capture`() = runTest {
        var capture = home
        val entry = MainActivityCommandEntry()
        var requests = 0
        val matching = CommandMatching(IntentMatcher(), { CommandScreenSafety.allowsCommand(capture, SafetyGuard(), entry) }) { _, _ ->
            requests++
            capture = null
            LlmIntent("search", 0.95, emptyMap())
        }
        assertEquals(IntentMatcher().match("please find some tunes", listOf(flow)), matching.match("please find some tunes", listOf(flow)))
        assertEquals(1, requests)
        capture = null
        assertFalse(CommandScreenSafety.allowsCommand(capture, SafetyGuard(), entry))
        assertEquals(IntentMatcher().match("search music", listOf(flow)), matching.match("search music", listOf(flow)))
        assertEquals(1, requests)
    }

    @Test fun `invalidated main activity entry keeps matching local and blocks provider calls`() = runTest {
        val entry = MainActivityCommandEntry().also { it.invalidate() }
        val matching = CommandMatching(IntentMatcher(), { CommandScreenSafety.allowsCommand(home, SafetyGuard(), entry) }) { _, _ ->
            error("An inactive main activity must never call a provider")
        }
        assertEquals(IntentMatcher().match("search music", listOf(flow)), matching.match("search music", listOf(flow)))
        assertEquals(IntentMatcher().match("please find some tunes", listOf(flow)), matching.match("please find some tunes", listOf(flow)))
    }

    @Test fun `losing main activity focus during AI matching discards the reply`() = runTest {
        val entry = MainActivityCommandEntry()
        var requests = 0
        val matching = CommandMatching(IntentMatcher(), { CommandScreenSafety.allowsCommand(home, SafetyGuard(), entry) }) { _, _ ->
            requests++
            entry.invalidate()
            LlmIntent("search", 0.95, emptyMap())
        }
        assertEquals(IntentMatcher().match("please find some tunes", listOf(flow)), matching.match("please find some tunes", listOf(flow)))
        assertEquals(1, requests)
        assertFalse(CommandScreenSafety.allowsCommand(home, SafetyGuard(), entry))
        assertTrue(CommandScreenSafety.allowsCommand(home, SafetyGuard(), MainActivityCommandEntry()))
        assertFalse(entry.isActive)
    }

    @Test fun `main activity capture is denied to bubble shortcut and debug entry points`() {
        assertFalse(CommandScreenSafety.allowsCommand(home, SafetyGuard(), null))
        assertFalse(CommandScreenSafety.allowsCommand(null, SafetyGuard(), null))
        assertTrue(CommandScreenSafety.allowsCommand(external("Search products"), SafetyGuard(), null))
    }

    @Test fun `main activity entry cannot authorize an external screen even if readable`() {
        val entry = MainActivityCommandEntry()
        for (text in listOf("Search products", "Your cart", "Checkout", "Payment method", "Sign in", "OTP", "Password", "")) {
            assertFalse(CommandScreenSafety.allowsCommand(external(text), SafetyGuard(), entry), text)
        }
    }

    @Test fun `main activity entry preserves the guard and external unreadable restrictions`() {
        val guard = SafetyGuard()
        guard.onSnapshot(ScreenSnapshot(1, 0, "example.app", elements = listOf(UiElement(0, editable = true, password = true))))
        assertFalse(CommandScreenSafety.allowsCommand(home, guard, MainActivityCommandEntry()))
        val safe = external("Search products").snapshot
        for (snapshot in listOf(
            safe.copy(packageName = null), safe.copy(elements = emptyList()),
            safe.copy(diagnostics = CaptureDiagnostics(1, 1, truncated = true)),
            safe.copy(diagnostics = CaptureDiagnostics(1, 1, withheldChildren = 1)),
        )) assertFalse(CommandScreenSafety.allowsCommand(CommandScreenCapture.External(snapshot), SafetyGuard(), null))
    }

    @Test fun `main activity proof requires a captured own root and one active focused application window`() {
        assertEquals(CommandScreenCapture.MainActivity, home)
        for (root in listOf(null, "", "example.app")) {
            assertNull(CommandScreenCapture.mainActivity(root, ownPackage, listOf(homeWindow)))
        }
        for (windows in listOf(
            null, emptyList(), listOf(homeWindow.copy(packageName = null)),
            listOf(homeWindow.copy(packageName = "example.app")),
            listOf(homeWindow.copy(isActive = false)), listOf(homeWindow.copy(isFocused = false)),
            listOf(homeWindow.copy(type = WindowType.SYSTEM)),
            listOf(homeWindow, homeWindow.copy(id = 2, packageName = "example.app")),
            listOf(homeWindow, WindowInfo(2, WindowType.APPLICATION, "example.app")),
            listOf(homeWindow, WindowInfo(2, WindowType.APPLICATION, ownPackage)),
            listOf(homeWindow, WindowInfo(2, WindowType.SYSTEM, isActive = true)),
            listOf(homeWindow, WindowInfo(2, WindowType.OTHER, isFocused = true)),
        )) assertNull(CommandScreenCapture.mainActivity(ownPackage, ownPackage, windows))
        assertNull(CommandScreenCapture.mainActivity("", "", listOf(homeWindow)))
        assertEquals(home, CommandScreenCapture.mainActivity(ownPackage, ownPackage, listOf(
            homeWindow, WindowInfo(2, WindowType.INPUT_METHOD), WindowInfo(3, WindowType.ACCESSIBILITY_OVERLAY),
        )))
    }

    @Test fun `trusted command entry does not loosen recovery screen eligibility`() {
        val metadataOnly = ScreenSnapshot(1, 0, ownPackage, windows = listOf(homeWindow))
        assertFalse(AiScreenPolicy.allows(metadataOnly, SafetyGuard()))
        assertFalse(CommandScreenSafety.allows(metadataOnly, SafetyGuard()))
    }
}
