package com.echoflow.app.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import com.echoflow.app.BuildConfig
import com.echoflow.app.EchoRuntime
import com.echoflow.app.orchestrator.Mode
import com.echoflow.app.orchestrator.MainActivityCommandEntry
import com.echoflow.app.orchestrator.UiState
import com.echoflow.app.store.StoreSnapshot
import com.echoflow.app.store.StorageException
import com.echoflow.core.bus.EchoEvent
import com.echoflow.core.flow.Flow
import com.echoflow.core.runlog.RunRecord
import com.echoflow.core.safety.GuardState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

/**
 * Home screen: a two-step setup checklist, a command box with live status and examples,
 * what EchoFlow has learned, the last run, a safety note and (collapsed) advanced switches.
 */
class MainActivity : Activity() {
    private val scope: CoroutineScope = MainScope()
    private lateinit var keyTest: TextView
    private val jobs = mutableListOf<Job>()

    private lateinit var kit: Kit

    // Setup
    private lateinit var setupCard: LinearLayout
    private lateinit var readyCard: LinearLayout
    private lateinit var accessStep: CheckStep
    private lateinit var micStep: CheckStep
    private lateinit var keepStep: CheckStep

    // Ask EchoFlow
    private lateinit var statusBox: LinearLayout
    private lateinit var statusBadge: TextView
    private lateinit var statusHeadline: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusActions: LinearLayout
    private lateinit var input: EditText
    private lateinit var keyInput: EditText
    private lateinit var keyStatus: TextView
    private lateinit var examplesTitle: TextView
    private lateinit var examplesBox: LinearLayout

    // Learned flows, last run, advanced
    private lateinit var flowsBox: LinearLayout
    private lateinit var lastRunBox: LinearLayout
    private lateinit var advancedToggle: TextView
    private lateinit var advancedBox: LinearLayout
    private lateinit var debugInfo: TextView

    private var showRunDetails = false
    private var resumedForCommands = false
    private var commandEntry: MainActivityCommandEntry? = null

    /** One row of the setup checklist: an indicator circle, a title, and actions shown until done. */
    private class CheckStep(val row: LinearLayout, val indicator: TextView, val title: TextView, val note: TextView, val actions: LinearLayout)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        EchoRuntime.init(this)
        kit = Kit(this)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(kit.header("EchoFlow", "Teach it once. Say it. It's done, and it never pays."))
        val column = kit.column(16, 16)
        root.addView(column)

        buildSetup(column)
        buildAsk(column)

        column.addView(kit.heading("What I've learned"))
        flowsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(column::addView)

        column.addView(kit.heading("Last run"))
        lastRunBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(column::addView)

        column.addView(kit.space(8))
        column.addView(safetyCard())

        buildAdvanced(column)
        column.addView(kit.space(24))

