package com.echoflow.app

import android.content.Context
import android.content.SharedPreferences

class EchoPrefs(context: Context) {
    private val sp: SharedPreferences = context.getSharedPreferences("echoflow", Context.MODE_PRIVATE)

    var monitorEnabled: Boolean
        get() = sp.getBoolean(KEY_MONITOR, false)
        set(value) = sp.edit().putBoolean(KEY_MONITOR, value).apply()

    var speakEnabled: Boolean
        get() = sp.getBoolean(KEY_SPEAK, false)
        set(value) = sp.edit().putBoolean(KEY_SPEAK, value).apply()

    /**
     * The user's own Gemini API key, pasted in the app (never built into the APK). Stored in this
     * app's private preferences; backups are off (allowBackup="false"), so it stays on the phone.
     */
    var geminiKey: String
        get() = sp.getString(KEY_GEMINI, "").orEmpty()
        set(value) = sp.edit().putString(KEY_GEMINI, value.trim()).apply()

    /** Hand-issued bearer token, stored only in MODE_PRIVATE preferences with backups off. */
    internal var relayInstallToken: String
        get() = sp.getString(KEY_RELAY_TOKEN, "").orEmpty()
        set(value) = sp.edit().putString(KEY_RELAY_TOKEN, value.trim()).apply()

    /**
     * Siri-style bubble: tucked into a small edge handle when idle, a glow around the screen
     * while busy. Off = the full panel stays on screen.
     */
    var minimalBubble: Boolean
        get() = sp.getBoolean(KEY_MINIMAL, true)
        set(value) = sp.edit().putBoolean(KEY_MINIMAL, value).apply()

    /** Where the edge handle sits: right or left edge, and its centre as a fraction of screen height. */
    var handleOnRight: Boolean
        get() = sp.getBoolean(KEY_HANDLE_RIGHT, true)
        set(value) = sp.edit().putBoolean(KEY_HANDLE_RIGHT, value).apply()

    var handleY: Float
        get() = sp.getFloat(KEY_HANDLE_Y, 0.77f)
        set(value) = sp.edit().putFloat(KEY_HANDLE_Y, value.coerceIn(0.08f, 0.92f)).apply()

    /** The microphone permission was requested at least once (to spot "denied for good"). */
    var micAsked: Boolean
        get() = sp.getBoolean(KEY_MIC_ASKED, false)
        set(value) = sp.edit().putBoolean(KEY_MIC_ASKED, value).apply()

    /** Setup sent the user to Settings: bring EchoFlow back when the service turns on. */
    var returnAfterSetup: Boolean
        get() = sp.getBoolean("return_after_setup", false)
        set(value) = sp.edit().putBoolean("return_after_setup", value).apply()

    /** "Keep EchoFlow running" was asked for once automatically during setup. */
    var batteryAsked: Boolean
        get() = sp.getBoolean("battery_asked", false)
        set(value) = sp.edit().putBoolean("battery_asked", value).apply()

    /** Speech recognition in Hindi (hi-IN) instead of Indian English (en-IN). */
    var hindiSpeech: Boolean
        get() = sp.getBoolean(KEY_HINDI, false)
        set(value) = sp.edit().putBoolean(KEY_HINDI, value).apply()

    /** The user agreed to the in-app disclosure of what the accessibility service reads and does. */
    var accessibilityDisclosureAccepted: Boolean
        get() = sp.getBoolean("a11y_disclosure_accepted", false)
        set(value) = sp.edit().putBoolean("a11y_disclosure_accepted", value).apply()

    /** The accessibility service has run at least once (to tell "never set up" from "switched off"). */
    var everConnected: Boolean
        get() = sp.getBoolean(KEY_EVER_CONNECTED, false)
        set(value) = sp.edit().putBoolean(KEY_EVER_CONNECTED, value).apply()

    fun register(listener: SharedPreferences.OnSharedPreferenceChangeListener) = sp.registerOnSharedPreferenceChangeListener(listener)

    fun unregister(listener: SharedPreferences.OnSharedPreferenceChangeListener) = sp.unregisterOnSharedPreferenceChangeListener(listener)

    private companion object {
        const val KEY_MONITOR = "safety_monitor"
        const val KEY_SPEAK = "speak"
        const val KEY_GEMINI = "gemini_key"
        const val KEY_RELAY_TOKEN = "relay_install_token"
        const val KEY_MIC_ASKED = "mic_asked"
        const val KEY_MINIMAL = "minimal_bubble"
        const val KEY_HANDLE_RIGHT = "handle_right"
        const val KEY_HANDLE_Y = "handle_y"
        const val KEY_EVER_CONNECTED = "ever_connected"
        const val KEY_HINDI = "hindi_speech"
    }
}
