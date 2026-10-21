package com.echoflow.app.llm

import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.model.WindowInfo
import com.echoflow.core.model.WindowType

internal sealed interface CommandScreenCapture {
    data class External(val snapshot: ScreenSnapshot) : CommandScreenCapture
    data object MainActivity : CommandScreenCapture

    companion object {
        fun mainActivity(rootPackage: String?, ownPackage: String, windows: List<WindowInfo>?): CommandScreenCapture? {
            if (ownPackage.isBlank() || rootPackage != ownPackage || windows == null) return null
            if (windows.any { it.type in setOf(WindowType.SYSTEM, WindowType.OTHER) && (it.isActive || it.isFocused) }) return null
            // Metadata alone cannot classify another visible app or an additional dialog.
            val window = windows.filter { it.type == WindowType.APPLICATION }.singleOrNull() ?: return null
            return MainActivity.takeIf { window.packageName == ownPackage && window.isActive && window.isFocused }
        }
    }
}
