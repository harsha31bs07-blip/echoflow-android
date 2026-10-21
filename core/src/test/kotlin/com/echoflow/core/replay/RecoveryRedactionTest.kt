package com.echoflow.core.replay

import com.echoflow.core.model.UiElement
import com.echoflow.core.testing.screen
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecoveryRedactionTest {
    @Test fun `recovery prompt excludes editable and password descriptions`() {
        val inputMarker = "SYNTHETIC_INPUT_MARKER"
        val passwordMarker = "SYNTHETIC_PASSWORD_MARKER"
        val snapshot = screen {
            edit(hint = "Search", typed = inputMarker, description = "Search: $inputMarker", viewId = "test:id/search")
            add { UiElement(
                index = it, windowId = 1, password = true, clickable = true,
                className = "android.widget.TextView", contentDescription = passwordMarker,
            ) }
            button("Continue")
        }
        val items = RecoveryPrompt.screenItems(snapshot)
        assertNull(items.single { it.id == 0 }.label)
        assertNull(items.single { it.id == 1 }.label)
        assertTrue(items.single { it.id == 0 }.editable)
        assertEquals("search", items.single { it.id == 0 }.viewId)
        val prompt = RecoveryPrompt.build(RecoveryRequest(
            task = "Find an item", step = "Tap Search", stepNumber = 1, totalSteps = 2,
            app = "Test app", tried = emptyList(), screen = items,
        ))
        assertFalse(prompt.contains(inputMarker))
        assertFalse(prompt.contains(passwordMarker))
        assertTrue(prompt.contains("Continue"))
    }

    @Test fun `recovery keeps static descriptions while masking emails and long digits`() {
        val snapshot = screen {
            icon("Search")
            icon("Contact someone@example.com order 123456")
            text("Total 349")
        }
        val labels = RecoveryPrompt.screenItems(snapshot).map { it.label }
        assertEquals(listOf("Search", "Contact [email] order ######", "Total 349"), labels)
    }
}
