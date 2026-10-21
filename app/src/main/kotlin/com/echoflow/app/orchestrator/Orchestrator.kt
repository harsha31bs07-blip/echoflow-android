package com.echoflow.app.orchestrator

import android.content.Context
import android.util.Log
import com.echoflow.app.EchoRuntime
import com.echoflow.app.llm.GeminiClient
import com.echoflow.app.llm.CommandMatching
import com.echoflow.app.llm.CommandScreenSafety
import com.echoflow.app.llm.CommandGateLog
import com.echoflow.app.store.FlowStore
import com.echoflow.app.store.RunStore
import com.echoflow.app.store.StorageException
import com.echoflow.app.teach.TeachingRecorder
import com.echoflow.core.decision.Decision
import com.echoflow.core.decision.DecisionLayer
import com.echoflow.core.flow.Flow
import com.echoflow.core.nlu.Candidate
import com.echoflow.core.nlu.IntentMatcher
import com.echoflow.core.nlu.MetaIntent
import com.echoflow.core.nlu.Utterances
import com.echoflow.core.replay.ReplayEngine
import com.echoflow.core.replay.ReplayResult
import com.echoflow.core.runlog.RunRecord
import com.echoflow.core.runlog.RunStatus
import com.echoflow.core.safety.ResumeResult
import com.echoflow.core.safety.Trip
import com.echoflow.core.teach.FlowCompiler
import com.echoflow.core.text.TextNormalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

enum class Mode { IDLE, LISTENING, TEACHING, RUNNING, ASKING }

data class UiState(
    val mode: Mode = Mode.IDLE,
    val status: String = "Say a command, or \"teach\" and a new one.",
    val question: String? = null,
    val choices: List<String> = emptyList(),
)

/**
 * The session state machine (M16): routes each utterance to teaching, a meta command, or
 * match → decide → replay, and owns the voice conversation for questions.
 */
