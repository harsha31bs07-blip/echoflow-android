package com.echoflow.core.safety

import com.echoflow.core.model.CaptureDiagnostics
import com.echoflow.core.model.SnapshotJson
import com.echoflow.core.model.UiElement
import com.echoflow.core.testing.screen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RedactorTest {
    @Test fun `editable descriptions cannot repeat typed values in snapshot exports`() {
        val marker = "SYNTHETIC_INPUT_MARKER"
        val raw = screen { edit(hint = "Search", typed = marker, description = "Search: $marker") }
        val redacted = Redactor.redact(raw)

        assertNull(redacted.elements.single().text)
        assertNull(redacted.elements.single().contentDescription)
        assertNull(redacted.elements.single().label)
        assertEquals("Search", redacted.elements.single().hintText)
        assertFalse(SnapshotJson.encode(redacted).contains(marker))
        assertEquals(marker, raw.elements.single().text)
        assertEquals("Search: $marker", raw.elements.single().contentDescription)
    }

    @Test fun `password descriptions are dropped even when a node is not editable`() {
        val redacted = Redactor.redact(UiElement(
            index = 0, password = true, editable = false,
            text = "SYNTHETIC_PASSWORD_MARKER", contentDescription = "SYNTHETIC_PASSWORD_MARKER",
            hintText = "Password",
        ))

        assertNull(redacted.text)
        assertNull(redacted.contentDescription)
        assertNull(redacted.label)
        assertEquals("Password", redacted.hintText)
    }

    @Test fun `field hints retain static context with emails and long digits masked`() {
        val raw = screen { edit(hint = "Search someone@example.com order 123456", description = "Search") }
        val redacted = Redactor.redact(raw).elements.single()

        assertNull(redacted.contentDescription)
        assertEquals("Search [email] order ######", redacted.hintText)
    }

    @Test fun `ordinary content descriptions stay useful with personal patterns masked`() {
        val raw = screen {
            icon("Search")
            icon("Contact someone@example.com order 123456")
            text("Total 349")
        }
        val redacted = Redactor.redact(raw)

        assertEquals("Search", redacted.elements[0].label)
        assertEquals("Contact [email] order ######", redacted.elements[1].label)
        assertEquals("Total 349", redacted.elements[2].label)
    }

    @Test fun `typed text, phone numbers and emails are removed`() {
        var field = -1
        val s = screen {
            field = edit(hint = "Search", typed = "my secret query")
            text("Deliver to Home, +91 98765 43210")
            text("Invoice sent to someone@example.com")
            text("Card ending 4242")
            text("Total ₹349")
        }
        val r = Redactor.redact(s)
        assertNull(r.elements[field].text)
        assertEquals("Search", r.elements[field].hintText)
        val all = r.elements.mapNotNull { it.text }.joinToString("|")
        assertFalse(all.contains("98765"), all)
        assertFalse(all.contains("example.com"), all)
        assertFalse(all.contains("4242"), all)
        assertTrue(all.contains("₹349"), "short prices are kept: $all")
    }

    @Test fun `redacted payment screen still classifies the same`() {
        val s = screen {
            text("Payment Options"); text("UPI"); text("Saved card •••• 4242"); edit(hint = "CVV", typed = "123"); text("Pay ₹1499")
        }
        val c = ScreenSafetyClassifier()
        assertEquals(c.classify(s).kinds, c.classify(Redactor.redact(s)).kinds)
    }

    @Test fun `snapshot JSON round-trips`() {
        val s = screen { text("Hello"); edit(hint = "Search") }
        assertEquals(s, SnapshotJson.decode(SnapshotJson.encode(s)))
        val withDiagnostics = s.copy(diagnostics = CaptureDiagnostics(6, 0, withheldChildren = 3, withheldAt = listOf("android:id/content"), trigger = "dump"))
        assertEquals(withDiagnostics, SnapshotJson.decode(SnapshotJson.encode(withDiagnostics)))
        assertEquals("6 nodes · 0 readable · 3 withheld", withDiagnostics.diagnostics?.summary())
    }
}
