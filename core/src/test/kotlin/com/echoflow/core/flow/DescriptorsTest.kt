package com.echoflow.core.flow

import com.echoflow.core.model.Bounds
import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.model.UiElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DescriptorsTest {
    private fun snapshot(vararg elements: UiElement) =
        ScreenSnapshot(id = 1, timestampMs = 1, packageName = "com.Dominos", elements = elements.toList())

    // Domino's result card: the name and description, then a box holding only the price and "Add".
    private val card = snapshot(
        UiElement(0, clickable = true, bounds = Bounds(48, 990, 1032, 1400)),
        UiElement(1, parent = 0, text = "Classic Stuffed Garlic Bread", bounds = Bounds(470, 1000, 1000, 1060)),
        UiElement(2, parent = 0, text = "Freshly baked garlic bread with cheese", bounds = Bounds(470, 1070, 1000, 1160)),
        UiElement(3, parent = 0, bounds = Bounds(470, 1290, 1032, 1370)),
        UiElement(4, parent = 3, text = "₹149", bounds = Bounds(470, 1300, 560, 1350)),
        UiElement(5, parent = 3, clickable = true, bounds = Bounds(800, 1290, 1032, 1370)),
        UiElement(6, parent = 5, text = "Add", bounds = Bounds(860, 1305, 940, 1355)),
    )

    @Test fun `a price-only box climbs to the card so Add knows its product`() {
        val ctx = Descriptors.rowContext(card, 6)
        assertEquals(listOf("Classic Stuffed Garlic Bread", "Freshly baked garlic bread with cheese", "₹149"), ctx)
        // The compiler can now link this Add to the {item} that was typed.
        assertTrue(ElementResolver.valueMatch("garlic bread", "Add", ctx) > 0.0)
    }

    @Test fun `a price-only box in a carousel of several products keeps its own price`() {
        // Three products side by side in one row: their shared container names all of them.
        val s = snapshot(
            UiElement(0, bounds = Bounds(0, 1000, 1080, 1400)),
            UiElement(1, parent = 0, text = "Choco Lava Cake", bounds = Bounds(0, 1000, 360, 1060)),
            UiElement(2, parent = 0, bounds = Bounds(0, 1300, 360, 1380)),
            UiElement(3, parent = 2, text = "₹109", bounds = Bounds(10, 1310, 120, 1370)),
            UiElement(4, parent = 2, clickable = true, text = "Add", bounds = Bounds(200, 1300, 350, 1380)),
            UiElement(5, parent = 0, text = "Choco Mousse", bounds = Bounds(360, 1000, 720, 1060)),
            UiElement(6, parent = 0, bounds = Bounds(360, 1300, 720, 1380)),
            UiElement(7, parent = 6, text = "₹149", bounds = Bounds(370, 1310, 480, 1370)),
            UiElement(8, parent = 6, clickable = true, text = "Add", bounds = Bounds(560, 1300, 710, 1380)),
        )
        assertEquals(listOf("₹109"), Descriptors.rowContext(s, 4))
        assertEquals(listOf("₹149"), Descriptors.rowContext(s, 8))
    }

    @Test fun `a card's own tappable image does not stop the climb to its name`() {
        val withImage = ScreenSnapshot(id = 1, timestampMs = 1, packageName = "com.Dominos", elements = card.elements +
            UiElement(7, parent = 0, clickable = true, viewId = "com.Dominos:id/ivProduct", bounds = Bounds(60, 1000, 440, 1360)))
        assertEquals("Classic Stuffed Garlic Bread", Descriptors.rowContext(withImage, 6).first())
    }

    @Test fun `wordless labels are still the context when nothing above has words`() {
        val s = snapshot(
            UiElement(0, bounds = Bounds(0, 0, 400, 200)),
            UiElement(1, parent = 0, text = "2", bounds = Bounds(10, 10, 60, 60)),
            UiElement(2, parent = 0, clickable = true, text = "+", bounds = Bounds(100, 10, 160, 60)),
        )
        assertEquals(listOf("2"), Descriptors.rowContext(s, 2))
    }
}
