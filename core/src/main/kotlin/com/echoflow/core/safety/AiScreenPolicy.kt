package com.echoflow.core.safety

import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.text.TextNormalizer

/** AI requests are stricter than replay actions: even safe cart navigation stays on-device. */
public object AiScreenPolicy {
    public enum class Decision {
        ALLOWED, NO_CAPTURE, NO_PACKAGE, GUARD_TRIPPED, TRUNCATED, WITHHELD_CHILDREN,
        LOADING, NO_LABELS, CART_HEADING, SENSITIVE_PASSWORD, SENSITIVE_OTP,
        SENSITIVE_PAYMENT, SENSITIVE_LOGIN, CHECKOUT, OPAQUE_UNKNOWN,
    }

    public fun allows(snapshot: ScreenSnapshot?, guard: SafetyGuard): Boolean = evaluate(snapshot, guard) == Decision.ALLOWED

    public fun evaluate(snapshot: ScreenSnapshot?, guard: SafetyGuard): Decision {
        if (snapshot == null) return Decision.NO_CAPTURE
        if (snapshot.packageName.isNullOrBlank()) return Decision.NO_PACKAGE
        if (guard.isTripped) return Decision.GUARD_TRIPPED
        if (snapshot.diagnostics?.truncated == true) return Decision.TRUNCATED
        if ((snapshot.diagnostics?.withheldChildren ?: 0) > 0) return Decision.WITHHELD_CHILDREN
        val elements = snapshot.appElements().filter { it.visible }
        if (elements.any { it.simpleClassName.contains("ProgressBar") }) return Decision.LOADING
        val labels = elements.filter { !it.editable && !it.password }
            .mapNotNull { it.label }.map(TextNormalizer::normalize).filter { it.any(Char::isLetterOrDigit) }
        if (labels.isEmpty()) return Decision.NO_LABELS
        if (elements.any { isCartHeading(snapshot, it) }) return Decision.CART_HEADING
        val verdict = guard.classify(snapshot)
        return when (verdict.primaryKind) {
            SensitiveKind.PASSWORD -> Decision.SENSITIVE_PASSWORD
            SensitiveKind.OTP -> Decision.SENSITIVE_OTP
            SensitiveKind.PAYMENT -> Decision.SENSITIVE_PAYMENT
            SensitiveKind.LOGIN -> Decision.SENSITIVE_LOGIN
            SensitiveKind.CHECKOUT -> Decision.CHECKOUT
            SensitiveKind.OPAQUE_UNKNOWN -> Decision.OPAQUE_UNKNOWN
            null -> if (verdict.isCheckout) Decision.CHECKOUT else Decision.ALLOWED
        }
    }

    public fun allowsVerdict(verdict: ScreenVerdict): Boolean = !verdict.isSensitive && !verdict.isCheckout

    /**
     * A cart label means a cart page or sheet unless it is clearly a way *to* the cart, which
     * shopping apps show on every screen: a "View cart" button, a cart icon, or a bottom tab or
     * bar. Anything else with a cart label (a title, a sheet heading, an unclear tappable header)
     * keeps AI off.
     */
    private fun isCartHeading(snapshot: ScreenSnapshot, e: com.echoflow.core.model.UiElement): Boolean {
        if (e.editable || e.password) return false
        val label = e.label?.let(TextNormalizer::normalize) ?: return false
        if (!CART_HEADING.containsMatchIn(label)) return false
        return !isCartNavigation(snapshot, e, label)
    }

    private fun isCartNavigation(snapshot: ScreenSnapshot, e: com.echoflow.core.model.UiElement, label: String): Boolean {
        // The tappable thing this label belongs to: the element itself or its nearest tappable ancestor.
        var owner: com.echoflow.core.model.UiElement? = e
        var hops = 0
        while (owner != null && !owner.clickable && hops++ < 8) owner = snapshot.elements.getOrNull(owner.parent)
        if (owner == null || !owner.clickable) return false
        if (NAV_VERBS.containsMatchIn(label)) return true // "view cart", "open bag", "go to cart"
        if (owner.simpleClassName in ICON_CLASSES || e.simpleClassName in ICON_CLASSES) return true
        val ids = (TextNormalizer.viewIdTokens(owner.viewId) + TextNormalizer.viewIdTokens(owner.simpleClassName)).toSet()
        if (ids.any { it in NAV_ID_WORDS }) return true
        return owner.bounds.area > 0 && owner.bounds.top >= snapshot.screenHeight * BOTTOM_BAR_ZONE
    }

    private const val BOTTOM_BAR_ZONE = 0.85
    private val NAV_VERBS = Regex("^(?:view|open|go to|see) ")
    private val ICON_CLASSES = setOf("ImageView", "ImageButton", "AppCompatImageView", "AppCompatImageButton")
    private val NAV_ID_WORDS = setOf("tab", "tabs", "nav", "navigation", "bottom", "toolbar", "menu", "bar", "fab")

    private val CART_HEADING = Regex("^(?:(?:your|my|view|open|review) )?(?:shopping )?(?:cart|basket|bag|checkout)\\b")
}
