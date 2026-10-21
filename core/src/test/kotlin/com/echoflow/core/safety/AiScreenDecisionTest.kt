package com.echoflow.core.safety

import com.echoflow.core.model.Bounds
import com.echoflow.core.model.CaptureDiagnostics
import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.testing.screen
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.test.Test
import kotlin.test.assertEquals

internal class AiScreenDecisionTest {
    private val pkg = "example.notes"
    private val safe = screen(pkg) { text("Browse notes") }
    private val fixedCodes = setOf(
        "ALLOWED", "NO_CAPTURE", "NO_PACKAGE", "GUARD_TRIPPED", "TRUNCATED", "WITHHELD_CHILDREN",
        "LOADING", "NO_LABELS", "CART_HEADING", "SENSITIVE_PASSWORD", "SENSITIVE_OTP",
        "SENSITIVE_PAYMENT", "SENSITIVE_LOGIN", "CHECKOUT", "OPAQUE_UNKNOWN",
    )

    private data class Fixture(val code: String, val snapshot: ScreenSnapshot?, val guard: SafetyGuard = SafetyGuard())

    private fun fixtures(): List<Fixture> {
        val password = screen(pkg) { text("Account"); edit(password = true) }
        val tripped = SafetyGuard().also { it.onSnapshot(password) }
        return listOf(
            Fixture("ALLOWED", safe),
            Fixture("NO_CAPTURE", null),
            Fixture("NO_PACKAGE", safe.copy(packageName = " ")),
            Fixture("GUARD_TRIPPED", safe, tripped),
            Fixture("TRUNCATED", safe.copy(diagnostics = CaptureDiagnostics(1, 1, truncated = true))),
            Fixture("WITHHELD_CHILDREN", safe.copy(diagnostics = CaptureDiagnostics(1, 1, withheldChildren = 1))),
            Fixture("LOADING", screen(pkg) { text("Browse notes"); node("android.widget.ProgressBar") }),
            Fixture("NO_LABELS", screen(pkg) { text("..."); edit(typed = "private fixture value") }),
            Fixture("CART_HEADING", screen(pkg) { text("Your cart") }),
            Fixture("SENSITIVE_PASSWORD", password),
            Fixture("SENSITIVE_OTP", screen(pkg) { text("Enter verification code"); edit(hint = "OTP") }),
            Fixture("SENSITIVE_PAYMENT", screen(pkg) { text("Choose payment method") }),
            Fixture("SENSITIVE_LOGIN", screen(pkg) { text("Sign in"); edit(hint = "Email") }),
            Fixture("CHECKOUT", screen(pkg) { button("Place order") }),
            Fixture("OPAQUE_UNKNOWN", screen(pkg) {
                val web = node("android.webkit.WebView", bounds = Bounds(0, 0, 1080, 1800))
                text("Recipes", parent = web)
                text("A simple vegetable recipe", parent = web)
                text("Another harmless recipe", parent = web)
            }),
        )
    }

    @TestFactory fun `each gate code has a screen fixture`(): List<DynamicTest> = fixtures().map { fixture ->
        DynamicTest.dynamicTest(fixture.code) {
            assertEquals(fixture.code, AiScreenPolicy.evaluate(fixture.snapshot, fixture.guard).name)
            assertEquals(fixture.code == "ALLOWED", AiScreenPolicy.allows(fixture.snapshot, fixture.guard))
        }
    }

    @Test fun `fixtures cover exactly the fixed decision set`() {
        assertEquals(fixedCodes, fixtures().map { it.code }.toSet())
        assertEquals(fixedCodes, AiScreenPolicy.Decision.entries.map { it.name }.toSet())
    }

    @Test fun `blocking precedence remains deterministic`() {
        val guard = SafetyGuard().also { it.onSnapshot(screen(pkg) { text("Account"); edit(password = true) }) }
        assertEquals("NO_CAPTURE", AiScreenPolicy.evaluate(null, guard).name)
        assertEquals("NO_PACKAGE", AiScreenPolicy.evaluate(safe.copy(packageName = null), guard).name)
        assertEquals("GUARD_TRIPPED", AiScreenPolicy.evaluate(safe, guard).name)
        assertEquals("TRUNCATED", AiScreenPolicy.evaluate(
            safe.copy(diagnostics = CaptureDiagnostics(1, 1, withheldChildren = 1, truncated = true)), SafetyGuard(),
        ).name)
    }
}