class Orchestrator(context: Context) {
    private val app = context.applicationContext
    // A bug in one command must never take down the accessibility service with it.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main + kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
            Log.e(TAG, "command failed")
        },
    )
    private val matcher = IntentMatcher()
    // A key pasted in the app wins; a build-time key (local.properties) is the fallback.
    private val gemini = GeminiClient(
        apiKey = { EchoRuntime.prefs.geminiKey.ifBlank { com.echoflow.app.BuildConfig.GEMINI_API_KEY } },
        installToken = { EchoRuntime.prefs.relayInstallToken },
    )
    private val commandMatching = CommandMatching(matcher, ::commandScreenAllowed, gemini::matchIntent)
    internal val flows = FlowStore(app)
    internal val runs = RunStore(app)

    /** Replay memory, e.g. the delivery address picked last time per app. */
    val memory: android.content.SharedPreferences = app.getSharedPreferences("echoflow_memory", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> get() = _state

    private var recorder: TeachingRecorder? = null
    private val commands = CommandSession()

    /** Counts presses of Speak, so only the newest listening session updates the state. */
    @Volatile private var listenSession = 0

    @Volatile private var typedAnswer: kotlinx.coroutines.CompletableDeferred<String?>? = null

    val activeRecorder: TeachingRecorder? get() = recorder
    val busy: Boolean get() = commands.isBusy || _state.value.mode != Mode.IDLE

    private val voice get() = EchoRuntime.service?.voice

    init {
        EchoRuntime.guard.addTripListener { trip -> onTrip(trip) }
    }

    fun status(text: String) {
        _state.value = _state.value.copy(status = text)
    }

    private fun launchCommand(entry: MainActivityCommandEntry? = null, block: suspend () -> Unit): Boolean = commands.start(scope) { operation ->
        if (com.echoflow.app.BuildConfig.DEBUG) Log.i(TAG, "command event=start id=${operation.id}")
        try {
            if (entry == null) block() else withContext(entry) { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageException) {
            operation.update { _state.value = UiState(Mode.IDLE, requireNotNull(e.message)) }
        } catch (e: Exception) {
            Log.e(TAG, "command failed")
            operation.update { _state.value = UiState(Mode.IDLE, "Something went wrong: ${e.javaClass.simpleName}. Please try again.") }
        } finally {
            operation.update {
                if (_state.value.mode != Mode.TEACHING) {
                    _state.value = _state.value.copy(mode = Mode.IDLE, question = null, choices = emptyList())
                }
            }
            if (com.echoflow.app.BuildConfig.DEBUG) Log.i(TAG, "command event=end id=${operation.id}")
        }
    }

    private suspend fun currentOperation(): CommandSession.Operation {
        val context = currentCoroutineContext()
        context.ensureActive()
        return requireNotNull(context[CommandSession.Operation]).also { it.ensureCurrent() }
    }

    // ---------------- entry points ----------------

    /** Bubble "Speak" button. While a question is open, the answer goes to the question. */
    fun onSpeakPressed() = speakPressed(null)

    internal fun onMainActivitySpeakPressed(entry: MainActivityCommandEntry) = speakPressed(entry)

    private fun speakPressed(entry: MainActivityCommandEntry?) {
        if (commands.isBusy || _state.value.mode == Mode.ASKING || _state.value.mode == Mode.RUNNING) return
        // Each press is its own session; an older one that ends later must not reset the state.
        val session = ++listenSession
        launchCommand(entry) {
            val operation = currentOperation()
            val before = if (_state.value.mode == Mode.LISTENING) Mode.IDLE else _state.value.mode
            _state.value = _state.value.copy(mode = if (before == Mode.TEACHING) Mode.TEACHING else Mode.LISTENING, status = "Listening…")
            val text = listen()
            operation.ensureCurrent()
            if (session != listenSession) return@launchCommand
            if (before != Mode.TEACHING) _state.value = _state.value.copy(mode = Mode.IDLE)
            if (text.isNullOrBlank()) {
                status(when {
                    voice?.recognitionAvailable == false -> "Speech recognition isn't available on this phone"
                    voice?.lastCancelled == true -> "Okay, I stopped listening."
                    else -> "I didn't catch that. Tap the sound-wave button to try again."
                })
                return@launchCommand
            }
            handle(text)
        }
    }

    fun onTyped(text: String) = typed(text, null)

    internal fun onMainActivityTyped(text: String, entry: MainActivityCommandEntry) = typed(text, entry)

    private fun typed(text: String, entry: MainActivityCommandEntry?) {
        if (matcher.meta(text) == MetaIntent.Stop) { stop(); return }
        typedAnswer?.let { if (!it.isCompleted) { it.complete(text); voice?.stopSpeaking(); voice?.cancelListening(); return } }
        if (!launchCommand(entry) { handle(text) }) {
            status("A command is already in progress. Tap Stop to cancel it before starting another.")
        }
    }

    /** A choice button in the bubble. */
    fun onChoice(choice: String) {
        val answer = typedAnswer?.takeIf { it.isActive } ?: return
        answer.complete(choice)
        // Answered before the question finished: stop reading it out and go on at once.
        voice?.stopSpeaking()
        voice?.cancelListening()
    }

    fun onDonePressed() = finishRecording("user")

    fun onStopPressed() = stop()

    // ---------------- routing ----------------

    private suspend fun handle(text: String) {
        currentOperation()
        status("“$text”")
        val meta = matcher.meta(text)
        if (meta == MetaIntent.Stop) { stop(); return }
        if (_state.value.mode == Mode.TEACHING) {
            if (TextNormalizer.normalize(text) in RELAY_WORDS) {
                val r = recorder
                if (r != null && EchoRuntime.service != null) {
                    EchoRuntime.service?.startTapRelay(r)
                    teachingCaption("Recording your taps myself now")
                    return say("Okay, I'll record your taps myself from now on. If I missed one, go back and tap it again.")
                }
            }
            if (TextNormalizer.normalize(text) in UNDO_WORDS) {
                val removed = recorder?.undo()
                return say(if (removed == null) "There's nothing to undo yet." else "Okay, I removed: $removed.")
                    .also { teachingCaption(if (removed == null) "Nothing to undo" else "Removed: $removed") }
            }
            when (meta) {
                MetaIntent.Done -> finishTeaching("user")
                MetaIntent.Stop -> cancelTeaching()
                else -> say("I'm still learning. Keep tapping, then say done.")
            }
            return
        }
        _state.value = _state.value.copy(mode = Mode.RUNNING)
        when (meta) {
            is MetaIntent.Teach -> startTeaching(meta.utterance)
            MetaIntent.Report -> reportLastRun()
            MetaIntent.ListFlows -> listFlows()
            MetaIntent.Stop -> stop()
            MetaIntent.Continue -> resumeAfterHandOff()
            MetaIntent.Done -> say("I'm not learning anything right now.")
            null -> command(text)
        }
    }

    private suspend fun command(raw: String) {
        currentOperation()
        _state.value = UiState(Mode.RUNNING, "Matching command…")
        // A fresh look at the screen first (the cached one can be a step behind): never start from a
        // payment, OTP, login or unreadable screen. Then a new command is the user's go-ahead to
        // re-arm the guard (after a checkout hand-off). AI matching has its own, stricter check.
        val fresh = freshCommandScreen()
        if (fresh != null && !safeToStartFrom(fresh)) return
        if (!prepareGuard(fresh)) return
        // "Don't order…": nothing to do (it used to be read as an order for "dont …").
        if (Utterances.isNegated(raw)) return say("Okay, I won't do anything.")
        // "Forget the pizza one": delete a learned flow, after a yes.
        FORGET.find(TextNormalizer.normalize(raw))?.let { m -> return forget(m.groupValues[1]) }
        val all = flows.all()
        if (all.isEmpty()) {
            if (flows.state.value.unreadableFiles > 0) return say("I couldn't read your saved lessons. Their files have been kept; check the app for details.")
            offerTeach(raw, "I don't know how to \"$raw\" yet. Want to teach me? Say yes, then show me.")
            return
        }
        // "…with extra cheese", "…and pay with UPI": not part of any name; said back instead.
        val split = Utterances.splitExtras(raw)
        val text = split.command
        val note = listOfNotNull(
            split.extras.takeIf { it.isNotEmpty() }?.let { "I can't choose extras like \"${it.joinToString("\", \"")}\", so I'll add it as the app offers it; you can change it in the cart." },
            "I never pay, so I'll stop at payment for you.".takeIf { split.wantsPayment },
        ).joinToString(" ")
        status("Matching “$text”…")
        val candidates = candidatesFor(text, all)
        val d = DecisionLayer.decide(text, candidates)
        // Two tasks in one sentence ("search lofi on youtube and order a pizza from brik oven"):
        // only when the whole sentence isn't itself a clear match, and each half is.
        if (!(d is Decision.Proceed && d.candidate.source in setOf("exact", "template"))) {
            compound(text, all)?.let { (first, second) -> return runBoth(first, second, raw) }
        }
        when (d) {
            is Decision.Proceed -> runFlow(d.candidate, raw, note)
            is Decision.Confirm -> {
                val a = askUser(d.question, listOf("yes", "no"))
                if (a != null && ReplayEngine.isYes(a)) runFlow(d.candidate, raw, note) else say("Okay, I won't do that.")
            }
            is Decision.Disambiguate -> {
                val labels = d.options.map { DecisionLayer.describe(it) }
                val a = askUser(d.question, labels)
                val chosen = a?.let { pick(it, d.options) }
                if (chosen != null) runFlow(chosen, raw, note) else say("Okay, I'll leave it.")
            }
            is Decision.OfferTeach -> offerTeach(raw, d.message)
        }
    }

    private suspend fun commandScreenAllowed(): Boolean {
        val operation = currentOperation()
        val capture = EchoRuntime.service?.captureForCommand()
        operation.ensureCurrent()
        val decision = CommandScreenSafety.evaluateCommand(capture, EchoRuntime.guard, currentCoroutineContext()[MainActivityCommandEntry])
        CommandGateLog.write(decision, com.echoflow.app.BuildConfig.DEBUG) { tag, message -> Log.i(tag, message) }
        return decision == com.echoflow.core.safety.AiScreenPolicy.Decision.ALLOWED
    }

    private suspend fun candidatesFor(text: String, all: List<Flow>): List<Candidate> {
        val candidates = commandMatching.match(text, all)
        currentOperation()
        Log.i(TAG, "candidate count=${candidates.size}")
        return candidates
    }

    /** "X and Y" / "X then Y" where both X and Y are clear matches on their own (no AI needed). */
    private fun compound(text: String, all: List<Flow>): Pair<Candidate, Candidate>? {
        val words = text.split(' ')
        for (k in words.indices) {
            if (words[k] != "and" && words[k] != "then") continue
            val left = words.take(k).joinToString(" ")
            val right = words.drop(k + 1).let { if (it.firstOrNull() == "then") it.drop(1) else it }.joinToString(" ")
            if (left.split(' ').size < 3 || right.split(' ').size < 3) continue
            val a = (DecisionLayer.decide(left, matcher.match(left, all)) as? Decision.Proceed)?.candidate ?: continue
            val b = (DecisionLayer.decide(right, matcher.match(right, all)) as? Decision.Proceed)?.candidate ?: continue
            return a to b
        }
        return null
    }

    /** One task, then the next: only if the first one finished (not at a payment screen). */
    private suspend fun runBoth(first: Candidate, second: Candidate, raw: String) {
        say("That's two things. I'll do them one at a time: first ${DecisionLayer.describe(first)}, then ${DecisionLayer.describe(second)}.")
        when (runFlow(first, raw)) {
            RunStatus.COMPLETED -> runFlow(second, raw)
            RunStatus.HANDED_OFF -> say("The first one is waiting for you to pay. When you're done, ask me to ${DecisionLayer.describe(second)}.")
            else -> say("The first one didn't finish, so I didn't start ${DecisionLayer.describe(second)}.")
        }
    }

    /** T12: never run anything; on "yes", start learning this very command. */
    private suspend fun offerTeach(text: String, question: String) {
        val a = askUser(question, listOf("yes", "no"))
        if (a != null && ReplayEngine.isYes(a)) startTeaching(text) else say("Okay. Say teach and the command whenever you want to show me.")
    }

    private fun pick(answer: String, options: List<Candidate>): Candidate? {
        val t = TextNormalizer.tokens(answer)
        val ordinals = listOf(setOf("first", "one", "1"), setOf("second", "two", "2"), setOf("third", "three", "3"))
        ordinals.forEachIndexed { i, words -> if (t.any { it in words } && i < options.size) return options[i] }
        options.firstOrNull { c -> t.any { w -> (c.flow.appLabel ?: c.flow.appPackage).lowercase().contains(w) && w.length > 2 } }?.let { return it }
        return options.maxByOrNull { c -> TextNormalizer.tokens(DecisionLayer.describe(c)).count { it in t } }
            ?.takeIf { c -> TextNormalizer.tokens(DecisionLayer.describe(c)).count { it in t } > 0 }
    }

    // ---------------- teaching ----------------

    private suspend fun startTeaching(raw: String) {
        var utterance = Utterances.stripTeachPrefix(raw)
        if (utterance.isBlank()) {
            utterance = askUser("What command should this answer to? For example, order two garlic bread.") ?: return say("Okay, not learning anything.")
        }
        if (!prepareGuard()) return
        currentOperation()
        val service = EchoRuntime.service ?: return say("Please turn on the EchoFlow accessibility service first.")
        lateinit var recording: TeachingRecorder
        recording = TeachingRecorder(
            utterance = utterance,
            ownPackage = app.packageName,
            capture = { service.captureNow() },
            previous = { EchoRuntime.snapshots.current() },
            onCommitTap = { what -> scope.launch { finishRecording("PAYMENT", "You reached the pay button ($what), so I stopped recording before it.", recording) } },
            // Live caption: what was just learned, so a wrong tap is noticed (and "undo" fixes it).
            onRecorded = { what -> if (recorder === recording) teachingCaption("Got it: $what") },
            // The screen changed with no tap reported (W1). Pop-ups also appear on their own
            // (Zomato's address sheet), so don't switch the tap relay on automatically: suggest it.
            onTapsHidden = {
                scope.launch(Dispatchers.Main) {
                    if (recorder === recording) teachingCaption("If I'm missing your taps, say \"record my taps\"")
                }
            },
        )
        recorder = recording
        _state.value = UiState(Mode.TEACHING, "Teaching “$utterance” — show me, then say done")
        // The command names an installed app ("… on Zomato", "… on play store"): open it now,
        // fresh, as replays will. Saves finding it, and the flow starts where replays start.
        val named = appNamedIn(utterance)
        if (named != null && openFresh(named.first)) {
            say("Okay, show me in ${named.second}. Tap Done when you're finished. I never pay.")
        } else {
            say("Okay, open the app and show me. Tap Done when you're finished. I never pay.")
        }
    }

    /**
     * The installed app the command names, as package to label: "… on Zomato" beats a restaurant that
     * also has an app ("from Domino's"), then the longest name wins.
     */
    private fun appNamedIn(utterance: String): Pair<String, String>? {
        val pm = app.packageManager
        val launcher = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        return runCatching { pm.queryIntentActivities(launcher, 0) }.getOrDefault(emptyList())
            .asSequence()
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { (pkg, _) -> pkg != app.packageName }
            .mapNotNull { (pkg, label) ->
                val full = TextNormalizer.normalize(label)
                // "Google Play Store" is said "play store"; single short words ("Phone") are too common.
                val names = listOf(full, full.removePrefix("google ")).filter { it.length >= 4 }.distinct()
                names.mapNotNull { n -> Utterances.appMentionRank(utterance, n)?.let { rank -> Triple(pkg, label, rank * 100 + n.length) } }
                    .maxByOrNull { it.third }
            }
            .maxByOrNull { it.third }
            ?.let { it.first to it.second }
    }

    private fun openFresh(pkg: String): Boolean {
        val intent = app.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
        return runCatching { (EchoRuntime.service ?: app).startActivity(intent) }.isSuccess
    }

    private suspend fun finishTeaching(endedAt: String, note: String? = null) {
        currentOperation()
        val rec = recorder ?: return
        recorder = null
        EchoRuntime.service?.stopTapRelay()
        // Pressing Done on a cart/checkout screen means "the flow ends at checkout".
        val endedAt = if (endedAt == "user" && EchoRuntime.snapshots.current()?.let { EchoRuntime.guard.classify(it).isCheckout } == true) "CHECKOUT" else endedAt
        _state.value = UiState(Mode.IDLE, "Saving…")
        val actions = rec.snapshotActions()
        if (actions.isEmpty()) {
            say("I didn't see any taps, so nothing was saved.")
            return
        }
        val pkg = actions.groupingBy { it.packageName }.eachCount().maxByOrNull { it.value }?.key
        val label = pkg?.let { p -> runCatching { app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(p, 0)).toString() }.getOrNull() }
        val result = withContext(Dispatchers.Default) {
            runCatching { FlowCompiler().compile("f${System.currentTimeMillis()}", rec.utterance, actions, label, endedAt, System.currentTimeMillis()) }
        }.getOrElse {
            say("Something went wrong saving that flow: ${it.message}")
            return
        }
        Log.i(TAG, "compiled ${actions.size} actions -> ${result.flow.steps.size} steps")
        currentOperation()
        flows.save(result.flow)
        val f = result.flow
        val slotText = if (f.slots.isEmpty()) "Nothing in it can be changed." else "You can change the " + f.slots.joinToString(", ") { if (it.name == "qty") "quantity" else it.name } + "."
        val n = result.dropped.size
        val noise = when (n) { 0 -> ""; 1 -> " I ignored 1 accidental or unneeded tap."; else -> " I ignored $n accidental or unneeded taps." }
        status("Learned: “${f.examples.firstOrNull() ?: f.template}” (${f.steps.size} steps)")
        val learned = f.examples.firstOrNull() ?: f.template
        say((note?.let { "$it " } ?: "") + "Learned: $learned. I saved ${f.steps.size} steps. $slotText$noise You can see it in the EchoFlow app.")
    }

    private suspend fun cancelTeaching() {
        recorder = null
        EchoRuntime.service?.stopTapRelay()
        _state.value = UiState()
        say("Okay, I discarded that.")
    }

    private fun onTrip(trip: Trip) {
        // Teaching only ends on screens that need the user (payment, OTP, password, login).
        if (recorder != null && trip.kind != com.echoflow.core.safety.SensitiveKind.OPAQUE_UNKNOWN) {
            val recording = recorder
            scope.launch { finishRecording(trip.kind.name, "This is ${trip.kind.spoken}, so I stopped recording.", recording) }
        }
    }

    private fun finishRecording(endedAt: String, note: String? = null, expected: TeachingRecorder? = recorder) {
        if (expected == null || recorder !== expected) return
        cancelConversation()
        launchCommand { if (recorder === expected) finishTeaching(endedAt, note) }
    }

    // ---------------- replay ----------------

    private suspend fun runFlow(c: Candidate, utterance: String, note: String = ""): RunStatus? {
        val operation = currentOperation()
        if (!prepareGuard()) return null
        operation.ensureCurrent()
        // B2: the same steps in another app of the same kind (never saved over the taught flow).
        val flow = c.targetApp?.let { c.flow.retargeted(it, DecisionLayer.appLabel(it)) } ?: c.flow
        val slots = c.slots.filterValues { it.isNotBlank() }
        _state.value = UiState(Mode.RUNNING, "Running “${DecisionLayer.describe(c)}”")
        say("Okay, ${DecisionLayer.describe(c)}." + if (note.isBlank()) "" else " $note")
        operation.ensureCurrent()
        val started = System.currentTimeMillis()
        var lastStep: Pair<Int, String>? = null
        var result: ReplayResult? = null
        try {
            result = withContext(Dispatchers.Default) {
                // With a Gemini key, a step stuck on an unfamiliar screen gets AI help (checked and gated).
                val advisor = if (gemini.enabled) com.echoflow.core.replay.RecoveryAdvisor { gemini.adviseRecovery(it) } else null
                val popupRules = !(com.echoflow.app.BuildConfig.DEBUG && EchoRuntime.debugPopupRulesOff)
                ReplayEngine(AppReplayHost(this@Orchestrator, operation) { at, what -> lastStep = at to what },
                    EchoRuntime.guard, advisor = advisor, popupRules = popupRules).run(flow, slots)
            }
        } catch (e: CancellationException) {
            val (at, what) = lastStep ?: (0 to null)
            result = ReplayResult(RunStatus.CANCELLED, "Stopped at step $at, as you asked.", at, flow.steps.size, what, emptyList())
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "replay crashed")
            result = ReplayResult(RunStatus.HALTED, "Something went wrong: ${e.javaClass.simpleName}", 0, flow.steps.size, null, emptyList())
        } finally {
            // Only persistence survives cancellation; an old result must never speak or reset UI.
            result?.let { completed ->
                withContext(NonCancellable) {
                    saveRun(operation.id, flow, utterance, slots, started, completed, learnPhrase = c.targetApp == null,
                        matchedBy = if (c.source == "llm") "understood with AI help" else null)
                }
            }
        }
        operation.ensureCurrent()
        val completed = requireNotNull(result)
        operation.update { _state.value = UiState(Mode.RUNNING, completed.message) }
        if (completed.status == RunStatus.HANDED_OFF) {
            operation.update { EchoRuntime.service?.highlightPayButton() }
        }
        say(completed.message)
        return completed.status
    }

    private suspend fun saveRun(operationId: Long, flow: Flow, utterance: String, slots: Map<String, String>, started: Long, r: ReplayResult, learnPhrase: Boolean = true, matchedBy: String? = null) {
        runs.save(
            RunRecord(
                id = flow.id, utterance = utterance, flowId = flow.id, flowName = flow.template, slots = slots,
                startedAtMs = started, endedAtMs = System.currentTimeMillis(), status = r.status,
                stoppedAtStep = r.stoppedAtStep, totalSteps = r.totalSteps, stepDescription = r.stepDescription,
                message = r.message, events = listOfNotNull(matchedBy) + r.events, sawOnScreen = r.sawOnScreen,
            ),
        )
        if (com.echoflow.app.BuildConfig.DEBUG) Log.i(TAG, "command event=run id=$operationId status=${r.status.name}")
        // Learn successful paraphrases so they match exactly next time (T3).
        val norm = TextNormalizer.normalize(utterance)
        if (learnPhrase && (r.status == RunStatus.HANDED_OFF || r.status == RunStatus.COMPLETED) &&
            flow.examples.none { TextNormalizer.normalize(it) == norm } && slots == flow.slots.associate { it.name to it.taughtValue }
        ) {
            flows.learnExample(flow.id, norm)
        }
    }

    private fun cancelConversation(): Boolean {
        val cancelled = commands.cancel()
        ++listenSession
        voice?.stopSpeaking()
        voice?.cancelListening()
        typedAnswer?.complete(null)
        typedAnswer = null
        return cancelled
    }

    private fun stop() {
        val cancelled = cancelConversation()
        val teaching = recorder != null
        if (teaching) {
            recorder = null
            EchoRuntime.service?.stopTapRelay()
        }
        _state.value = UiState(Mode.IDLE, if (teaching) "Okay, I discarded that." else if (cancelled) "Stopped" else "Nothing is running.")
    }

    private suspend fun resumeAfterHandOff() {
        val snap = EchoRuntime.snapshots.current() ?: return
        when (val r = EchoRuntime.guard.resume(snap, userConfirmed = true)) {
            ResumeResult.Resumed -> say("Okay, I'm ready again.")
            ResumeResult.NotTripped -> say("I'm ready.")
            is ResumeResult.StillSensitive -> say("This is still ${r.verdict.primaryKind?.spoken ?: "a sensitive screen"}. Please finish it yourself first.")
            ResumeResult.NeedsUserConfirmation -> Unit
        }
    }

    /** The app screen in front right now, or null for EchoFlow's own screens (or no capture). */
    private suspend fun freshCommandScreen(): com.echoflow.core.model.ScreenSnapshot? {
        val operation = currentOperation()
        val capture = EchoRuntime.service?.captureForCommand()
        operation.ensureCurrent()
        return (capture as? com.echoflow.app.llm.CommandScreenCapture.External)?.snapshot
    }

    private suspend fun safeToStartFrom(snap: com.echoflow.core.model.ScreenSnapshot): Boolean {
        val verdict = EchoRuntime.guard.classify(snap)
        if (!verdict.isSensitive) return true
        EchoRuntime.guard.onSnapshot(snap) // trip now, as the screen watcher would
        say("You're on ${verdict.primaryKind?.spoken ?: "a sensitive screen"}. Please finish it yourself first, then ask again.")
        return false
    }

    /** A new command from the user re-arms the guard, but only away from sensitive screens. */
    private suspend fun prepareGuard(fresh: com.echoflow.core.model.ScreenSnapshot? = null): Boolean {
        if (!EchoRuntime.guard.isTripped) return true
        val snap = fresh ?: EchoRuntime.snapshots.current() ?: return true
        return when (val r = EchoRuntime.guard.resume(snap, userConfirmed = true)) {
            is ResumeResult.StillSensitive -> {
                say("You're on ${r.verdict.primaryKind?.spoken ?: "a sensitive screen"}. Please leave it first, then ask again.")
                false
            }
            else -> true
        }
    }

    private suspend fun reportLastRun() {
        val last = runs.last()
        val incomplete = runs.state.value.unreadableFiles > 0
        say(when {
            last != null -> (if (incomplete) "Some history couldn't be read. From the last readable record: " else "") + last.spokenSummary()
            incomplete -> "I couldn't read the saved run history. Its files have been kept."
            else -> "I haven't run anything yet."
        })
    }

    private suspend fun listFlows() {
        val all = flows.all()
        // Said with the taught values ("order a garlic bread on dominos"), never as "{item}", plus what can change.
        val incomplete = flows.state.value.unreadableFiles > 0
        say((if (incomplete) "Some saved lessons couldn't be read. " else "") +
            if (all.isEmpty()) { if (incomplete) "Their files have been kept." else "I haven't learned anything yet." } else "I know ${all.size}: " + all.joinToString("; ") { f ->
            val taught = DecisionLayer.describe(Candidate(f, 1.0, f.slots.associate { it.name to it.taughtValue }, "list"))
            val change = f.slots.map { it.name }.filter { it != "qty" }
            if (change.isEmpty()) taught else "$taught (you can change the ${change.joinToString(" and ")})"
        })
    }

    // ---------------- voice ----------------

    suspend fun askUser(question: String, choices: List<String> = emptyList()): String? = withContext(Dispatchers.Main) {
        val operation = currentOperation()
        val previous = _state.value
        Log.i(TAG, "asking user; choice count=${choices.size}")
        _state.value = previous.copy(mode = Mode.ASKING, question = question, choices = choices, status = question)
        val deferred = kotlinx.coroutines.CompletableDeferred<String?>()
        typedAnswer = deferred
        if (com.echoflow.app.BuildConfig.DEBUG) Log.i(TAG, "command event=ask id=${operation.id}")
        try {
            coroutineScope {
                // Speech is a child of this question and ends when its command is cancelled.
                val speaking = launch { voice?.speak(question) }
                while (speaking.isActive && !deferred.isCompleted) kotlinx.coroutines.delay(40)
                if (deferred.isCompleted) { speaking.cancel(); voice?.stopSpeaking() }
                for (attempt in 0 until 2) {
                    if (deferred.isCompleted) break
                    if (attempt > 0) voice?.speak("Sorry, I didn't catch that. $question")
                    val heard = voice?.listen()
                    operation.ensureCurrent()
                    if (heard != null && !deferred.isCompleted) deferred.complete(heard)
                }
                if (deferred.isCompleted) deferred.await() else null
            }
        } finally {
            deferred.cancel()
            if (typedAnswer === deferred) {
                typedAnswer = null
                operation.update {
                    _state.value = _state.value.copy(mode = previous.mode.let { if (it == Mode.ASKING) Mode.IDLE else it }, question = null, choices = emptyList())
                }
            }
        }
    }

    private suspend fun listen(): String? {
        val operation = currentOperation()
        return voice?.listen().also { operation.ensureCurrent() }
    }

    suspend fun say(text: String) = withContext(Dispatchers.Main) {
        val operation = currentOperation()
        status(text)
        voice?.speak(text)
        operation.ensureCurrent()
    }

    internal fun sayAsync(text: String, operation: CommandSession.Operation) {
        operation.update {
            status(text)
            voice?.speakAsync(text)
        }
    }

    private suspend fun forget(what: String) {
        val words = TextNormalizer.tokens(what).filter { it !in setOf("the", "one", "flow", "task", "about", "that", "my") }
        val all = flows.all()
        val hit = all.maxByOrNull { f -> words.count { w -> TextNormalizer.tokens(f.template + " " + (f.appLabel ?: "")).any { it.startsWith(w) } } }
            ?.takeIf { f -> words.isNotEmpty() && words.any { w -> TextNormalizer.tokens(f.template + " " + (f.appLabel ?: "")).any { it.startsWith(w) } } }
            ?: return say(if (all.isEmpty()) "I haven't learned anything yet." else "I couldn't tell which one. Say \"what can you do\" to hear them.")
        val name = DecisionLayer.describe(Candidate(hit, 1.0, hit.slots.associate { it.name to it.taughtValue }, "exact"))
        val a = askUser("Forget how to $name? Say yes or no.", listOf("yes", "no"))
        if (a != null && ReplayEngine.isYes(a)) {
            currentOperation()
            flows.delete(hit.id)
            say("Okay, I forgot how to $name.")
        } else say("Okay, I'll keep it.")
    }

    private fun teachingCaption(line: String) {
        val r = recorder ?: return
        if (_state.value.mode != Mode.TEACHING) return
        val n = r.count
        _state.value = _state.value.copy(status = "$line · $n step${if (n == 1) "" else "s"} so far")
    }

    private companion object {
        val FORGET = Regex("^(?:please )?(?:forget|delete|remove|unlearn)(?: how to)? (.+)$")
        // Speech recognition often hears "taps" as "tab" or "tabs"; "clicks" is heard more reliably.
        val RELAY_WORDS = setOf("record my taps", "record taps", "record the taps", "record my tabs", "record tabs",
            "record my tap", "record my tab", "record my clicks", "record clicks", "record the clicks",
            "you missed my tap", "you are missing my taps", "youre missing my taps")
        val UNDO_WORDS = setOf("undo", "undo that", "undo it", "undo last step", "undo the last step", "remove last step", "remove the last step", "scratch that", "go back one step")
        const val TAG = "EchoOrchestrator"
    }
}
