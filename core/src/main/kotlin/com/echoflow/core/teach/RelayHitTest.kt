package com.echoflow.core.teach

import com.echoflow.core.flow.Descriptors
import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.model.UiElement

/** Both the semantic node to record and the control that receives a relayed tap. */
data class RelayHit(val index: Int, val actionIndex: Int)

object RelayHitTest {
    fun at(snapshot: ScreenSnapshot, x: Int, y: Int): RelayHit? {
        val hits = snapshot.appElements().filter {
            it.visible && it.bounds.area > 0 &&
                x >= it.bounds.left && x < it.bounds.right &&
                y >= it.bounds.top && y < it.bounds.bottom
        }
        if (hits.isEmpty()) return null

        // A dialog's window occludes the activity, even when its smallest node is disabled.
        // SnapshotCapturer visits windows from highest layer to lowest; retain that order
        // when layer metadata is missing or tied.
        val topLayer = hits.maxOf { snapshot.window(it.windowId)?.layer ?: 0 }
        val frontWindow = hits.first { (snapshot.window(it.windowId)?.layer ?: 0) == topLayer }.windowId
        val frontHits = hits.filter { it.windowId == frontWindow && it.enabled }
        if (frontHits.isEmpty()) return null

        // A native button is an explicit action target. Other branches can appear before
        // or after a fixed footer in accessibility order, independently of drawing order.
        // Without one, the smallest clickable under the finger is the target: a floating
        // "View Cart" bar is smaller than the list card behind it, even when one of that
        // card's labels (a price) is smaller than the bar's. Traversal order isn't elevation.
        // Fixed controls float above list content scrolling under them, so a control outside
        // every scrollable beats a list item it doesn't contain (a product image in an upsell
        // row behind "View Cart"). Only one drawn after the list (on top of it), and smaller than
        // most of the window: a bottom sheet's full-window "touch outside" sits behind the sheet.
        val clickables = frontHits.filter { it.clickable }
        val ancestors = clickables.associate { c ->
            c.index to generateSequence(snapshot.elements.getOrNull(c.parent)) { snapshot.elements.getOrNull(it.parent) }.toList()
        }
        val window = snapshot.screenWidth.toLong() * snapshot.screenHeight
        val fixed = clickables.filter { c ->
            ancestors.getValue(c.index).none { it.scrollable } && (window <= 0 || c.bounds.area < window * 0.4)
        }
        val covered = clickables.filter { c ->
            val anc = ancestors.getValue(c.index)
            val list = anc.firstOrNull { it.scrollable } ?: return@filter false
            fixed.any { f -> f.index > list.index && anc.none { it.index == f.index } }
        }.toSet()
        val control = frontHits.filter { it.clickable && it.simpleClassName.endsWith("Button") }
            .maxByOrNull { it.index }
            ?: (clickables - covered).minWithOrNull(compareBy<UiElement> { it.bounds.area }
                .thenByDescending { it.index })
            ?: return frontHits.minWithOrNull(compareBy<UiElement> { it.bounds.area }
                .thenByDescending { it.index })?.let {
                RelayHit(it.index, Descriptors.clickableFor(snapshot, it.index))
            }

        // Keep the text/icon inside this control as the descriptor, as with normal row taps.
        // A smaller label belonging to a different clickable branch must not win.
        val semantic = frontHits.filter {
            Descriptors.clickableFor(snapshot, it.index) == control.index
        }.minByOrNull { it.bounds.area } ?: control
        return RelayHit(semantic.index, control.index)
    }
}