        setContentView(kit.screen(this, root))
    }

    override fun onStart() {
        super.onStart()
        refresh()
        continueSetup()
        jobs += scope.launch {
            EchoRuntime.bus.events.collect { e -> if (e is EchoEvent.SafetyTripped || e is EchoEvent.SafetyRearmed) refresh() }
        }
        jobs += scope.launch {
            EchoRuntime.orchestrator.state.collect { s ->
                showState(s)
            }
        }
        jobs += scope.launch {
            val stores = EchoRuntime.orchestrator
            combine(stores.flows.state, stores.runs.state) { lessons, history -> lessons to history }
                .collect { (lessons, history) -> showStoredData(lessons, history) }
        }
        reloadStoredData()
    }

    // System dialogs (microphone, battery) only pause this screen, so onStart doesn't run when
    // they close; without this the setup checklist keeps showing a step that's already done.
    override fun onResume() {
        super.onResume()
        resumedForCommands = true
        updateCommandEntry(hasWindowFocus())
        refresh()
    }

    override fun onPause() {
        resumedForCommands = false
        updateCommandEntry(false)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        updateCommandEntry(hasFocus)
    }

    private fun updateCommandEntry(hasFocus: Boolean) {
        if (resumedForCommands && hasFocus) {
            if (commandEntry == null) commandEntry = MainActivityCommandEntry()
        } else {
            commandEntry?.invalidate()
            commandEntry = null
        }
    }

    override fun onStop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
        continueSetup() // microphone answered: straight on to "Keep EchoFlow running"
    }

    // ---------------------------------------------------------------- building

    private fun buildSetup(column: LinearLayout) {
        setupCard = kit.card {
            addView(kit.text("Quick setup", 20f, bold = true).apply { isAccessibilityHeading = true })
            addView(kit.caption("EchoFlow needs these once before it can help.").apply { setPadding(0, kit.dp(2), 0, kit.dp(4)) })
        }
        accessStep = checkStep(1, "Turn on EchoFlow in Accessibility", "Lets EchoFlow see the screen and tap for you.")
        accessStep.actions.apply {
            addView(kit.primaryButton("Turn on EchoFlow") {
                if (EchoRuntime.prefs.accessibilityDisclosureAccepted) openOwnAccessibilitySwitch() else showAccessibilityDisclosure()
            })
            addView(kit.caption(whereIsTheSwitch()).apply { setPadding(0, kit.dp(8), 0, 0) })
            // Android 13+ greys out the toggle for apps installed from a file until this is allowed.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                addView(kit.caption("Greyed out? Open App info → ⋮ (top right) → \"Allow restricted settings\", then turn EchoFlow on again.").apply {
                    setPadding(0, kit.dp(10), 0, 0)
                })
                addView(kit.secondaryButton("Open App info") { openAppInfo() })
            }
        }
        setupCard.addView(accessStep.row)
        setupCard.addView(kit.divider())
        micStep = checkStep(2, "Allow the microphone", "So you can speak your commands.")
        micStep.actions.addView(kit.primaryButton("Allow microphone") {
            // Denied with "don't ask again": Android won't show the prompt, so open the settings page.
            if (EchoRuntime.prefs.micAsked && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                openAppInfo()
            } else {
                EchoRuntime.prefs.micAsked = true
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            }
        })
        micStep.actions.addView(kit.caption("You can also type every command and answer instead.").apply { setPadding(0, kit.dp(8), 0, 0) })
        setupCard.addView(micStep.row)
        setupCard.addView(kit.divider())
        // OnePlus, Xiaomi, Oppo, Vivo and others stop background apps to save battery; a stopped
        // accessibility service stays off until it's switched off and on again.
        keepStep = checkStep(3, "Keep EchoFlow running", "So your phone doesn't stop EchoFlow in the background.")
        keepStep.actions.apply {
            addView(kit.primaryButton("Allow in the background") { askToIgnoreBatteryOptimizations() })
            addView(kit.caption("On OnePlus, Xiaomi, Oppo, Vivo or Realme, also open App info → Battery and allow background activity (and auto-launch, if listed).").apply {
                setPadding(0, kit.dp(10), 0, 0)
            })
            addView(kit.secondaryButton("Open App info") { openAppInfo() })
        }
        setupCard.addView(keepStep.row)
        column.addView(setupCard)

        readyCard = kit.card(Palette.MINT_TINT) {
            addView(kit.row(
                kit.iconCircle("✓", Palette.MINT, 32).apply { setTextColor(Color.WHITE) },
                kit.text("You're all set. In any app, tap the slim handle on the right edge and speak.", 15f, MINT_DARK, bold = true).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                },
            ))
            addView(kit.caption("Hands-free: in Accessibility settings → $serviceName → shortcut, choose the accessibility button or holding both volume keys. It starts listening without touching the screen.").apply {
                setPadding(0, kit.dp(8), 0, 0)
            })
        }
        column.addView(readyCard)
    }

    @android.annotation.SuppressLint("BatteryLife") // An always-on accessibility helper: the user is asked, once.
    private fun askToIgnoreBatteryOptimizations() {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        runCatching { startActivity(direct) }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
    }

    private fun batteryUnrestricted(): Boolean =
        (getSystemService(POWER_SERVICE) as android.os.PowerManager).isIgnoringBatteryOptimizations(packageName)

    /** Switched on in Settings, but not running: the phone stopped it (swiped away, battery saver). */
    private fun serviceEnabledButStopped(): Boolean {
        if (EchoRuntime.service != null) return false
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        return enabled.split(':').any { it.startsWith("$packageName/") }
    }

    /**
     * Straight to EchoFlow's own switch (Android 12+), not the long list where it has to be found.
     * When it's on, the service brings this screen back by itself (see EchoAccessibilityService).
     */
    private fun openOwnAccessibilitySwitch() {
        EchoRuntime.prefs.returnAfterSetup = true
        val component = android.content.ComponentName(this, com.echoflow.app.accessibility.EchoAccessibilityService::class.java).flattenToString()
        // Linking straight to an app's own switch is reserved for system apps on most phones, so
        // open the list with EchoFlow highlighted (stock Android and OxygenOS scroll to it).
        val args = Bundle().apply { putString(":settings:fragment_args_key", component) }
        val list = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .putExtra(":settings:fragment_args_key", component)
            .putExtra(":settings:show_fragment_args", args)
        startActivity(list)
    }

    /**
     * Shown before the user is sent to Settings: what the accessibility service reads and does,
     * and what leaves the phone. Needs an explicit "Agree" before EchoFlow asks for the switch.
     */
    private fun showAccessibilityDisclosure() {
        android.app.AlertDialog.Builder(this)
            .setTitle("How EchoFlow uses Accessibility")
            .setMessage(
                "EchoFlow uses Android's Accessibility service to read what's on your screen and to tap and type for you. " +
                    "That's how it learns a task when you show it once, and repeats it when you ask.\n\n" +
                    "• It reads screen content (buttons, labels and text) only to learn and replay your tasks.\n" +
                    "• Your lessons and run history stay on this phone. There's no account, and no ads or analytics.\n" +
                    "• It never acts on payment, OTP, password or login screens, and never records what you type there.\n" +
                    "• Optional AI help is off unless you turn it on. When on, it receives your command and, only if a run is stuck, " +
                    "the on-screen labels with typed text removed.\n\n" +
                    "You can turn EchoFlow off any time in Settings → Accessibility."
            )
            .setPositiveButton("Agree and continue") { _, _ ->
                EchoRuntime.prefs.accessibilityDisclosureAccepted = true
                openOwnAccessibilitySwitch()
            }
            .setNegativeButton("Not now", null)
            .setNeutralButton("Privacy policy") { _, _ ->
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://tryechoflow.app/privacy"))) }
            }
            .show()
    }

    /** The service's name in Accessibility settings: differs between the prism and beta builds. */
    private val serviceName: String get() = getString(com.echoflow.app.R.string.accessibility_service_label)

    /** Where EchoFlow's switch sits in this brand's Accessibility settings. */
    private fun whereIsTheSwitch(): String = when (Build.MANUFACTURER.lowercase()) {
        "samsung" -> "Then tap Installed apps → $serviceName → turn it on. You'll come straight back here."
        "oneplus", "oppo", "realme" -> "Then tap Downloaded apps (or Installed services) → $serviceName → turn it on. You'll come straight back here."
        "xiaomi", "redmi", "poco" -> "Then tap Downloaded apps → $serviceName → turn it on. You'll come straight back here."
        "vivo", "iqoo" -> "Then tap Installed services → $serviceName → turn it on. You'll come straight back here."
        else -> "Then tap Downloaded apps → $serviceName → turn it on. You'll come straight back here."
    }

    /** The next setup step at once, instead of waiting for the user to find its button. */
    private fun continueSetup() {
        if (EchoRuntime.service == null) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED && !EchoRuntime.prefs.micAsked) {
            EchoRuntime.prefs.micAsked = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
        } else if (!batteryUnrestricted() && !EchoRuntime.prefs.batteryAsked) {
            EchoRuntime.prefs.batteryAsked = true
            askToIgnoreBatteryOptimizations()
        }
    }

    private fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    private fun checkStep(number: Int, title: String, note: String): CheckStep {
        val indicator = kit.iconCircle("$number", Palette.CORAL, 32).apply {
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val titleView = kit.text(title, 16f, bold = true)
        val noteView = kit.caption(note)
        val actions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(titleView)
            addView(noteView)
            addView(actions)
        }
        val row = kit.row(indicator, body, gravity = Gravity.TOP).apply { setPadding(0, kit.dp(10), 0, kit.dp(4)) }
        return CheckStep(row, indicator, titleView, noteView, actions)
    }

    private fun markStep(step: CheckStep, number: Int, done: Boolean) {
        step.indicator.text = if (done) "✓" else "$number"
        step.indicator.background = kit.rounded(if (done) Palette.MINT else Palette.CORAL, 16f)
        step.indicator.contentDescription = if (done) "Done" else "Step $number, not done yet"
        step.title.setTextColor(if (done) Palette.MUTED else Palette.TEXT)
        step.note.visibility = if (done) View.GONE else View.VISIBLE
        step.actions.visibility = if (done) View.GONE else View.VISIBLE
    }

    private fun buildAsk(column: LinearLayout) {
        column.addView(kit.heading("Ask EchoFlow"))
        val card = kit.card()

        // Live status
        statusBadge = kit.text("●", 13f, Palette.MINT, bold = true).apply {
            setPadding(kit.dp(8), kit.dp(3), kit.dp(8), kit.dp(3))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = kit.dp(8) }
        }
        statusHeadline = kit.text("Ready", 18f, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusDetail = kit.caption("").apply { setPadding(0, kit.dp(4), 0, 0) }
        statusActions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        statusBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(14), kit.dp(12), kit.dp(14), kit.dp(12))
            background = kit.rounded(Palette.BG, 14f)
            addView(kit.row(statusBadge, statusHeadline, gravity = Gravity.CENTER_VERTICAL))
            addView(statusDetail)
            addView(statusActions)
            // Screen readers announce status changes (listening, learning, questions).
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        card.addView(statusBox)

        // Command box + Send
        input = EditText(this).apply {
            hint = "Or type it"
            setHintTextColor(Palette.MUTED)
            setTextColor(Palette.TEXT)
            textSize = 15f
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_GO
            minHeight = kit.dp(52)
            setPadding(kit.dp(18), kit.dp(12), kit.dp(18), kit.dp(12))
            background = kit.rounded(Color.WHITE, 26f, Palette.LINE, 1.5f)
            setOnFocusChangeListener { v, focused ->
                v.background = kit.rounded(Color.WHITE, 26f, if (focused) Palette.CORAL else Palette.LINE, 1.5f)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            contentDescription = "Command"
        }
        input.setOnEditorActionListener { _, _, _ -> sendTyped(); true }
        val send = kit.primaryButton("Send") { sendTyped() }.apply {
            contentDescription = "Send command"
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = kit.dp(8) }
        }
        // Speak from inside the app too (the floating bubble steps aside on EchoFlow's own screens).
        val speak = android.widget.ImageButton(this).apply {
            setImageDrawable(Glyph(Glyph.Kind.WAVES, Color.WHITE, kit.dp(24)))
            scaleType = android.widget.ImageView.ScaleType.CENTER
            background = RippleDrawable(
                ColorStateList.valueOf(0x40FFFFFF),
                android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR, intArrayOf(0xFFFF7A52.toInt(), Palette.CORAL)).apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                },
                null,
            )
            contentDescription = "Speak a command"
            layoutParams = LinearLayout.LayoutParams(kit.dp(52), kit.dp(52)).apply { marginEnd = kit.dp(8) }
            setOnClickListener {
                val entry = commandEntry ?: return@setOnClickListener
                it.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
                hideKeyboard()
                EchoRuntime.orchestrator.onMainActivitySpeakPressed(entry)
            }
        }
        card.addView(kit.row(speak, input, send).apply { setPadding(0, kit.dp(14), 0, 0) })

        // Try saying
        examplesTitle = kit.text("Try saying", 13f, Palette.MUTED, bold = true).apply { setPadding(0, kit.dp(16), 0, 0) }
        card.addView(examplesTitle)
        examplesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(examplesBox)

        column.addView(card)
    }

    private fun safetyCard() = kit.card(Palette.MINT_TINT) {
        addView(kit.row(
            kit.iconCircle("🛡", Color.WHITE, 36),
            kit.text("EchoFlow never pays. It stops on payment, OTP, password and login screens and says \"Your turn\".", 14f, MINT_DARK).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            },
        ))
    }

    private fun buildAdvanced(column: LinearLayout) {
        advancedToggle = kit.text("Advanced  ›", 15f, Palette.MUTED, bold = true).apply {
            minHeight = kit.dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(4), kit.dp(8), kit.dp(4), kit.dp(8))
            isClickable = true
            accessibilityDelegate = Kit.ROLE_BUTTON
            background = RippleDrawable(ColorStateList.valueOf(0x22000000), null, kit.rounded(Color.WHITE, 12f))
            contentDescription = "Advanced settings, collapsed"
            setOnClickListener { setAdvancedOpen(advancedBox.visibility != View.VISIBLE) }
        }
        column.addView(advancedToggle)

        advancedBox = kit.card {
            // Optional LLM: the user's own key, so the APK ships without one.
            addView(kit.text("AI help (optional)", 15f, Palette.TEXT, bold = true))
            addView(kit.caption("With AI help, EchoFlow gets two extras: it understands looser wordings without asking \"Do you want me to…?\" first, " +
                "and when a run gets stuck on a screen it wasn't taught (an unfamiliar pop-up, a renamed button) it asks the AI what to try. " +
                "The relay sees your command and learned lesson names. When stuck, AI help also sees task details and redacted screen labels; task details can include your answers. Sensitive screens are blocked. " +
                "EchoFlow checks every suggestion and never pays. " +
                "With your own Gemini key, matching also sends taught examples and saved parameter values directly to Google. The key is saved on this phone."))
            keyInput = EditText(this@MainActivity).apply {
                hint = "Gemini API key"
                setHintTextColor(Palette.MUTED)
                setTextColor(Palette.TEXT)
                textSize = 15f
                setSingleLine()
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                minHeight = kit.dp(48)
                setPadding(kit.dp(14), kit.dp(10), kit.dp(14), kit.dp(10))
                background = kit.rounded(Color.WHITE, 14f, Palette.LINE, 1.5f)
                setText(EchoRuntime.prefs.geminiKey)
                contentDescription = "Gemini API key"
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = kit.dp(10) }
            }
            addView(keyInput)
            addView(buttonRow(
                kit.primaryButton("Save key", Palette.MINT) {
                    EchoRuntime.prefs.geminiKey = keyInput.text.toString()
                    (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(keyInput.windowToken, 0)
                    refresh()
                }.apply { layoutParams = halfWidth(end = 4) },
                kit.secondaryButton("Remove", Palette.RED) {
                    EchoRuntime.prefs.geminiKey = ""
                    keyInput.setText("")
                    refresh()
                }.apply { layoutParams = halfWidth(start = 4) },
            ))
            keyStatus = kit.caption("")
            addView(keyStatus)
            keyTest = kit.caption("")
            if (BuildConfig.AI_RELAY_URL.isNotBlank()) {
                addView(kit.caption("Invited beta testers can use shared AI help by pasting their private beta token below. Keep it private. Without access, EchoFlow still matches on the phone."))
                val tokenStatus = kit.caption(if (EchoRuntime.prefs.relayInstallToken.isBlank()) "No beta token saved." else "Beta token saved on this phone.")
                val tokenInput = EditText(this@MainActivity).apply {
                    hint = "Private beta token"
                    contentDescription = "Private beta token"
                    inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                    setSingleLine()
                    setTextColor(Palette.TEXT)
                    setHintTextColor(Palette.MUTED)
                    minHeight = kit.dp(48)
                    setPadding(kit.dp(14), kit.dp(10), kit.dp(14), kit.dp(10))
                    background = kit.rounded(Color.WHITE, 14f, Palette.LINE, 1.5f)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                }
                addView(tokenInput)
                addView(buttonRow(
                    kit.primaryButton("Save beta token", Palette.MINT) {
                        val token = tokenInput.text.toString().trim()
                        if (token.length <= 2048 && Regex("^[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$").matches(token)) {
                            EchoRuntime.prefs.relayInstallToken = token
                            tokenInput.setText("")
                            tokenStatus.text = "Beta token saved on this phone."
                            (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(tokenInput.windowToken, 0)
                            refresh()
                        } else tokenStatus.text = "Paste the complete beta token you received."
                    }.apply { layoutParams = halfWidth(end = 4) },
                    kit.secondaryButton("Remove token", Palette.RED) {
                        EchoRuntime.prefs.relayInstallToken = ""
                        tokenInput.setText("")
                        tokenStatus.text = "No beta token saved."
                        refresh()
                    }.apply { layoutParams = halfWidth(start = 4) },
                ))
                addView(tokenStatus)
            }
            addView(kit.secondaryButton("Test AI help") {
                keyTest.text = "Testing AI help…"
                scope.launch {
                    keyTest.text = com.echoflow.app.llm.GeminiClient(apiKey = {
                        EchoRuntime.prefs.geminiKey.ifBlank { BuildConfig.GEMINI_API_KEY }
                    }, installToken = { EchoRuntime.prefs.relayInstallToken }).test()
                }
            }.apply { contentDescription = "Test AI help" })
            addView(keyTest)
            addView(kit.divider())
            addView(kit.text("Language", 15f, Palette.TEXT, bold = true))
            addView(switchRow("Understand Hindi speech (Hinglish works either way). Replies stay in English.", EchoRuntime.prefs.hindiSpeech) {
                EchoRuntime.prefs.hindiSpeech = it
            })
            addView(kit.divider())
            addView(kit.text("Bubble", 15f, Palette.TEXT, bold = true))
            addView(switchRow("Tuck the bubble into the screen edge when idle, and glow the edges while working", EchoRuntime.prefs.minimalBubble) {
                EchoRuntime.prefs.minimalBubble = it
            })
            addView(kit.caption("Tap the slim handle on the right edge to speak; long-press it to see the controls."))
            addView(kit.divider())
            addView(kit.caption("For demos and debugging."))
            addView(switchRow("Show safety monitor overlay", EchoRuntime.prefs.monitorEnabled) { EchoRuntime.prefs.monitorEnabled = it })
            addView(switchRow("Speak each screen classification", EchoRuntime.prefs.speakEnabled) { EchoRuntime.prefs.speakEnabled = it })
            addView(kit.divider())
            debugInfo = kit.text("", 12f, Palette.MUTED).apply { typeface = Typeface.MONOSPACE }
            addView(debugInfo)
        }
        advancedBox.visibility = View.GONE
        column.addView(advancedBox)
    }

    private fun setAdvancedOpen(open: Boolean) {
        advancedBox.visibility = if (open) View.VISIBLE else View.GONE
        advancedToggle.text = if (open) "Advanced  ⌄" else "Advanced  ›"
        advancedToggle.contentDescription = if (open) "Advanced settings, expanded" else "Advanced settings, collapsed"
    }

    private fun switchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        textSize = 15f
        setTextColor(Palette.TEXT)
        isChecked = checked
        minHeight = kit.dp(48)
        thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Palette.MINT, Color.WHITE))
        trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(Palette.MINT, Palette.LINE))
        setOnCheckedChangeListener { _, c -> onChange(c) }
    }

    // ---------------------------------------------------------------- actions

    private fun sendTyped() {
        val entry = commandEntry ?: return
        val t = input.text.toString().trim()
        if (t.isEmpty()) return
        EchoRuntime.orchestrator.onMainActivityTyped(t, entry)
        input.setText("")
        hideKeyboard()
    }

    private fun send(command: String) {
        val entry = commandEntry ?: return
        EchoRuntime.orchestrator.onMainActivityTyped(command, entry)
        hideKeyboard()
    }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun openFlow(f: Flow) {
        startActivity(Intent(this, FlowInspectorActivity::class.java).putExtra(FlowInspectorActivity.EXTRA_ID, f.id))
    }

    // ---------------------------------------------------------------- state

    private fun showState(s: UiState) {
        statusActions.removeAllViews()
        val detail: String?
        when (s.mode) {
            Mode.IDLE -> {
                badge("●", Palette.MINT, null)
                headline("Ready", Palette.TEXT, Palette.BG)
                detail = s.status.takeIf { it.isNotBlank() }
            }
            Mode.LISTENING -> {
                badge("●", Palette.CORAL, null)
                headline("Listening…", Palette.TEXT, Palette.CORAL_TINT)
                detail = "Say your command now."
            }
            Mode.TEACHING -> {
                badge("● REC", Color.WHITE, Palette.CORAL)
                headline("Learning…", CORAL_DARK, Palette.CORAL_TINT)
                detail = "${s.status}\nDo it in the app and stop before paying, then tap ✓ Done. Say \"undo\" to drop the last step."
                statusActions.addView(buttonRow(
                    kit.primaryButton("✓ Done", Palette.MINT) { EchoRuntime.orchestrator.onDonePressed() }.apply { layoutParams = halfWidth(end = 4) },
                    kit.secondaryButton("Stop", Palette.RED) { EchoRuntime.orchestrator.onStopPressed() }.apply { layoutParams = halfWidth(start = 4) },
                ))
            }
            Mode.RUNNING -> {
                badge("●", Palette.MINT, null)
                headline("Working on it…", Palette.TEXT, Palette.MINT_TINT)
                detail = s.status.takeIf { it.isNotBlank() && it != "Working on it…" }
                statusActions.addView(kit.secondaryButton("Stop", Palette.RED) { EchoRuntime.orchestrator.onStopPressed() })
            }
            Mode.ASKING -> {
                badge("?", Palette.INK, Palette.GOLD)
                headline(s.question ?: s.status, GOLD_DARK, Palette.GOLD_TINT)
                detail = if (s.choices.isEmpty()) "Answer out loud, or type your answer below." else "Answer out loud, tap a choice, or type below."
                if (s.choices.isNotEmpty()) {
                    statusActions.addView(LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        s.choices.forEach { c -> addView(tapChip(c, Palette.INK, Color.WHITE) { EchoRuntime.orchestrator.onChoice(c) }) }
                    })
                }
            }
        }
        statusDetail.text = detail ?: ""
        statusDetail.visibility = if (detail.isNullOrBlank()) View.GONE else View.VISIBLE
        statusActions.visibility = if (statusActions.childCount == 0) View.GONE else View.VISIBLE
    }

    private fun badge(label: String, color: Int, fill: Int?) {
        statusBadge.text = label
        statusBadge.setTextColor(color)
        statusBadge.background = fill?.let { kit.rounded(it, 12f) }
        statusBadge.setPadding(if (fill != null) kit.dp(8) else 0, kit.dp(3), kit.dp(if (fill != null) 8 else 2), kit.dp(3))
    }

    private fun headline(value: String, color: Int, boxTint: Int) {
        statusHeadline.text = value
        statusHeadline.setTextColor(color)
        statusBox.background = kit.rounded(boxTint, 14f)
    }

    /** Half of a two-button row. (No top margin here: it clipped the buttons; see [buttonRow].) */
    private fun halfWidth(start: Int = 0, end: Int = 0) = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginStart = kit.dp(start)
        marginEnd = kit.dp(end)
    }

    /** Two buttons side by side, with the gap above on the row itself. */
    private fun buttonRow(a: View, b: View) = kit.row(a, b).apply {
        setPadding(0, kit.dp(10), 0, 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun refresh() {
        val connected = EchoRuntime.service != null
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val keep = batteryUnrestricted()
        markStep(accessStep, 1, connected)
        markStep(micStep, 2, mic)
        markStep(keepStep, 3, keep)
        // Stopped by the phone: say so, since the switch in Settings still looks on.
        val stopped = serviceEnabledButStopped()
        val switchedOff = !connected && !stopped && EchoRuntime.prefs.everConnected
        accessStep.title.text = when {
            stopped -> "Your phone stopped EchoFlow"
            switchedOff -> "Your phone switched EchoFlow off"
            else -> "Turn on EchoFlow in Accessibility"
        }
        accessStep.note.text = when {
            stopped -> "It's still switched on, but not running (some phones do this when an app is swiped away or the phone saves battery). Open Accessibility settings, turn $serviceName off, then on again."
            switchedOff -> "This happens when an app is force-closed or the phone saves battery. Turn $serviceName back on, then allow it in the background (step 3) so it stays on."
            else -> "Lets EchoFlow see the screen and tap for you."
        }
        setupCard.visibility = if (connected && mic && keep) View.GONE else View.VISIBLE
        readyCard.visibility = if (connected && mic) View.VISIBLE else View.GONE

        val guard = when (val state = EchoRuntime.guard.currentState) {
            GuardState.Armed -> "armed"
            is GuardState.Tripped -> "handed off (${state.trip.kind})"
        }
        val snapshot = EchoRuntime.snapshots.current()
        val relayOn = BuildConfig.AI_RELAY_URL.isNotBlank()
        val relayReady = relayOn && (EchoRuntime.prefs.relayInstallToken.isNotBlank() ||
            (BuildConfig.DEBUG && BuildConfig.AI_RELAY_URL.startsWith("http://")))
        val geminiOn = EchoRuntime.prefs.geminiKey.isNotBlank() || BuildConfig.GEMINI_API_KEY.isNotBlank() || relayReady
        keyStatus.text = when {
            EchoRuntime.prefs.geminiKey.isNotBlank() -> "✓ Gemini is on with your key."
            BuildConfig.GEMINI_API_KEY.isNotBlank() -> "✓ Gemini is on (key built into this APK)."
            relayOn && EchoRuntime.prefs.relayInstallToken.isNotBlank() -> "Beta token saved for shared AI help (limited per day)."
            relayOn -> "Shared AI help needs your beta token. Local matching remains available."
            else -> "Off: EchoFlow matches commands on the phone and confirms looser wordings first."
        }
        debugInfo.text = "Accessibility service: ${if (connected) "on" else "off"} · Mic: ${if (mic) "allowed" else "not allowed"}\n" +
            "Screen: ${snapshot?.packageName ?: "—"} · ${snapshot?.diagnostics?.summary() ?: "—"}\n" +
            "Verdict: ${EchoRuntime.guard.lastVerdict?.summary() ?: "—"} · Guard: $guard\n" +
            "Paraphrase AI: ${when { !geminiOn -> "off — no key, local matching only"; EchoRuntime.prefs.geminiKey.isBlank() && BuildConfig.GEMINI_API_KEY.isBlank() -> "on (shared relay)"; else -> "on (Gemini, ${BuildConfig.GEMINI_MODEL})" }}" +
            "\nRestricted settings hint: ${if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) "may apply" else "n/a"}"
    }

    private fun reloadStoredData() {
        jobs += scope.launch {
            // Each store publishes its own failure so an unreadable lesson directory does not
            // prevent history from loading (or vice versa).
            try { EchoRuntime.orchestrator.flows.all() } catch (e: StorageException) { }
            try { EchoRuntime.orchestrator.runs.recent() } catch (e: StorageException) { }
        }
    }

    private fun showStoredData(lessons: StoreSnapshot<Flow>, history: StoreSnapshot<RunRecord>) {
        val flows = lessons.records
        showExamples(flows)

        flowsBox.removeAllViews()
        storageNotice(flowsBox, lessons, "lesson")
        if (!lessons.loaded && !lessons.loadFailed) flowsBox.addView(kit.caption("Loading saved lessons…"))
        else if (flows.isEmpty() && !lessons.loadFailed && lessons.unreadableFiles == 0) flowsBox.addView(emptyFlowsCard())
        flows.forEach { flowsBox.addView(flowCard(it)) }

        lastRunBox.removeAllViews()
        storageNotice(lastRunBox, history, "run history")
        if (!history.loaded && !history.loadFailed) lastRunBox.addView(kit.caption("Loading run history…"))
        else if (history.records.isNotEmpty() || (!history.loadFailed && history.unreadableFiles == 0)) {
            lastRunBox.addView(lastRunCard(history.records.firstOrNull()))
        }
    }

    private fun storageNotice(container: LinearLayout, snapshot: StoreSnapshot<*>, kind: String) {
        val notices = listOfNotNull(
            "Couldn't refresh $kind data. Previously loaded data, if any, is shown.".takeIf { snapshot.loadFailed },
            "${snapshot.unreadableFiles} $kind files couldn't be read. They have been kept; readable records are shown.".takeIf { snapshot.unreadableFiles > 0 },
            "Recent $kind changes couldn't be saved. Existing saved data has been kept.".takeIf { snapshot.writeFailed },
        )
        if (notices.isEmpty()) return
        container.addView(kit.caption(notices.joinToString("\n")).apply { setTextColor(Palette.RED) })
        container.addView(kit.secondaryButton("Reload saved data") { reloadStoredData() })
    }

    // ---------------------------------------------------------------- examples

    private fun showExamples(flows: List<Flow>) {
        examplesBox.removeAllViews()
        if (flows.isNotEmpty()) {
            examplesTitle.text = "Try saying"
            flows.mapNotNull { it.examples.firstOrNull() }.distinct().take(3).forEach { ex ->
                examplesBox.addView(tapChip("“${ex.replaceFirstChar { it.uppercase() }}”", Palette.INK, Palette.CORAL_TINT) { send(ex) })
            }
        } else {
            examplesTitle.text = "Try teaching (tap to fill the box, then Send)"
            TEACH_EXAMPLES.forEach { ex ->
                examplesBox.addView(tapChip("“${ex.replaceFirstChar { it.uppercase() }}”", Palette.INK, Palette.BG) {
                    input.setText(ex)
                    input.setSelection(ex.length)
                    input.requestFocus()
                })
            }
        }
        listOf("What can you do?", "Did the last run succeed?").forEach { q ->
            examplesBox.addView(tapChip(q, Palette.INK, Palette.CORAL_TINT) { send(q) })
        }
    }

    /** A chip big enough to tap comfortably (48dp+), wrapping to two lines for long commands. */
    private fun tapChip(label: String, color: Int, tint: Int, onClick: () -> Unit) = kit.chip(label, color, tint, onClick).apply {
        textSize = 14f
        minHeight = kit.dp(48)
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        setPadding(kit.dp(14), kit.dp(8), kit.dp(14), kit.dp(8))
        (layoutParams as LinearLayout.LayoutParams).topMargin = kit.dp(8)
        contentDescription = "Say: $label"
    }

    // ---------------------------------------------------------------- learned flows

    private fun flowCard(f: Flow): View {
        val app = f.appLabel ?: f.appPackage
        val (circle, letterColor) = appColors(f)
        val icon = kit.iconCircle(app.firstOrNull()?.uppercase() ?: "?", circle, 44).apply {
            setTextColor(letterColor)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val chips = mutableListOf<View>(
            kit.chip(app, Palette.INK, Palette.LINE),
            kit.chip("${f.steps.size} steps", Palette.INK, Palette.LINE),
        )
        f.slots.forEach { chips += kit.chip(Words.slotName(it.name), MINT_DARK, Palette.MINT_TINT) }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            // The taught values ("margherita", "brik oven"), highlighted as the parts that can change.
            addView(kit.text(Words.template(f.template, taught(f), f.appLabel), 16f, bold = true))
            addView(kit.chipRows(chips, perRow = 3))
        }
        val chevron = kit.text("›", 24f, Palette.MUTED).apply { setPadding(kit.dp(8), 0, 0, 0) }
        return kit.card {
            addView(kit.row(icon, body, chevron, gravity = Gravity.CENTER_VERTICAL))
            minimumHeight = kit.dp(64)
            isClickable = true
            foreground = RippleDrawable(ColorStateList.valueOf(0x22000000), null, kit.rounded(Color.WHITE, 18f))
            contentDescription = "${Words.template(f.template, taught(f), f.appLabel).toString().replace(Regex("\\s+"), " ").trim()}, in $app, ${f.steps.size} steps. Open details."
            setOnClickListener { openFlow(f) }
        }
    }

    private fun taught(f: Flow) = f.slots.associate { it.name to it.taughtValue }

    /** Circle colour and letter colour per app. */
    private fun appColors(f: Flow): Pair<Int, Int> {
        val key = "${f.appPackage} ${f.appLabel ?: ""}".lowercase()
        return when {
            "zomato" in key -> 0xFFE23744.toInt() to Color.WHITE
            "swiggy" in key -> 0xFFFC8019.toInt() to Palette.INK
            "amazon" in key -> Palette.GOLD to Palette.INK
            else -> Palette.INK to Color.WHITE
        }
    }

    private fun emptyFlowsCard() = kit.card {
        addView(kit.text("Nothing learned yet", 17f, bold = true))
        addView(kit.caption("Teach me a task once and I'll do it again whenever you ask.").apply { setPadding(0, kit.dp(2), 0, kit.dp(6)) })
        listOf(
            "Say \"teach\" and your command.",
            "Do it in the app, stop before paying.",
            "Tap ✓ Done.",
        ).forEachIndexed { i, step ->
            addView(kit.row(
                kit.iconCircle("${i + 1}", Palette.CORAL_TINT, 28).apply {
                    setTextColor(CORAL_DARK)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                },
                kit.body(step).apply { layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f) },
            ).apply { setPadding(0, kit.dp(6), 0, 0) })
        }
    }

    // ---------------------------------------------------------------- last run

    private fun lastRunCard(run: RunRecord?) = kit.card {
        if (run == null) {
            addView(kit.body("No runs yet."))
            addView(kit.caption("After you ask EchoFlow to do something, you'll see how it went here."))
            return@card
        }
        val (label, color, tint) = Words.status(run.status)
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(run.startedAtMs))
        addView(kit.row(
            kit.chip(label, color, tint).apply { (layoutParams as LinearLayout.LayoutParams).topMargin = 0 },
            kit.caption(time),
        ))
        addView(kit.body(run.spokenSummary()).apply { setPadding(0, kit.dp(10), 0, 0) })
        // Stopped short: what was on the screen (redacted), and one tap to try again.
        if (run.sawOnScreen.isNotEmpty()) {
            addView(kit.caption("What I saw: " + run.sawOnScreen.joinToString(" · ")).apply { setPadding(0, kit.dp(8), 0, 0) })
        }
        if (!run.succeeded && run.status != com.echoflow.core.runlog.RunStatus.CANCELLED) {
            addView(buttonRow(
                kit.secondaryButton("🔊  Say it") { send("what happened last time") }.apply {
                    contentDescription = "Say what happened last time"
                    layoutParams = halfWidth(end = 4)
                },
                kit.primaryButton("Try again", Palette.MINT) { send(run.utterance) }.apply {
                    contentDescription = "Try the last command again"
                    layoutParams = halfWidth(start = 4)
                },
            ))
        } else addView(kit.secondaryButton("🔊  Say it") { send("what happened last time") }.apply {
            contentDescription = "Say what happened last time"
        })
        if (run.events.isNotEmpty()) {
            val events = kit.text(run.events.joinToString("\n") { "• $it" }, 12f, Palette.MUTED).apply {
                typeface = Typeface.MONOSPACE
                setPadding(kit.dp(12), kit.dp(10), kit.dp(12), kit.dp(10))
                background = kit.rounded(Palette.BG, 10f)
                visibility = if (showRunDetails) View.VISIBLE else View.GONE
            }
            val toggle = kit.text(if (showRunDetails) "Hide details" else "Details  ›", 14f, Palette.INK_SOFT, bold = true).apply {
                minHeight = kit.dp(48)
                accessibilityDelegate = Kit.ROLE_BUTTON
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, kit.dp(6), 0, kit.dp(6))
                isClickable = true
                contentDescription = if (showRunDetails) "Hide run details" else "Show run details"
            }
            toggle.setOnClickListener {
                showRunDetails = !showRunDetails
                events.visibility = if (showRunDetails) View.VISIBLE else View.GONE
                toggle.text = if (showRunDetails) "Hide details" else "Details  ›"
                toggle.contentDescription = if (showRunDetails) "Hide run details" else "Show run details"
            }
            addView(toggle)
            addView(events)
        }
    }

    private companion object {
        /** Darker shades of the palette for text, so it stays readable on white and tints. */
        const val MINT_DARK = 0xFF0E7C70.toInt()
        const val CORAL_DARK = 0xFFC8431F.toInt()
        const val GOLD_DARK = 0xFF8A5A00.toInt()

        val TEACH_EXAMPLES = listOf(
            "teach order a margherita pizza from dominos on zomato",
            "teach add a phone charger to my cart on amazon",
        )
    }
}
