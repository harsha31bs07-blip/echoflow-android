package com.echoflow.core.safety

import com.echoflow.core.model.CaptureDiagnostics
import com.echoflow.core.testing.screen
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class AiScreenPolicyTest {
    private val pkg = "com.example.notes"
    private val safe = screen(pkg) { text("Browse notes") }

    @Test fun `readable complete screens allow AI`() {
        assertTrue(AiScreenPolicy.allows(safe, SafetyGuard()))
        assertTrue(AiScreenPolicy.allows(safe.copy(diagnostics = CaptureDiagnostics(1, 1)), SafetyGuard()))
    }

    @Test fun `missing capture package or readable labels denies AI`() {
        for (snapshot in listOf(null, safe.copy(packageName = null), safe.copy(packageName = " "),
            screen(pkg) {}, screen(pkg) { text("...") }, screen(pkg) { edit(typed = "synthetic") })) {
            assertFalse(AiScreenPolicy.allows(snapshot, SafetyGuard()))
        }
    }

    @Test fun `incomplete captures deny AI`() {
        assertFalse(AiScreenPolicy.allows(safe.copy(diagnostics = CaptureDiagnostics(1, 1, truncated = true)), SafetyGuard()))
        assertFalse(AiScreenPolicy.allows(safe.copy(diagnostics = CaptureDiagnostics(1, 1, withheldChildren = 1)), SafetyGuard()))
    }

    @Test fun `cart and checkout headings deny AI without a pay button`() {
        for (heading in listOf("Cart", "Your cart (2 items)", "Shopping basket", "My shopping bag", "Review checkout")) {
            assertFalse(AiScreenPolicy.allows(screen(pkg) { text(heading) }, SafetyGuard()), heading)
        }
    }

    @Test fun `mentioning cart in ordinary product content does not deny AI`() {
        assertTrue(AiScreenPolicy.allows(screen(pkg) { text("Browse products"); button("Add to cart") }, SafetyGuard()))
    }

    @Test fun `loading indicators deny AI even with readable content`() {
        assertFalse(AiScreenPolicy.allows(screen(pkg) { text("Browse notes"); node("android.widget.ProgressBar") }, SafetyGuard()))
    }

    @Test fun `guard trip requires explicit resume`() {
        val guard = SafetyGuard()
        guard.onSnapshot(screen(pkg) { edit(password = true) })
        assertFalse(AiScreenPolicy.allows(safe, guard))
        guard.resume(safe, userConfirmed = true)
        assertTrue(AiScreenPolicy.allows(safe, guard))
    }

    @Test fun `every sensitive kind and checkout verdict denies AI`() {
        for (kind in SensitiveKind.entries) {
            assertFalse(AiScreenPolicy.allowsVerdict(ScreenVerdict(1, pkg, setOf(kind), emptyList())), kind.name)
        }
        assertFalse(AiScreenPolicy.allowsVerdict(ScreenVerdict(1, pkg, emptySet(), emptyList(), CheckoutSignal("place order"))))
    }

    @Test fun `own overlay labels do not become application content`() {
        val snapshot = screen(pkg) { text("Browse notes"); overlayText("Your cart", "com.echoflow") }
        assertTrue(AiScreenPolicy.allows(snapshot, SafetyGuard(ScreenSafetyClassifier(ownPackage = "com.echoflow"))))
    }

    @Test fun `a cart tab, icon or view-cart bar is not a cart heading`() {
        val browsing = screen(pkg) {
            text("Browse products")
            button("View cart")
            icon("Cart")
            val tab = node("android.widget.FrameLayout", bounds = com.echoflow.core.model.Bounds(0, 2250, 270, 2400), clickable = true)
            text("Bag", tab)
        }
        assertTrue(AiScreenPolicy.allows(browsing, SafetyGuard()))
    }

    @Test fun `a cart sheet or a tappable cart header still keeps AI off`() {
        // A bottom sheet titled "Your cart" halfway down the screen, with a Continue button.
        val sheet = screen(pkg) {
            text("Browse products")
            node("android.widget.TextView", bounds = com.echoflow.core.model.Bounds(0, 1100, 1080, 1180), label = "Your cart")
            text("Garlic Bread"); button("Continue")
        }
        assertFalse(AiScreenPolicy.allows(sheet, SafetyGuard()))
        // A cart title inside a tappable header in the middle of the page: unclear, so not allowed.
        val header = screen(pkg) {
            text("Browse products")
            val h = node("android.widget.LinearLayout", bounds = com.echoflow.core.model.Bounds(0, 900, 1080, 1000), clickable = true)
            text("Your cart (2 items)", h)
        }
        assertFalse(AiScreenPolicy.allows(header, SafetyGuard()))
    }
}
