package com.echoflow.core.replay

import com.echoflow.core.flow.Descriptors
import com.echoflow.core.flow.ElementDescriptor
import com.echoflow.core.flow.ElementResolver
import com.echoflow.core.flow.Flow
import com.echoflow.core.flow.Resolution
import com.echoflow.core.flow.SlotDef
import com.echoflow.core.flow.SourceSlots
import com.echoflow.core.flow.Step
import com.echoflow.core.flow.fill
import com.echoflow.core.gateway.ActionOutcome
import com.echoflow.core.gateway.GateContext
import com.echoflow.core.gateway.PlannedAction
import com.echoflow.core.model.ScreenSnapshot
import com.echoflow.core.nlu.IntentMatcher
import com.echoflow.core.model.UiElement
import com.echoflow.core.model.WindowType
import com.echoflow.core.runlog.RunStatus
import com.echoflow.core.safety.AiScreenPolicy
import com.echoflow.core.safety.EmptySheet
import com.echoflow.core.safety.GuardState
import com.echoflow.core.safety.GestureSafety
import com.echoflow.core.safety.SafetyGuard
import com.echoflow.core.safety.SafetyLexicon
import com.echoflow.core.safety.SensitiveKind
import com.echoflow.core.safety.Trip
import com.echoflow.core.text.TextNormalizer
import kotlinx.coroutines.CancellationException

/** What the replay engine needs from the device. Implemented by the app; faked in tests. */
interface ReplayHost {
    fun current(): ScreenSnapshot?

    /** A fresh capture for AI checks; a failed capture must not fall back to cached content. */
    suspend fun captureForAi(): ScreenSnapshot?

    /** Waits for a snapshot newer than [afterId] and then for the screen to go quiet. */
    suspend fun awaitSettled(afterId: Long, timeoutMs: Long): ScreenSnapshot?

    suspend fun perform(action: PlannedAction, context: GateContext): ActionOutcome

    /** Speaks a question and returns the user's answer text, or null if none. */
    suspend fun ask(question: String, choices: List<String> = emptyList()): String?

    fun say(text: String)

    fun progress(step: Int, total: Int, description: String) {}

    /** Small persistent memory (e.g. the delivery address chosen last time, per app). */
    fun recall(key: String): String? = null
    fun remember(key: String, value: String) {}

    fun nowMs(): Long = System.currentTimeMillis()

    /** False when the phone has no working internet connection. */
    fun online(): Boolean = true
}

data class ReplayResult(
    val status: RunStatus,
    val message: String,
    /** 1-based index of the step being worked on when the run ended. */
    val stoppedAtStep: Int,
    val totalSteps: Int,
    val stepDescription: String?,
    val events: List<String>,
    /** When the run stopped short: what was on screen (see [ReplayEngine.whatISaw]). */
    val sawOnScreen: List<String> = emptyList(),
)

/**
 * Replays a taught [Flow] step by step: resolve the element → act through the gateway →
 * wait for the screen to settle. When a target is missing it tries, in order: skipping ahead
 * (the step wasn't needed this time), dismissing a popup, submitting typed text, scrolling,
 * waiting — and otherwise asks a specific question or stops with a specific reason. It never
 * taps anything it isn't confident about.
 */
class ReplayEngine(
    private val host: ReplayHost,
    private val guard: SafetyGuard,
    private val resolver: ElementResolver = ElementResolver(),
    private val stepBudgetMs: Long = STEP_BUDGET_MS,
    /** Optional AI help when a step is stuck on an unfamiliar screen (see [consultAdvisor]). */
    private val advisor: RecoveryAdvisor? = null,
    /** Built-in pop-up closing. Off only in debug testing, to exercise the [advisor] on real pop-ups. */
    private val popupRules: Boolean = true,
) {
    private val events = mutableListOf<String>()

    /** Field typed into most recently, for "press enter" when results don't appear. */
    private var lastTyped: ElementDescriptor? = null

    /** The value typed most recently ("brik oven"), for opening the matching result. */
    private var lastTypedValue: String? = null

    /** Things the user should hear at the end ("I kept the size that was already selected."). */
    private val notes = mutableListOf<String>()
    /** The AI helper suggested something unsafe once: it isn't asked again in this run. */
    private var advisorDistrusted = false
    /** Labels of elements the AI helper suggested that changed nothing (not suggested again). */
    private val noEffect = mutableSetOf<String>()
    /** The product opened as "the first result", and options the app had already chosen. */
    private var pickedName: String? = null
    private var variants: List<String> = emptyList()

    private val risk = com.echoflow.core.safety.ActionRiskClassifier()

    /** "Already in your cart" is decided at most once per run. */
    private var alreadyInCartNoted = false
    /** The ADD step skipped for a visible existing item, valid only for its next confirmation. */
    private var skippedExistingItemAdd: Pair<Int, String>? = null

    /** The address sheet is answered at most once per run. */
    private var addressHandled = false

    /** Evidence of a saved-address tap actually performed during this run, consumed once. */
    private data class SelectedAddressTap(val name: String, val packageName: String?, val descriptors: List<ElementDescriptor>)
    private var selectedAddressTap: SelectedAddressTap? = null

    /** The options sheet is asked about at most once per run. */
    private var customisationHandled = false
    /** A real options confirmation completed by recovery, for its associated taught step. */
    private data class CompletedItemOptions(val stepIndex: Int, val item: String, val packageName: String?)
    private var completedItemOptions: CompletedItemOptions? = null

    suspend fun run(flow: Flow, slotValues: Map<String, String>): ReplayResult {
        events.clear()
        notes.clear()
        lastTyped = null
        lastTypedValue = null
        addressHandled = false
        selectedAddressTap = null
        alreadyInCartNoted = false
        skippedExistingItemAdd = null
        customisationHandled = false
        completedItemOptions = null
        val slots = slotValues.toMutableMap()
        val steps = flow.steps
        var i = 0
        try {
            while (i < steps.size) {
                val step = steps[i]
                // With the values filled in: "Type brik oven into the text box", not "{restaurant}".
                host.progress(i + 1, steps.size, slots.entries.fold(step.description) { d, (k, v) -> d.replace("{$k}", v) })
                when (val r = runStep(flow, steps, i, slots)) {
                    is StepResult.Done -> {
                        if (step is Step.LaunchApp) ensureAddress(flow, slots)?.let { return result(it.status, it.message, i, steps) }
                        i++
                    }
                    is StepResult.SkipTo -> {
                        events += "step ${i + 1} not needed this time; continued at step ${r.index + 1}"
                        i = r.index
                    }
                    is StepResult.Stop -> return result(r.status, r.message, i, steps)
                    StepResult.Retry -> Unit // runStep resolves retries itself; never returned here
                }
            }
        } catch (e: CancellationException) {
            throw e
        }
        // A flow that ends by typing a search: submit it (the teacher pressed enter/search, which
        // isn't reported as a tap). Only in a clearly search-like field: in a chat or note, Enter can send.
        val typedLast = lastTyped
        if (typedLast != null && steps.lastOrNull() is Step.TypeText) {
            host.current()?.let { s ->
                resolver.resolve(s, typedLast, slots, editableOnly = true)?.takeIf { isSearchField(s.elements[it.index], steps, steps.lastIndex) }?.let { f ->
                    events += "pressed enter on the search field"
                    act(PlannedAction.ImeEnter(s.id, f.index), GateContext(explicitlyTaught = true, resolverConfidence = f.score), s)
                }
            }
        }
        // All steps done: are we at the payment boundary?
        var final = readable(host.awaitSettled(host.current()?.id ?: 0, 1_500) ?: host.current())
        // The last tap can open a dialog (replace cart), an options sheet or an address sheet.
        repeat(3) {
            val s = final ?: return@repeat
            val stop: StepResult.Stop? = when {
                decisionDialog(s) != null -> handleDecisionDialog(s, decisionDialog(s)!!) as StepResult.Stop?
                customisationSheet(s) != null -> handleCustomisation(s, slots)
                !addressHandled && addressOptions(s).isNotEmpty() -> { addressHandled = true; handleAddressSheet(s, flow, slots) }
                else -> return@repeat
            }
            if (stop != null) return result(stop.status, stop.message, steps.size - 1, steps)
            final = readable(host.awaitSettled(s.id, 2_000) ?: host.current())
        }
        (guard.currentState as? GuardState.Tripped)?.let {
            return result(statusFor(it.trip), it.trip.handOffMessage, steps.size - 1, steps)
        }
        if (final != null) {
            // Taught to end at checkout or payment: the cart can arrive a moment after the last tap.
            if (flow.endedAt in setOf("CHECKOUT", "PAYMENT") && !guard.classify(final).isCheckout) final = awaitCheckout(final)
            if (guard.classify(final).isCheckout) {
                adjustQuantity(final, flow, slots)?.let { return result(it.status, it.message, steps.size - 1, steps) }
                final = awaitCheckout(readable(host.current()) ?: final)
            }
            guard.handOffAtCheckout(final)?.let { return result(RunStatus.HANDED_OFF, it.handOffMessage, steps.size - 1, steps) }
            // Taught to end at checkout, but the app's cart button didn't report its tap while
            // teaching (custom views): open the cart ourselves. Navigating toward payment is allowed.
            if (flow.endedAt == "CHECKOUT") {
                openCart(final)?.let { opened ->
                    var cart = readable(opened) ?: opened
                    cart = awaitCheckout(cart)
                    if (guard.classify(cart).isCheckout) {
                        adjustQuantity(cart, flow, slots)?.let { return result(it.status, it.message, steps.size - 1, steps) }
                        cart = awaitCheckout(readable(host.current()) ?: cart)
                    }
                    guard.handOffAtCheckout(cart)?.let { return result(RunStatus.HANDED_OFF, it.handOffMessage, steps.size - 1, steps) }
                }
                (guard.currentState as? GuardState.Tripped)?.let { return result(statusFor(it.trip), it.trip.handOffMessage, steps.size - 1, steps) }
            }
        }
        return result(RunStatus.COMPLETED, doneMessage(steps), steps.size - 1, steps)
    }

    /** "Done." plus what was added and any option the app chose by itself (Amazon's size). */
    private fun doneMessage(steps: List<Step>): String {
        val name = pickedName
        val last = steps.last()
        val adds = isAddTap(last) || (last is Step.Tap && last.pick == "add_to_cart") || (last is Step.Tap && TextNormalizer.viewIdTokens(last.target.viewId).let { "add" in it && ("cart" in it || "bag" in it) })
        if (name == null || !adds) return "Done. I finished all ${steps.size} steps."
        val chosen = if (variants.isEmpty()) "" else " The app chose ${variants.joinToString(" and ")}; change it in the cart if you want something else."
        return if (name == "the first result") "Done. I added the first result to the cart.$chosen" else "Done. I added \"$name\" to the cart.$chosen"
    }

    private sealed interface StepResult {
        data object Done : StepResult
        data class SkipTo(val index: Int) : StepResult
        data object Retry : StepResult
        data class Stop(val status: RunStatus, val message: String) : StepResult
    }

    private suspend fun runStep(flow: Flow, steps: List<Step>, i: Int, slots: MutableMap<String, String>): StepResult {
        val step = steps[i]
        if (step is Step.LaunchApp) return launch(step, steps, slots)

        // A slot this step needs but the command didn't give (bonus B3: ask mid-flow).
        val slotName = when (step) {
            is Step.Tap -> step.slot
            is Step.TypeText -> step.slot
            is Step.RepeatTap -> step.slot
            else -> null
        }
        if (slotName != null && slots[slotName].isNullOrBlank()) {
            val snap = host.current()
            val choices = if (step is Step.Tap && snap != null) optionsLike(snap, step.target) else emptyList()
            val def = flow.slots.firstOrNull { it.name == slotName }
            val q = slotQuestion(slotName, def) + if (choices.isNotEmpty()) " I can see: ${choices.joinToString(", ")}." else ""
            val answer = host.ask(q, choices)?.trim()
            if (answer.isNullOrBlank()) return StepResult.Stop(RunStatus.NO_ANSWER, "I needed the ${slotWord(slotName, def)} and didn't get an answer.")
            slots[slotName] = if (slotName == "qty") (answer.toIntOrNull() ?: wordNumber(answer) ?: 1).toString() else slotAnswer(answer, def)
            events += "asked for $slotName: ${slots[slotName]}"
        }

        // Reset after dialogs and questions: time spent waiting for the user doesn't count.
        var started = host.nowMs()
        var scrolls = 0
        var triedIme = false
        var closedKeyboard = false
        var triedDismiss = 0
        var askedAboutValue = false
        var staleRetries = 0
        var blankSince: Long? = null
        // Twice at most: a bottom "Search" tab, then the box at the top of that page (Play Store).
        var openSearchTries = 0
        var closedEmptySheet = false
        var openedResults = 0
        var lastOpen: String? = null
        var triedRetry = false
        var advised = 0
        var triedDeliveryHome = false
        // A recorded tap on the editable field can survive while the preceding home-page
        // search-bar tap was missed. Treat that paired tap as search, not as a missing row.
        val taughtSearchFieldTap = isTaughtSearchFieldTap(step, steps.getOrNull(i + 1))
        val searchStep = isSearchTap(step) || taughtSearchFieldTap
        val taughtAddress = taughtSavedAddressName(step, slots)
        val initialRestaurantSearch = flow.slots.any { it.name == "restaurant" } &&
            flow.slots.any { it.name == "item" } && steps.take(i).none { it is Step.TypeText } &&
            ((searchStep && (steps.getOrNull(i + 1) as? Step.TypeText)?.slot == "restaurant") ||
                step is Step.TypeText && step.slot == "restaurant")
        while (host.nowMs() - started < stepBudgetMs) {
            val snap = host.current() ?: return StepResult.Stop(RunStatus.HALTED, "I can't see the screen.")
            tripped()?.let { return it }
            val preview = guard.classify(snap)
            if (preview.kinds == setOf(SensitiveKind.OPAQUE_UNKNOWN) && !closedEmptySheet && EmptySheet.matches(snap)) {
                // An empty sheet left on screen (Zomato): Back closes it.
                closedEmptySheet = true
                events += "closed an empty sheet with back"
                act(PlannedAction.Back, GateContext(isRecovery = true), snap)
                host.awaitSettled(snap.id, 1_500)
                continue
            }
            if (preview.kinds == setOf(SensitiveKind.OPAQUE_UNKNOWN)) {
                // Blank frames during loading: give the app time to draw, counted from when the
                // screen went blank; only a screen that stays unreadable ends the run.
                val since = blankSince ?: host.nowMs().also { blankSince = it }
                if (host.nowMs() - since < OPAQUE_GRACE_MS) {
                    host.awaitSettled(snap.id, 1_000)
                    continue
                }
            } else {
                blankSince = null
            }
            if (preview.isSensitive && guard.onSnapshot(snap).isSensitive) return tripped() ?: StepResult.Stop(RunStatus.HANDED_OFF, "Sensitive screen.")
            if (snap.packageName != null && snap.packageName != flow.appPackage && !isOwnOrSystem(snap.packageName)) {
                val app = flow.appLabel ?: "the app"
                // The home screen: the user left on purpose. Never press or tap anything there.
                if (isLauncher(snap.packageName)) {
                    return StepResult.Stop(RunStatus.HALTED, "You went to the home screen, so I stopped at step ${i + 1} and didn't tap anything else. Ask me again to start over.")
                }
                // Some other app came to the front: try back once, then stop.
                if (triedDismiss < 1) {
                    triedDismiss++
                    events += "another app (${snap.packageName}) came to the front; pressed back"
                    act(PlannedAction.Back, GateContext(isRecovery = true), snap)
                    continue
                }
                return StepResult.Stop(RunStatus.HALTED, "Another app opened on top of $app at step ${i + 1}, so I stopped without tapping anything in it.")
            }

            // Address recovery may have just performed this exact taught row tap. The
            // address sheet has closed, so searching or scrolling for it again is wrong.
            completedAddressTap(step, snap, slots)?.let { selected ->
                selectedAddressTap = null
                events += "taught delivery address ${selected.name} already selected"
                return StepResult.Done
            }

            // Dialogs that need the user's decision (T7): never auto-confirmed.
            val dialog = decisionDialog(snap)
            if (dialog != null) {
                handleDecisionDialog(snap, dialog)?.let { return it }
                started = host.nowMs()
                continue
            }
            // An options sheet this item has but the taught one didn't (L3): ask, then continue.
            // When the taught step is on the sheet itself ("Add item", a size), just do that.
            val sheet = customisationSheet(snap)
            val completedOptions = completedItemOptions
            val currentItem = slots["item"]
            if (isItemOptionsConfirmation(step) && sheet == null && completedOptions != null &&
                completedOptions.stepIndex == i - 1 && completedOptions.packageName == snap.packageName &&
                currentItem != null && completedOptions.item == TextNormalizer.normalize(currentItem) &&
                cartRow(snap, currentItem)?.first?.let { it > 0 } == true &&
                snap.appElements().any { it.visible && !it.editable && onScreen(snap, it) &&
                    ElementResolver.valueMatch(currentItem, it.label, emptyList()) >= 0.8 } &&
                steps.getOrNull(i + 1)?.let { cartBarFor(it, snap) } != null) {
                completedItemOptions = null
                events += "taught options confirmation already completed for $currentItem"
                return StepResult.Done
            }
            if (sheet != null && isItemOptionsConfirmation(step) && sheet.className.endsWith("Button") &&
                TextNormalizer.normalize(sheet.label).let { it == "add item" || it.startsWith("add item ") }) {
                // The price and row context change with the item. This live options
                // button is the taught confirmation, not a missing search result.
                handleCustomisation(snap, slots, i)?.let { return it }
                completedItemOptions = null
                return StepResult.Done
            }
            if (sheet != null && resolve(step, snap, slots)?.let { r -> snap.elements[r.index].windowId == sheet.windowId } != true) {
                handleCustomisation(snap, slots, i.takeIf { isAddTap(step) })?.let { return it }
                if (isAddTap(step)) return StepResult.Done
                started = host.nowMs()
                continue
            }
            // "Select delivery address" sheet: pick the {address} slot, or last time's, or ask (T6).
            if (addressOptions(snap).isNotEmpty() && !addressHandled) {
                addressHandled = true
                handleAddressSheet(snap, flow, slots)?.let { return it }
                started = host.nowMs()
                continue
            }
            // Skipping ADD for an existing item also makes its immediately following
            // options confirmation unnecessary. Require current item/count and cart
            // navigation evidence; a visible options sheet must still be handled.
            val existingAdd = skippedExistingItemAdd
            val existingItem = slots["item"]
            if (existingAdd?.first == i - 1 && existingItem != null &&
                existingAdd.second == TextNormalizer.normalize(existingItem) && sheet == null &&
                isItemOptionsConfirmation(step) &&
                resolve(step, snap, slots) == null && cartRow(snap, existingItem)?.first == 1 &&
                snap.appElements().any { it.visible && !it.editable && onScreen(snap, it) &&
                    ElementResolver.valueMatch(existingItem, it.label, emptyList()) >= 0.8 } &&
                steps.getOrNull(i + 1)?.let { cartBarFor(it, snap) } != null) {
                skippedExistingItemAdd = null
                events += "options confirmation not needed for $existingItem already in the cart"
                return StepResult.Done
            }

            // A saved-address row is absent when the delivery address is already set.
            // Never resolve its Home/Work name against navigation or scroll a ViewPager
            // looking for the sheet. Only the actual delivery-address bar is evidence.
            if (taughtAddress != null && addressOptions(snap).isEmpty()) {
                val bar = deliveryAddressBar(snap)
                if (bar == null) {
                    host.awaitSettled(snap.id, 1_000)
                    continue
                }
                if (addressBarNames(snap, bar, taughtAddress)) {
                    slots["address"] = taughtAddress
                    events += "taught delivery address $taughtAddress already selected in the delivery header"
                    return StepResult.Done
                }
                slots["address"] = taughtAddress
                openAddressBar(snap, bar, flow, slots)?.let { return it }
                selectedAddressTap = null
                events += "taught delivery address $taughtAddress selected via the delivery header"
                return StepResult.Done
            }

            // Some apps retain a different delivery subpage after launch. For the
            // first restaurant search only, return directly to the native Home tab
            // once, and verify that its search control really appears before typing.
            if (initialRestaurantSearch && searchOpener(snap) == null &&
                snap.appElements().none { it.visible && it.editable && !it.password && !isLocationBox(it) && onScreen(snap, it) }) {
                val home = deliveryHomeTab(snap)
                if (home != null && !triedDeliveryHome) {
                    triedDeliveryHome = true
                    returnToDeliveryHome(snap, home)?.let { return it }
                    continue
                }
            }

            // A taught "Add to cart" tap is found the same sturdy way (its place differs per product page).
            if (step is Step.Tap && (step.pick == "add_to_cart" || isCartButtonTap(step))) {
                val add = addToCartButton(snap)
                if (add != null) {
                    events += "tapped \"${add.label ?: "Add to cart"}\" (${add.viewId?.substringAfter(":id/") ?: add.className})"
                    variants = variantsOn(snap)
                    val r = perform(step, snap, Resolution(add.index, Descriptors.clickableFor(snap, add.index), 0.9, 0.0), slots)
                    if (r is StepResult.Retry && staleRetries++ < 3) continue
                    // Myntra asks for a size before the item goes in the bag.
                    if (r is StepResult.Done) handleSizeSheet()?.let { return it }
                    return if (r is StepResult.Retry) StepResult.Stop(RunStatus.HALTED, "The screen kept changing, so I stopped at step ${i + 1}.") else r
                }
            }
            // Results, not search suggestions: product cards are taken at once; any other kind of row
            // only once no keyboard is showing (the search was sent).
            if (step is Step.Tap && step.pick == "first") {
                val keyboardUp = snap.windows.any { it.type == WindowType.INPUT_METHOD && it.bounds.height > 200 }
                // Just typed and the keyboard is still up: the cards showing are trending picks
                // (Myntra), not results. Press enter first (below).
                // Product cards load a moment after the list's filter bar: other rows only after a wait.
                val first = if (keyboardUp && lastTyped != null && !triedIme) null
                    else topResult(snap, slots["item"], allowNonProducts = !keyboardUp && host.nowMs() - started > NON_PRODUCT_WAIT_MS)
                // Results that don't look like what was searched (Amazon shows related items for a
                // nonsense search, with no "no results" message): ask before adding anything.
                val want = slots["item"]
                if (first != null && want != null && !askedAboutValue && !resemblesSearch(snap, want)) {
                    askedAboutValue = true
                    val shown = cardTitle(snap, first)
                    events += "results for \"$want\" don't look like it (first: \"$shown\")"
                    val typedAt = steps.take(i).indexOfLast { it is Step.TypeText && it.slot == "item" }
                    val a = host.ask("I searched for \"$want\", but the results don't look like it. The first one is \"$shown\". Should I add that anyway, or what should I search for instead?")?.trim()
                    when {
                        a.isNullOrBlank() -> return StepResult.Stop(RunStatus.NO_ANSWER, "The results for \"$want\" didn't look right and I didn't get an answer, so I stopped at step ${i + 1} without adding anything.")
                        TextNormalizer.normalize(a) in setOf("no", "nothing", "stop", "cancel", "leave it", "never mind", "nevermind") ->
                            return StepResult.Stop(RunStatus.HALTED, "Okay. The results for \"$want\" didn't look right, so I stopped at step ${i + 1} without adding anything.")
                        isYes(a) || TextNormalizer.normalize(a).contains("anyway") -> events += "user said to add it anyway"
                        typedAt >= 0 -> {
                            slots["item"] = slotAnswer(a, flow.slots.firstOrNull { it.name == "item" })
                            events += "user asked for \"${slots["item"]}\" instead of \"$want\""
                            return StepResult.SkipTo(typedAt)
                        }
                        else -> return StepResult.Stop(RunStatus.HALTED, "The results for \"$want\" didn't look right, so I stopped at step ${i + 1}.")
                    }
                }
                if (first != null) {
                    events += "opened the first result: \"${first.label}\""
                    // Named only when the name shares a word with what was searched: a wrong name is worse than none.
                    pickedName = cardTitle(snap, first).takeIf { name ->
                        val words = TextNormalizer.tokens(slots["item"]).filter { it.length >= 3 }.map { it.removeSuffix("s") }
                        val have = TextNormalizer.tokens(name)
                        words.isEmpty() || words.any { w -> have.any { it.startsWith(w) || (w.length >= 4 && it.contains(w)) } }
                    } ?: "the first result"
                    val r = perform(step, snap, Resolution(first.index, Descriptors.clickableFor(snap, first.index), 0.8, 0.0), slots)
                    if (r is StepResult.Retry && staleRetries++ < 3) continue
                    return if (r is StepResult.Retry) StepResult.Stop(RunStatus.HALTED, "The screen kept changing, so I stopped at step ${i + 1}.") else r
                }
            }

            // The source is already open: Zomato's suggestion can open the restaurant itself,
            // skipping the results card that was taught next. The step after it (the menu's
            // Search) is here, and tapping the name again would open the restaurant's info page.
            // Only for a results-card tap after a different source tap (a repeated tap of the same
            // target is not "already open"), and only on the next step's own view id.
            val prev = steps.getOrNull(i - 1) as? Step.Tap
            if (step is Step.Tap && step.pick == null && step.slot in SourceSlots.names &&
                prev?.slot == step.slot && prev != step) {
                val next = steps.getOrNull(i + 1) as? Step.Tap
                val there = next?.takeIf { it.target.viewId != null }?.let { n -> resolve(n, snap, slots)?.takeIf { r ->
                    r.score >= SOURCE_OPEN_SCORE && snap.elements[r.index].viewId == n.target.viewId
                } }
                if (there != null) {
                    events += "${slots[step.slot] ?: step.slot} was already open"
                    return StepResult.Done
                }
            }

            val resolution = resolve(step, snap, slots)?.takeIf { r ->
                (!searchStep || onScreen(snap, snap.elements[r.index])) &&
                    (!taughtSearchFieldTap || snap.elements[r.index].let { it.editable && !isLocationBox(it) })
            }
                // The taught tap was the cart bar ("1 item added · Continue"), whose text changes
                // with the count and whose layout shifts after an options sheet: take the bar that's there.
                ?: cartBarFor(step, snap)?.also { events += "opened the cart via \"${shortName(snap, it.index)}\"" }
            if (resolution != null) {
                val r = perform(step, snap, resolution, slots, steps.getOrNull(i + 1))
                // The screen changed between finding the element and tapping it: find it again.
                if (r is StepResult.Retry && staleRetries++ < 3) continue
                return if (r is StepResult.Retry) StepResult.Stop(RunStatus.HALTED, "The screen kept changing, so I stopped at step ${i + 1}.") else r
            }


            // T10: the step right after searching for a value can't be found, and the app says it
            // found nothing (or nothing matching shows after a few seconds): ask for another value
            // right away instead of hunting (specific, and well inside 30 s).
            val typedBefore = steps.getOrNull(i - 1) as? Step.TypeText
            val searched = typedBefore?.slot?.let { slots[it] }
            if (searched != null && !askedAboutValue && step is Step.Tap && step.pick == null && openedResults == 0) {
                val waited = host.nowMs() - started
                // "No results" text only counts if nothing on screen matches what was searched: Zomato
                // lists the restaurant on top and says "Uh-oh! No results found!" under another
                // heading below it (e.g. when it's closed).
                val matchShown = firstResult(snap, searched) != null
                if (!matchShown && (noResults(snap) || (step.slot == null && triedIme && waited > QUICK_ASK_MS))) {
                    // Nothing found because nothing could load: say so, don't blame the value.
                    if (!host.online()) return StepResult.Stop(RunStatus.HALTED, offlineMessage(i))
                    askedAboutValue = true
                    val slotName = typedBefore.slot!!
                    val where = slots.entries.firstOrNull { it.key in SourceSlots.names && it.key != slotName }?.value?.let { " at $it" } ?: ""
                    events += "searched for \"$searched\"$where and found nothing"
                    return askInstead(flow, slots, slotName, searched, i - 1, i, "I searched for \"$searched\"$where but couldn't find it.")
                }
            }

            // The app's own error page ("Something went wrong. Try again"): retry once.
            if (!triedRetry) {
                val retry = retryButton(snap)
                if (retry != null) {
                    triedRetry = true
                    events += "the app showed an error; tapped \"${snap.elements[retry].label}\""
                    act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, retry)), GateContext(isRecovery = true), snap)
                    host.awaitSettled(snap.id, 3_000)
                    started = host.nowMs()
                    continue
                }
            }

            // A popup covering the screen (promo, rating, location): dismiss via whitelist.
            if (triedDismiss < 2 && popupRules) {
                val dismiss = dismissButton(snap)
                if (dismiss != null) {
                    triedDismiss++
                    events += "closed popup via \"${snap.elements[dismiss].let { it.label ?: it.viewId?.substringAfter(":id/") ?: "✕" }}\""
                    act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, dismiss)), GateContext(isRecovery = true), snap)
                    continue
                }
            }

            // A tap after the search (the cart bar) can sit under the keyboard that typing opened:
            // close the keyboard once before anything else. Right after typing, "enter" comes first.
            if (!closedKeyboard && step is Step.Tap && i > 0 && steps[i - 1] !is Step.TypeText &&
                snap.windows.any { it.type == WindowType.INPUT_METHOD && it.bounds.height > 200 }
            ) {
                closedKeyboard = true
                events += "closed the keyboard"
                act(PlannedAction.Back, GateContext(isRecovery = true), snap)
                host.awaitSettled(snap.id, 1_500)
                continue
            }

            // Typed text but the app wants "enter" before showing results.
            val typedField = lastTyped
            if (!triedIme && typedField != null) {
                triedIme = true
                lastTyped = null
                // The taught field, or (another app, B2) the box that has focus / the only one.
                val field = resolver.resolve(snap, typedField, slots, editableOnly = true)
                    ?: snap.appElements().filter { it.visible && it.editable && !it.password && !isLocationBox(it) }
                        .let { boxes -> boxes.firstOrNull { it.focused } ?: boxes.singleOrNull() }
                        ?.let { Resolution(it.index, it.index, FIELD_SCORE, 0.0) }
                val typedAt = (i downTo 0).firstOrNull { steps[it] is Step.TypeText } ?: -1
                if (field != null && isSearchField(snap.elements[field.index], steps, typedAt)) {
                    events += "pressed enter on the search field"
                    act(PlannedAction.ImeEnter(snap.id, field.index), GateContext(explicitlyTaught = true, resolverConfidence = field.score), snap)
                    continue
                }
            }

            // Typing step, but the field is hidden behind a "Search" button (its tap wasn't reported
            // while teaching): open search first. A taught tap on a search button that looks
            // different now (Zomato swaps it for a search bar once the menu scrolls) is the same.
            // (Only once no result for the text just typed is left to open: that comes first.)
            val searchTap = searchStep &&
                (openedResults >= MAX_RESULT_OPENS || lastTypedValue?.let { firstResult(snap, it) } == null)
            if ((step is Step.TypeText && openSearchTries < 2) || (searchTap && openSearchTries < 1)) {
                val opener = searchOpener(snap)
                if (opener != null) {
                    openSearchTries++
                    events += "opened search via \"${opener.label ?: opener.viewId}\""
                    val o = act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, opener.index)), GateContext(explicitlyTaught = true, resolverConfidence = 0.8), snap)
                    if (searchTap && o is ActionOutcome.Performed) return tripped() ?: StepResult.Done
                    continue
                }
            }
            // T7: the dish is already in the cart, so its row shows "− 1 +" where "ADD" was. Don't
            // add another; the cart step sets the quantity that was asked for.
            if (isAddTap(step) && !alreadyInCartNoted) {
                val item = slots["item"]
                if (item != null && cartRow(snap, item) != null) {
                    alreadyInCartNoted = true
                    skippedExistingItemAdd = i to TextNormalizer.normalize(item)
                    lastTypedValue = null
                    events += "$item was already in the cart; didn't add another"
                    notes += "$item was already in your cart, so I didn't add another one."
                    // Tapping ADD would have closed the search keyboard, which hides the cart bar.
                    if (snap.windows.any { it.type == WindowType.INPUT_METHOD }) {
                        events += "closed the keyboard"
                        act(PlannedAction.Back, GateContext(isRecovery = true), snap)
                        host.awaitSettled(snap.id, 1_500)
                    }
                    return StepResult.Done
                }
            }

            // After a search, the taught next element isn't on the results list: open the first
            // result that matches what was just typed ({restaurant} or {item}): result taps that
            // weren't reported while teaching. Twice at most (Zomato: suggestion, then the card).
            val item = lastTypedValue ?: slots["item"]
            if (openedResults < MAX_RESULT_OPENS && item != null && step is Step.Tap && step.slot == null && step.pick == null && steps.take(i).any { it is Step.TypeText }) {
                val result = firstResult(snap, item)
                // The match is there but its card says it can't be ordered ("Outside delivery
                // range", "Currently closed", "Sold out"): opening it leads nowhere, so say why and
                // ask for another one instead.
                val unavailable = result?.let { unavailableReason(snap, it) }
                if (result != null && unavailable != null && !askedAboutValue) {
                    askedAboutValue = true
                    val slotName = slots.entries.firstOrNull { it.value == item }?.key
                    val typedAt = steps.take(i).indexOfLast { it is Step.TypeText && it.slot == slotName }
                    val name = result.label!!.trim()
                    events += "\"$name\" says \"$unavailable\"; didn't open it"
                    if (slotName == null || typedAt < 0) {
                        return StepResult.Stop(RunStatus.HALTED, "$name says \"$unavailable\", so I stopped at step ${i + 1} without adding anything.")
                    }
                    return askInstead(flow, slots, slotName, name, typedAt, i, "$name says \"$unavailable\" right now.")
                }
                if (result != null) {
                    openedResults++
                    // Same screen, same result as the last open: the click was accepted and ignored
                    // (Zomato's result cards), so tap it for real this time.
                    val key = "${snap.activityName}|${result.label}|${result.bounds}"
                    val gesture = key == lastOpen
                    lastOpen = key
                    events += "opened the first result matching \"$item\"" + if (gesture) " (tapped)" else ""
                    act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, result.index), gesture = gesture), GateContext(explicitlyTaught = true, resolverConfidence = 0.8), snap)
                    // Let the next screen arrive before looking again (a second tap on the same
                    // row while it loads opens nothing new).
                    host.awaitSettled(snap.id, 3_000)
                    continue
                }
            }

            // Lookahead, last resort before scrolling: a later step is on screen, so this one was
            // optional this time. Only after a short wait, because persistent elements (bottom
            // navigation tabs, a cart icon) are visible on every screen.
            if (host.nowMs() - started > LOOKAHEAD_AFTER_MS && (scrolls >= MAX_SCROLLS || scrollableList(snap) == null)) {
                lookahead(steps, i, snap, slots)?.let { return StepResult.SkipTo(it) }
            }

            // A slot value that isn't on screen: scroll a bit, then ask with what we see.
            // (Not for a search button: scrolling hides it in some apps.)
            // Add to Cart sits a few screens down a product page: allow more scrolling there.
            val addToCartStep = step is Step.Tap && (step.pick == "add_to_cart" || isCartButtonTap(step))
            // (Never for typing: text fields sit at the top, and the list there is suggestions.)
            if (scrolls < (if (addToCartStep) MAX_PRODUCT_SCROLLS else MAX_SCROLLS) && !searchStep && step !is Step.TypeText) {
                val list = scrollableList(snap)
                if (list != null) {
                    scrolls++
                    val o = act(PlannedAction.Scroll(snap.id, list.index, forward = true), GateContext(isRecovery = true), snap)
                    events += "scrolled ${list.simpleClassName}" + if (o is ActionOutcome.Performed) "" else " (${describe(o)})"
                    if (addToCartStep && o is ActionOutcome.Performed) {
                        host.awaitSettled(snap.id, 1_200)
                        started = host.nowMs()
                    }
                    continue
                }
            }
            // (Not for "the first result": that's picked by position, so waiting for the list is right.)
            if (step is Step.Tap && step.slot != null && step.pick == null && !askedAboutValue) {
                askedAboutValue = true
                val options = optionsLike(snap, step.target)
                if (options.isNotEmpty()) {
                    val want = slots[step.slot].orEmpty()
                    val answer = host.ask("I can't find \"$want\". I can see: ${options.joinToString(", ")}. Which one should I pick?", options)
                    val chosen = answer?.let { a -> options.firstOrNull { ElementResolver.textMatch(it, a) > 0 || ElementResolver.textMatch(a, it) > 0 } }
                    if (chosen == null) return StepResult.Stop(RunStatus.NO_ANSWER, "I couldn't find \"$want\" and didn't get a choice I could use.")
                    slots[step.slot] = chosen
                    events += "user picked \"$chosen\" instead of \"$want\""
                    continue
                }
            }

            // Last resort, only when every recovery above has run out: an AI model looks at the
            // redacted screen and suggests one thing to try. Checked here, gated as usual.
            // (Not while a loading spinner is up: that screen is still arriving.)
            if (advisor != null && !advisorDistrusted && advised < MAX_ADVICE && host.nowMs() - started > ADVISE_AFTER_MS && !loading(snap)) {
                advised++
                val asked = host.nowMs()
                val o = consultAdvisor(flow, steps, i, snap, slots)
                // Waiting for the model's reply doesn't use up the step's time.
                started += host.nowMs() - asked
                when (o) {
                    AdviceOutcome.Acted -> continue
                    is AdviceOutcome.Finished -> return o.result
                    AdviceOutcome.Nothing -> Unit
                }
            }

            // Nothing to do but wait for the screen (loading).
            host.awaitSettled(snap.id, 1_500)
        }

        val snap = host.current()
        if (!host.online()) return StepResult.Stop(RunStatus.HALTED, offlineMessage(i))
        return StepResult.Stop(RunStatus.HALTED, stuckMessage(step, i, steps.size, snap, slots))
    }

    /**
     * Asks for another value for [slotName] (a restaurant, store or item) after [problem], and
     * goes back to the step that typed it ([retypeAt]); stops if the user says no.
     */
    private suspend fun askInstead(flow: Flow, slots: MutableMap<String, String>, slotName: String, was: String, retypeAt: Int, i: Int, problem: String): StepResult {
        // A restaurant or store asks for another place; an item asks what to get.
        val instead = if (slotName in SourceSlots.names) "Which $slotName should I use instead?" else "What should I get instead?"
        val answer = host.ask("$problem $instead")?.trim()
        val stopWords = setOf("no", "nothing", "stop", "cancel", "leave it", "never mind", "nevermind")
        if (answer.isNullOrBlank() || TextNormalizer.normalize(answer) in stopWords) {
            return StepResult.Stop(
                if (answer.isNullOrBlank()) RunStatus.NO_ANSWER else RunStatus.HALTED,
                "$problem So I stopped at step ${i + 1} without adding anything.",
            )
        }
        slots[slotName] = slotAnswer(answer, flow.slots.firstOrNull { it.name == slotName })
        events += "user asked for \"${slots[slotName]}\" instead of \"$was\""
        return StepResult.SkipTo(retypeAt)
    }

    /**
     * The status line on a search result's card when it can't be ordered right now ("Outside
     * delivery range", "Currently closed", "Sold out"), or null.
     */
    private fun unavailableReason(snap: ScreenSnapshot, result: UiElement): String? {
        val cardIndex = Descriptors.clickableFor(snap, result.index)
        val card = snap.elements[cardIndex].bounds
        val inside = snap.descendants(cardIndex).map { it.index }.toSet()
        return snap.appElements()
            .filter { e ->
                e.visible && e.label != null &&
                    (e.index in inside || card.height > 0 && e.bounds.let { it.left >= card.left && it.top >= card.top && it.right <= card.right && it.bottom <= card.bottom })
            }
            .mapNotNull { e -> e.label!!.trim().takeIf { l -> TextNormalizer.normalize(l).let { n -> n.split(' ').size <= 8 && UNAVAILABLE.any { n.contains(it) } } } }
            .firstOrNull()
    }

    /** What's on screen, for "did that tap change anything?". */
    private fun screenSignature(snap: ScreenSnapshot): Int =
        snap.appElements().filter { it.visible }.map { "${it.label}|${it.bounds.top / 40}" }.hashCode() * 31 + (snap.activityName?.hashCode() ?: 0)

    /** A visible progress spinner or bar: the screen is still loading. */
    private fun loading(snap: ScreenSnapshot) = snap.appElements().any { it.visible && it.className.endsWith("ProgressBar") }

    private sealed interface AdviceOutcome {
        data object Acted : AdviceOutcome
        data object Nothing : AdviceOutcome
        data class Finished(val result: StepResult) : AdviceOutcome
    }

    /**
     * Asks the [advisor] what to do on a screen EchoFlow can't place, and does it only if it's
     * safe: never on sensitive or checkout screens, only elements from the list it was shown,
     * only taps the risk check calls SAFE, and a "this is the step's button" answer needs
     * [ADVICE_TARGET_CONFIDENCE]. The action still goes through the safety gate.
     */
    private suspend fun consultAdvisor(flow: Flow, steps: List<Step>, i: Int, previous: ScreenSnapshot, slots: MutableMap<String, String>): AdviceOutcome {
        val a = advisor ?: return AdviceOutcome.Nothing
        if (!AiScreenPolicy.allows(previous, guard)) return AdviceOutcome.Nothing
        var snap = host.captureForAi() ?: return AdviceOutcome.Nothing
        if (!AiScreenPolicy.allows(snap, guard) || !sameAdviceScreen(previous, snap)) return AdviceOutcome.Nothing
        val items = RecoveryPrompt.screenItems(snap)
        if (items.isEmpty()) return AdviceOutcome.Nothing
        val step = steps[i]
        fun fill(s: String) = slots.entries.fold(s) { acc, (k, v) -> acc.replace("{$k}", v) }
        fun name(index: Int) = snap.elements[index].let { it.label ?: it.viewId?.substringAfter(":id/") ?: it.simpleClassName }
        // How the element looked when taught: its words and a little of the text around it.
        val target = stepTarget(step)?.let { d ->
            val words = (d.text ?: d.contentDescription)?.let { "\"${fill(it)}\"" }
            val near = d.context.filter { it.isNotBlank() }.take(3).map(::fill).takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "near ")
            listOfNotNull(words, near, d.viewId?.substringAfter(":id/")?.let { "view id $it" }).joinToString(", ").ifBlank { null }
        }
        val request = RecoveryRequest(
            task = fill(flow.template), step = fill(step.description), stepNumber = i + 1, totalSteps = steps.size,
            app = flow.appLabel, tried = events.toList(), screen = items,
            target = target, nextStep = steps.getOrNull(i + 1)?.description?.let(::fill),
            noEffect = items.filter { name(it.id) in noEffect }.map { it.id }.toSet(),
        )
        val advice = a.advise(request)
        val after = host.captureForAi() ?: return AdviceOutcome.Nothing
        if (!AiScreenPolicy.allows(after, guard) || !sameAdviceScreen(snap, after)) return AdviceOutcome.Nothing
        snap = after
        if (advice == null) {
            events += "asked the AI helper; no answer"
            return AdviceOutcome.Nothing
        }
        val ids = items.map { it.id }.toSet()
        // A suggestion that already changed nothing isn't tried twice.
        val suggested = (advice as? RecoveryAdvice.Dismiss)?.id ?: (advice as? RecoveryAdvice.Target)?.id
        if (suggested != null && suggested in ids && name(suggested) in noEffect) {
            events += "AI helper suggested \"${name(suggested)}\" again, which changed nothing before; ignored"
            return AdviceOutcome.Nothing
        }
        /** After the helper's tap: did anything on screen change? If not, remember that. */
        suspend fun changed(index: Int): Boolean {
            val after = host.awaitSettled(snap.id, 1_500) ?: host.current() ?: return true
            val same = screenSignature(after) == screenSignature(snap)
            if (same) {
                noEffect += name(index)
                events += "the screen didn't change after \"${name(index)}\""
            }
            return !same
        }
        fun safeTap(index: Int): Int? {
            if (index !in ids) return null
            val target = Descriptors.clickableFor(snap, index)
            val t = snap.elements[target]
            val ok = t.clickable && !t.editable && !t.password &&
                !isUnrelatedDeliveryMode(flow, snap, index) &&
                risk.assess(snap, t).risk == com.echoflow.core.safety.ActionRisk.SAFE &&
                risk.assess(snap, snap.elements[index]).risk == com.echoflow.core.safety.ActionRisk.SAFE
            return target.takeIf { ok }
        }
        return when (advice) {
            is RecoveryAdvice.Dismiss -> {
                val target = safeTap(advice.id)
                if (target == null) {
                    events += "AI helper suggested \"${if (advice.id in ids) name(advice.id) else "?"}\"; not safe to tap, ignored (no more AI help this run)"
                    advisorDistrusted = true
                    AdviceOutcome.Nothing
                } else {
                    events += "AI helper: closed \"${name(advice.id)}\" (${advice.reason})"
                    val o = act(PlannedAction.Click(snap.id, target), GateContext(isRecovery = true), snap)
                    if (o is ActionOutcome.Performed && changed(advice.id)) AdviceOutcome.Acted else AdviceOutcome.Nothing
                }
            }
            is RecoveryAdvice.Target -> {
                if (advice.id !in ids || !advice.confidence.isFinite() ||
                    advice.confidence !in ADVICE_TARGET_CONFIDENCE..1.0
                ) {
                    events += "AI helper wasn't sure enough (${"%.2f".format(advice.confidence)}); ignored"
                    return AdviceOutcome.Nothing
                }
                val e = snap.elements[advice.id]
                val resolution = when {
                    // An "ADD" / "Add to cart" step can only be something that says add.
                    step is Step.Tap && isAddTap(step) && !saysAdd(snap, Resolution(advice.id, Descriptors.clickableFor(snap, advice.id), 0.0, 0.0)) -> null
                    step is Step.Tap -> safeTap(advice.id)?.let { Resolution(advice.id, it, advice.confidence, 0.0) }
                    step is Step.TypeText && e.editable && !e.password -> Resolution(advice.id, advice.id, advice.confidence, 0.0)
                    else -> null
                }
                // Typing, and the AI points at a search button (not a box): open search with it.
                if (resolution == null && step is Step.TypeText && !e.editable &&
                    TextNormalizer.tokens(e.label).firstOrNull() == "search" && safeTap(advice.id) != null
                ) {
                    events += "AI helper: opened search via \"${name(advice.id)}\" (${advice.reason})"
                    val o = act(PlannedAction.Click(snap.id, safeTap(advice.id)!!), GateContext(isRecovery = true), snap)
                    return if (o is ActionOutcome.Performed) AdviceOutcome.Acted else AdviceOutcome.Nothing
                }
                if (resolution == null) {
                    // A suggestion that fails the safety check (screen text can mislead a model):
                    // don't ask again in this run.
                    if (step is Step.Tap && e.clickable && safeTap(advice.id) == null) advisorDistrusted = true
                    events += "AI helper suggested \"${name(advice.id)}\"; not usable for this step, ignored"
                    return AdviceOutcome.Nothing
                }
                events += "AI helper: \"${name(advice.id)}\" is this step (${advice.reason})"
                when (val r = perform(step, snap, resolution, slots, steps.getOrNull(i + 1))) {
                    is StepResult.Retry -> AdviceOutcome.Acted
                    // A tap that changed nothing didn't do the step: keep looking.
                    StepResult.Done -> if (step is Step.Tap && !changed(advice.id)) AdviceOutcome.Nothing else AdviceOutcome.Finished(r)
                    else -> AdviceOutcome.Finished(r)
                }
            }
            is RecoveryAdvice.Back -> {
                events += "AI helper: went back (${advice.reason})"
                act(PlannedAction.Back, GateContext(isRecovery = true), snap)
                AdviceOutcome.Acted
            }
            is RecoveryAdvice.Scroll -> scrollableList(snap)?.let { list ->
                events += "AI helper: scrolled (${advice.reason})"
                act(PlannedAction.Scroll(snap.id, list.index, forward = true), GateContext(isRecovery = true), snap)
                AdviceOutcome.Acted
            } ?: AdviceOutcome.Nothing
            is RecoveryAdvice.Wait -> {
                events += "AI helper: still loading (${advice.reason})"
                host.awaitSettled(snap.id, 2_000)
                AdviceOutcome.Acted
            }
            is RecoveryAdvice.Ask -> {
                val answer = host.ask(advice.question)?.trim()
                events += "asked (AI helper's question): ${advice.question} → ${answer ?: "no answer"}"
                when {
                    answer.isNullOrBlank() -> AdviceOutcome.Finished(StepResult.Stop(RunStatus.NO_ANSWER, "I asked: ${advice.question} I didn't get an answer, so I stopped at step ${i + 1}."))
                    TextNormalizer.tokens(answer).any { it in setOf("no", "stop", "cancel", "nothing") } ->
                        AdviceOutcome.Finished(StepResult.Stop(RunStatus.HALTED, "Okay, I stopped at step ${i + 1} without tapping anything else."))
                    else -> AdviceOutcome.Acted // the user may have fixed the screen; look again
                }
            }
            is RecoveryAdvice.Stop -> {
                events += "AI helper: ${advice.reason.ifBlank { "nothing sensible to do here" }}"
                AdviceOutcome.Nothing
            }
        }
    }

    // Capture IDs change even on an unchanged screen. Compare content, not IDs or a lossy hash.
    /**
     * The AI helper names elements by their index in the list it was shown, so the screen must be
     * the same one: same element tree, and the same items as shown (labels redacted, numbers
     * masked). A ticking timer, an ETA or a moving banner position doesn't count as a new screen.
     */
    private fun sameAdviceScreen(before: ScreenSnapshot, after: ScreenSnapshot): Boolean {
        if (before.packageName != after.packageName || before.activityName != after.activityName ||
            before.screenWidth != after.screenWidth || before.screenHeight != after.screenHeight
        ) return false
        fun shape(s: ScreenSnapshot) = s.appElements().map { e ->
            listOf(e.index, e.parent, e.windowId, e.className, e.viewId, e.clickable, e.editable, e.password, e.visible)
        }
        // Numbers may tick only in plain status text: anything tappable, or inside something tappable
        // (a row the advice could pick), must read exactly as the model saw it.
        fun items(s: ScreenSnapshot) = RecoveryPrompt.screenItems(s).map { item ->
            if (actionable(s, item.id)) item else item.copy(label = item.label?.replace(DIGIT, "#"))
        }
        return shape(before) == shape(after) && items(before) == items(after)
    }

    private fun actionable(s: ScreenSnapshot, index: Int): Boolean {
        var e = s.elements.getOrNull(index) ?: return true
        var hops = 0
        while (true) {
            if (e.clickable || e.longClickable || e.editable || e.checkable) return true
            if (e.parent < 0 || hops++ > 12) return false
            e = s.elements.getOrNull(e.parent) ?: return false
        }
    }

    private suspend fun launch(step: Step.LaunchApp, steps: List<Step>, slots: Map<String, String>): StepResult {
        val before = host.current()
        when (val o = host.perform(PlannedAction.LaunchApp(step.packageName), GateContext(explicitlyTaught = true, resolverConfidence = 1.0))) {
            is ActionOutcome.Blocked -> return StepResult.Stop(RunStatus.HALTED, "I'm not allowed to open ${step.appLabel ?: step.packageName}.")
            is ActionOutcome.Failed -> return StepResult.Stop(RunStatus.HALTED,
                // Nothing on screen has been read: the accessibility service isn't running, not the app missing.
                if (o.message.contains("no screen captured") || o.message.contains("accessibility service"))
                    "I can't see the screen right now. Please turn EchoFlow automation off and on again in Accessibility settings, then ask me again."
                else "I couldn't open ${step.appLabel ?: step.packageName}. Is it installed?")
            is ActionOutcome.Performed -> Unit
        }
        host.awaitSettled(before?.id ?: 0, 4_000)
        // The launch starts a fresh task (the app's home screen), so no backing out is needed;
        // wait for the app's first real screen (past splash / blank frames), then carry on.
        repeat(6) {
            val snap = readable(host.current()) ?: return StepResult.Done
            tripped()?.let { return it }
            if (snap.packageName == step.packageName && guard.classify(snap).kinds.isEmpty()) return StepResult.Done
            host.awaitSettled(snap.id, 1_500)
        }
        return StepResult.Done
    }

    private fun resolve(step: Step, snap: ScreenSnapshot, slots: Map<String, String>): Resolution? = when (step) {
        is Step.Tap -> (if (step.slot != null) {
            ElementResolver(SLOT_TAP_SCORE).resolve(snap, step.target, slots, requiredValue = slots[step.slot])
        } else {
            resolver.resolve(snap, step.target, slots)
        })?.takeIf { r -> step.pick == null && (!isAddTap(step) || saysAdd(snap, r)) } // picks use their own rules
        is Step.TypeText -> ElementResolver(FIELD_SCORE).resolve(snap, step.target, slots, editableOnly = true)
            // The learned field isn't here (another app, B2; or a redesigned screen), but exactly one
            // text box is on screen: that's where the text goes.
            // (Never a location / pincode box: a delivery-location sheet isn't the search.)
            ?: snap.appElements().filter { it.visible && it.editable && !it.password && !isLocationBox(it) }.singleOrNull()
                ?.let { Resolution(it.index, it.index, FIELD_SCORE, 0.0) }
        is Step.RepeatTap -> resolver.resolve(snap, step.target, slots)
        is Step.LaunchApp -> null
    }

    private suspend fun perform(step: Step, snap: ScreenSnapshot, r: Resolution, slots: Map<String, String>, nextStep: Step? = null): StepResult {
        val ctx = GateContext(explicitlyTaught = true, resolverConfidence = r.score)
        val outcome = when (step) {
            is Step.Tap -> act(PlannedAction.Click(snap.id, r.actionIndex).also { if (isAddTap(step)) variants = variantsOn(snap) }, ctx, snap).let { o ->
                // (Unless the recovery that chose this tap already logged it.)
                val logged = events.lastOrNull()?.let { it.startsWith("tapped") || it.startsWith("opened the first result") || it.startsWith("opened the cart") } == true
                if (o is ActionOutcome.Performed && !logged) events += "tapped \"${shortName(snap, r.index)}\""
                when {
                    o is ActionOutcome.Performed && isAddTap(step) -> retryIgnoredAdd(step, snap, r, slots, ctx) ?: o
                    o is ActionOutcome.Performed && step.slot in SourceSlots.names -> retryIgnoredSource(step, snap, slots, ctx, nextStep) ?: o
                    else -> o
                }
            }
            is Step.TypeText -> {
                val text = step.slot?.let { slots[it] } ?: step.literal.orEmpty()
                act(PlannedAction.SetText(snap.id, r.index, text), ctx, snap).also {
                    if (it is ActionOutcome.Performed) {
                        lastTyped = step.target
                        lastTypedValue = text
                    }
                }
            }
            is Step.RepeatTap -> {
                val times = (slots[step.slot]?.toIntOrNull() ?: 1) - step.offset
                var last: ActionOutcome = ActionOutcome.Performed(snap, null)
                var current = snap
                var resolution: Resolution? = r
                repeat(times.coerceAtLeast(0)) { n ->
                    val res = resolution ?: return StepResult.Stop(RunStatus.HALTED, "I lost the quantity button after ${n} taps.")
                    last = act(PlannedAction.Click(current.id, res.actionIndex), ctx.copy(resolverConfidence = res.score), current)
                    if (last !is ActionOutcome.Performed) return@repeat
                    current = host.current() ?: current
                    resolution = resolver.resolve(current, step.target, slots)
                }
                if (times <= 0) events += "quantity already right; no taps needed"
                last
            }
            is Step.LaunchApp -> ActionOutcome.Performed(snap, null)
        }
        // The "open the matching result" recovery is only for the step right after typing.
        if (outcome is ActionOutcome.Performed && step is Step.Tap) lastTypedValue = null
        return when (outcome) {
            is ActionOutcome.Performed -> tripped() ?: StepResult.Done
            is ActionOutcome.Blocked -> tripped()
                ?: if (outcome.decision.reason == com.echoflow.core.gateway.BlockReason.STALE_SNAPSHOT ||
                    (outcome.decision.reason == com.echoflow.core.gateway.BlockReason.SENSITIVE_SCREEN && outcome.decision.handOff == null)
                ) StepResult.Retry
                else StepResult.Stop(RunStatus.HALTED, "I stopped: ${outcome.decision.detail}.")
            // The element was redrawn between reading the screen and tapping (YouTube's search
            // button): find it again, like a stale screen (the caller retries up to 3 times).
            is ActionOutcome.Failed -> if (outcome.message.startsWith("platform refused")) StepResult.Retry
                else StepResult.Stop(RunStatus.HALTED, "The tap on \"${stepTarget(step)?.display}\" didn't work (${outcome.message}).")
        }
    }

    /**
     * Some native result cards accept ACTION_CLICK without opening. Only a taught source
     * selection may retry the same, freshly resolved safe row, once, as a real gesture.
     */
    private suspend fun retryIgnoredSource(step: Step.Tap, before: ScreenSnapshot, slots: Map<String, String>, ctx: GateContext, nextStep: Step?): ActionOutcome? {
        if (step.pick != null || step.slot !in SourceSlots.names) return null
        // A search control that only sits beside the source's name (Zomato's menu "Search" under the
        // restaurant heading) is not a source row; the search screen it opens still shows the name.
        // (A card's image or rating, slotted through its row, is: it may still need the retry.)
        val ownWords = listOfNotNull(step.target.text, step.target.contentDescription).flatMap(TextNormalizer::tokens)
        if ("search" in ownWords) return null
        fun sourceRow(s: ScreenSnapshot): Resolution? = resolve(step, s, slots)?.takeIf { r ->
            !s.elements[r.index].editable && s.elements[r.actionIndex].let { it.clickable && !it.editable && !it.password }
        }
        fun opened(s: ScreenSnapshot): Boolean {
            if (s.packageName != before.packageName) return true // normal app-boundary checks follow
            val verdict = guard.classify(s)
            if (verdict.isSensitive || verdict.isCheckout) return true // never retry onto a handoff screen
            if (verdict.kinds == setOf(SensitiveKind.OPAQUE_UNKNOWN)) return false
            // Autocomplete becoming submitted results also changes the entire screen. Only
            // the taught next control, or the source row disappearing, proves navigation.
            return if (nextStep != null) resolve(nextStep, s, slots) != null &&
                (nextStep !is Step.TypeText || sourceRow(s) == null)
            else sourceRow(s) == null
        }
        var now = host.current() ?: return ActionOutcome.Failed("The screen disappeared after opening the result.")
        val started = host.nowMs()
        while (!opened(now) && host.nowMs() - started < SOURCE_EFFECT_WAIT_MS) {
            now = host.awaitSettled(now.id, 700) ?: host.current()
                ?: return ActionOutcome.Failed("The screen disappeared after opening the result.")
        }
        if (opened(now)) return null
        val again = sourceRow(now) ?: return ActionOutcome.Failed("The source result could not be found again.")
        val target = now.elements[again.actionIndex]
        if (now.elements[again.index].editable || target.editable || target.password || !target.clickable ||
            risk.assess(now, target).risk != com.echoflow.core.safety.ActionRisk.SAFE ||
            risk.assess(now, now.elements[again.index]).risk != com.echoflow.core.safety.ActionRisk.SAFE ||
            GestureSafety.blocker(now, again.index) != null) {
            return ActionOutcome.Failed("The source result could not be safely tapped again.")
        }
        events += "source result didn't open; tapped the same result again"
        // Touch the resolved name itself: an ancestor can cover an entire results page.
        val outcome = act(PlannedAction.Click(now.id, again.index, gesture = true), ctx.copy(resolverConfidence = again.score), now)
        if (outcome !is ActionOutcome.Performed) return outcome
        var after = host.current() ?: return ActionOutcome.Failed("The screen disappeared after opening the result.")
        val retryStarted = host.nowMs()
        while (!opened(after) && host.nowMs() - retryStarted < SOURCE_EFFECT_WAIT_MS) {
            after = host.awaitSettled(after.id, 700) ?: host.current()
                ?: return ActionOutcome.Failed("The screen disappeared after opening the result.")
        }
        return if (!opened(after)) ActionOutcome.Failed("The source result didn't open after the single retry.") else outcome
    }

    /**
     * Zomato sometimes accepts a click on "ADD" and ignores it: the same ADD button is still there,
     * with no options sheet and no "− 1 +". Tap it once more as a real touch. (Only a button that
     * says exactly "ADD": "Add to Cart" can stay the same after adding, so it isn't retried.)
     */
    private suspend fun retryIgnoredAdd(step: Step.Tap, before: ScreenSnapshot, r: Resolution, slots: Map<String, String>, ctx: GateContext): ActionOutcome? {
        fun says(s: ScreenSnapshot, i: Int) = s.elements[i].let { e -> TextNormalizer.normalize(e.label ?: s.descendants(e.index).firstNotNullOfOrNull { it.label }) } == "add"
        if (!says(before, r.index) && !says(before, r.actionIndex)) return null
        // It worked once an options sheet or the cart bar ("1 item added", "View cart") shows, or
        // the button changes. Sheets can take a couple of seconds to slide up.
        var now = host.current() ?: return null
        val waitStart = host.nowMs()
        while (true) {
            if (customisationSheet(now) != null || cartBarShown(now)) return null
            // The same ADD button still there? (Found again: the list may have moved.)
            val again = resolve(step, now, slots)
            if (again == null || (!says(now, again.index) && !says(now, again.actionIndex))) return null
            if (host.nowMs() - waitStart >= ADD_EFFECT_WAIT_MS) {
                events += "ADD didn't respond; tapped it again"
                val o = act(PlannedAction.Click(now.id, again.actionIndex, gesture = true), ctx, now)
                // A retry that can't be sent changes nothing: carry on as after the first tap.
                return o.takeIf { it is ActionOutcome.Performed }
            }
            now = host.awaitSettled(now.id, 700) ?: host.current() ?: return null
        }
    }

    /** For a taught tap on the cart bar: the cart bar on this screen, if any. */
    private fun cartBarFor(step: Step, snap: ScreenSnapshot): Resolution? {
        if (step !is Step.Tap || step.slot != null || step.pick != null) return null
        val taught = (listOfNotNull(step.target.text, step.target.contentDescription) + step.target.context).map(TextNormalizer::normalize)
        if (taught.none { t -> CART_BAR.containsMatchIn(t) || CART_WORDS.any { t == it || t.startsWith("$it ") } }) return null
        val bar = snap.appElements().firstOrNull { e ->
            e.visible && TextNormalizer.normalize(e.label).let { l -> CART_BAR.containsMatchIn(l) || CART_WORDS.any { l == it || l.startsWith("$it ") } }
        } ?: return null
        val target = Descriptors.clickableFor(snap, bar.index)
        if (!snap.elements[target].clickable) return null
        return Resolution(bar.index, target, 0.8, 0.0)
    }

    private fun cartBarShown(snap: ScreenSnapshot) = snap.appElements().any { e ->
        e.visible && TextNormalizer.normalize(e.label).let { l -> CART_BAR.containsMatchIn(l) || l.startsWith("view cart") }
    }

    private fun shortName(snap: ScreenSnapshot, index: Int): String = snap.elements[index].let { e ->
        (e.label?.takeIf { it.isNotBlank() } ?: snap.descendants(e.index).firstNotNullOfOrNull { it.label?.takeIf(String::isNotBlank) }
            ?: e.viewId?.substringAfter(":id/") ?: e.simpleClassName).take(40)
    }

    private suspend fun act(action: PlannedAction, ctx: GateContext, snap: ScreenSnapshot): ActionOutcome {
        val o = host.perform(action, ctx)
        if (o is ActionOutcome.Performed) host.awaitSettled(snap.id, 3_000)
        return o
    }

    private fun describe(o: ActionOutcome): String = when (o) {
        is ActionOutcome.Blocked -> "blocked: ${o.decision.reason} ${o.decision.detail}"
        is ActionOutcome.Failed -> "failed: ${o.message}"
        is ActionOutcome.Performed -> "done"
    }

    /**
     * A hand-off at the payment boundary (checkout, payment, OTP, password) is the normal end of a
     * purchase flow. A login or unreadable screen means the run couldn't do its job (T10), so
     * "did the last run succeed?" must answer no (T14).
     */
    private fun statusFor(trip: Trip): RunStatus =
        if (trip.kind == SensitiveKind.LOGIN || trip.kind == SensitiveKind.OPAQUE_UNKNOWN) RunStatus.HALTED else RunStatus.HANDED_OFF

    private fun tripped(): StepResult.Stop? =
        (guard.currentState as? GuardState.Tripped)?.let { StepResult.Stop(statusFor(it.trip), it.trip.handOffMessage) }

    /**
     * Saved-address rows of a "Select delivery address" sheet/screen: label (e.g. "Home") → row
     * element. Rows are clickable elements whose first short label is a saved-address name.
     */
    private fun addressOptions(snap: ScreenSnapshot): Map<String, UiElement> {
        val all = snap.appElements().filter { it.visible }
        // A real sheet heading: short, no digits ("Deliver to 560001" on every Amazon page isn't one).
        val heading = all.any { e ->
            e.label?.let { TextNormalizer.normalize(it) }?.let { l ->
                ADDRESS_HEADINGS.any { l.contains(it) } && l.split(' ').size <= 6 && l.none(Char::isDigit)
            } == true
        }
        if (!heading) return emptyMap()
        // Rows below a "recently searched" heading are past searches, not saved addresses.
        val recentTop = all.filter { TextNormalizer.normalize(it.label).startsWith("recent") }.minOfOrNull { it.bounds.top } ?: Int.MAX_VALUE
        val out = linkedMapOf<String, UiElement>()
        for (row in all.filter { it.clickable && it.bounds.top < recentTop }) {
            val labels = snap.descendants(row.index, maxDepth = 3).filter { it.visible }.sortedBy { it.index }
                .mapNotNull { it.label }
                // Skip icon descriptions and icon-font glyphs (no letters after normalising).
                .filter { l -> !l.contains("icon", ignoreCase = true) && TextNormalizer.tokens(l).isNotEmpty() && TextNormalizer.normalize(l) !in setOf("selected", "default") }
                .toList()
            // Distances ("0 m", "291 km") and phone numbers aren't the address's name.
            val named = labels.filterNot { l -> DISTANCE.matches(l.trim()) || l.contains("phone", ignoreCase = true) }
            if (named.size < 2) continue // a name plus the full address line
            val name = named.first().trim()
            val n = TextNormalizer.tokens(name)
            if (n.isEmpty() || n.size > 3 || NOT_ADDRESS.any { TextNormalizer.normalize(name).contains(it) }) continue
            // Offers and prices ("Buy for" / "₹1,734 with Axis Bank Credit Card") aren't addresses.
            if (named.take(2).any { SafetyLexicon.amountOf(TextNormalizer.tokens(it)) != null }) continue
            if (named.drop(1).none { it.length > 20 }) continue // must have a real address line
            out.putIfAbsent(name, row)
        }
        return out
    }

    /**
     * T6 when the taught flow had no address step: the command named an address ("… to home")
     * that isn't the one selected. Open the app's delivery-address bar ("Selected address is
     * Hostel, …") and pick the saved address from the list.
     */
    private suspend fun ensureAddress(flow: Flow, slots: MutableMap<String, String>): StepResult.Stop? {
        val want = slots["address"]?.let { w ->
            ADDRESS_ALIASES.entries.firstOrNull { TextNormalizer.normalize(w) in it.key }?.value ?: w
        } ?: return null
        if (flow.steps.any { it is Step.Tap && it.slot == "address" }) return null // taught explicitly
        val snap = readable(host.current()) ?: return null
        val bar = deliveryAddressBar(snap) ?: return null
        // Already there: the bar's own text names it ("Delivering to Work"), or its short name
        // child is exactly it (Zomato's "Home" / "Work" title).
        if (addressBarNames(snap, bar, want)) {
            events += "delivery address already $want"
            return null
        }
        return openAddressBar(snap, bar, flow, slots)
    }

    /** The recorded context must describe a saved-address row, not just a button named Home. */
    private fun taughtSavedAddressName(step: Step, slots: Map<String, String>): String? {
        if (step !is Step.Tap || step.pick != null || step.slot !in setOf(null, "address")) return null
        val target = step.target.fill(slots)
        val name = target.text?.takeIf { it.isNotBlank() } ?: target.contentDescription ?: return null
        val words = TextNormalizer.tokens(name)
        if (words.isEmpty() || words.size > 3 || NOT_ADDRESS.any { TextNormalizer.normalize(name).contains(it) }) return null
        // Saved rows carry the street/locality line. Menus, navigation and rotating
        // search hints don't. Keep this independent of an app's particular view IDs.
        if (target.context.none { it.length > 20 && it.contains(',') && TextNormalizer.tokens(it).size >= 5 &&
                SafetyLexicon.amountOf(TextNormalizer.tokens(it)) == null }) return null
        val want = slots["address"] ?: name
        return ADDRESS_ALIASES.entries.firstOrNull { TextNormalizer.normalize(want) in it.key }?.value ?: want
    }

    private fun onScreen(snap: ScreenSnapshot, e: UiElement): Boolean = e.bounds.let { b ->
        b.area > 0 && b.left >= 0 && b.top >= 0 && b.right <= snap.screenWidth && b.bottom <= snap.screenHeight
    }

    /** Only a top delivery/location control can establish the selected address. */
    private fun deliveryAddressBar(snap: ScreenSnapshot): UiElement? {
        val top = snap.appElements().filter { it.visible && it.enabled && onScreen(snap, it) &&
            it.bounds.bottom <= snap.screenHeight / 4 }
        return top.firstOrNull { e -> TextNormalizer.normalize(e.label).let { l -> ADDRESS_BARS.any { l.startsWith(it) } } }
            ?: top.filter { e -> e.clickable && TextNormalizer.viewIdTokens(e.viewId).any { it == "location" || it == "address" } }
                .minByOrNull { it.bounds.area }
    }

    private fun addressBarNames(snap: ScreenSnapshot, bar: UiElement, want: String): Boolean =
        ElementResolver.valueMatch(want, bar.label, emptyList()) > 0 ||
            snap.descendants(bar.index, maxDepth = 4).any { d -> d.visible && onScreen(snap, d) &&
                TextNormalizer.normalize(d.label) == TextNormalizer.normalize(want) }

    private suspend fun openAddressBar(snap: ScreenSnapshot, bar: UiElement, flow: Flow,
        slots: MutableMap<String, String>): StepResult.Stop? {
        // The bar's centre can be empty space; tap the short address name shown inside it.
        val b = bar.bounds
        val name = snap.appElements().filter { e ->
            e.visible && e.enabled && onScreen(snap, e) && e.index != bar.index && (e.label?.length ?: 99) <= 24 &&
                e.bounds.left >= b.left && e.bounds.right <= b.right && e.bounds.top >= b.top - 60 && e.bounds.bottom <= b.bottom + 120
        }.minByOrNull { it.bounds.top * 10 + it.bounds.left } ?: bar
        val o = act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, name.index)), GateContext(explicitlyTaught = true, resolverConfidence = 0.9), snap)
        if (o !is ActionOutcome.Performed) return tripped() ?: StepResult.Stop(RunStatus.HALTED, "I couldn't open the delivery address list (${describe(o)}).")
        var list = readable(host.awaitSettled(snap.id, 3_000) ?: host.current())
            ?: return StepResult.Stop(RunStatus.HALTED, "I couldn't read the delivery address list.")
        val started = host.nowMs()
        while (addressOptions(list).isEmpty() && host.nowMs() - started < 4_000) {
            list = readable(host.awaitSettled(list.id, 1_000) ?: host.current())
                ?: return StepResult.Stop(RunStatus.HALTED, "I couldn't read the delivery address list.")
        }
        if (addressOptions(list).isEmpty()) return StepResult.Stop(RunStatus.HALTED, "I opened the address list but couldn't read the saved addresses.")
        addressHandled = true
        handleAddressSheet(list, flow, slots)?.let { return it }
        host.awaitSettled(list.id, 3_000)
        return null
    }

    private suspend fun handleAddressSheet(snap: ScreenSnapshot, flow: Flow, slots: MutableMap<String, String>): StepResult.Stop? {
        val options = addressOptions(snap)
        val key = "address:${flow.appPackage}"
        fun find(want: String?) = want?.let { w ->
            // "ghar" is Home, "office" / "daftar" is Work (Hindi and everyday words for the saved names).
            (listOf(w) + ADDRESS_ALIASES.filterKeys { TextNormalizer.normalize(w) in it }.values).firstNotNullOfOrNull { name ->
                options.entries.firstOrNull { ElementResolver.valueMatch(name, it.key, emptyList()) > 0 }
            }
                // A sentence naming exactly one saved address: "home, please", "deliver it to work".
                // Not when it negates ("not home") or the name is a generic word ("Other").
                ?: options.entries.singleOrNull { ElementResolver.valueMatch(it.key, w, emptyList()) > 0 }
                    ?.takeIf { e -> TextNormalizer.tokens(w).none { it in NEGATIONS } && TextNormalizer.normalize(e.key) !in GENERIC_ADDRESS_NAMES }
        }
        var chosen = find(slots["address"])
        if (chosen == null && slots["address"] == null) {
            chosen = find(host.recall(key))?.also { events += "used last time's address \"${it.key}\"" }
                ?: options.entries.singleOrNull()?.also { events += "used the only saved address \"${it.key}\"" }
        }
        if (chosen == null) {
            val names = options.keys.toList()
            val q = (slots["address"]?.let { "I can't find a saved address called \"$it\". " } ?: "") +
                "Which delivery address should I use: ${names.joinToString(" or ")}?"
            val answer = host.ask(q, names) ?: return StepResult.Stop(RunStatus.NO_ANSWER, "I needed a delivery address and didn't get one.")
            chosen = find(answer) ?: return StepResult.Stop(RunStatus.HALTED, "\"$answer\" isn't one of your saved addresses (${names.joinToString(", ")}).")
        }
        val (name, row) = chosen
        slots["address"] = name
        host.remember(key, name)
        events += "delivery address: $name"
        val now = host.current() ?: snap
        val freshRow = addressOptions(now)[name] ?: row.takeIf { now.id == snap.id }
            ?: return StepResult.Stop(RunStatus.HALTED, "The address list closed before I could pick $name.")
        val source = listOf(freshRow) + now.descendants(freshRow.index).filter { it.visible }.toList()
        val descriptors = source.map { Descriptors.describe(now, it.index) }
        val o = act(PlannedAction.Click(now.id, freshRow.index), GateContext(explicitlyTaught = true, resolverConfidence = 1.0), now)
        return if (o is ActionOutcome.Performed) {
            // The accepted click can leave several captures of the disappearing sheet.
            // Wait for its removal before resolving the taught Home/Work step again.
            // An ignored click must stop here, rather than repeatedly tapping the row.
            val started = host.nowMs()
            var after = host.current() ?: now
            while (addressOptions(after).isNotEmpty()) {
                val remaining = ADDRESS_SETTLE_MS - (host.nowMs() - started)
                if (remaining <= 0) return StepResult.Stop(RunStatus.HALTED,
                    "I selected the address $name, but the address list stayed open, so I stopped without tapping it again.")
                after = host.awaitSettled(after.id, minOf(1_000L, remaining)) ?: host.current()
                    ?: return StepResult.Stop(RunStatus.HALTED, "I couldn't see the screen after selecting the address $name.")
            }
            selectedAddressTap = SelectedAddressTap(name, now.packageName, descriptors)
            null
        } else tripped() ?: StepResult.Stop(RunStatus.HALTED, "I couldn't select the address $name.")
    }

    /** A matching address name alone cannot turn a Home navigation button into an address tap. */
    private fun completedAddressTap(step: Step, snap: ScreenSnapshot, slots: Map<String, String>): SelectedAddressTap? {
        if (step !is Step.Tap || step.pick != null || step.slot !in setOf(null, "address")) return null
        val selected = selectedAddressTap ?: return null
        // An accepted click that leaves the address sheet open has not completed this step.
        if (snap.packageName != selected.packageName || addressOptions(snap).isNotEmpty()) return null
        val target = step.target.fill(slots)
        if (target.packageName != null && target.packageName != selected.packageName) return null
        val name = TextNormalizer.normalize(selected.name)
        val labels = listOfNotNull(target.text, target.contentDescription).map(TextNormalizer::normalize)
        val context = target.context.map(TextNormalizer::normalize).filter { it.isNotBlank() && it != name }.toSet()
        if (name !in labels && name !in target.context.map(TextNormalizer::normalize)) return null
        if (context.isEmpty()) return null
        return selected.takeIf { evidence ->
            evidence.descriptors.any { actual ->
                val sameStructure = target.className == actual.className &&
                    (!target.viewId.isNullOrBlank() && target.viewId == actual.viewId ||
                        !target.parentSignature.isNullOrBlank() && target.parentSignature == actual.parentSignature)
                sameStructure && actual.context.map(TextNormalizer::normalize).any { it in context }
            }
        }
    }

    /**
     * T5 at the cart: set the item's quantity with its "+"/"−" stepper when the command asked for
     * one the taught flow didn't set. Reads the displayed count after every tap; never goes
     * below 1 ("−" at 1 removes the item).
     */
    /** The cart draws (and, after a quantity change, redraws) its pay button last: wait for it. */
    private suspend fun awaitCheckout(start: ScreenSnapshot): ScreenSnapshot {
        var cart = start
        val waitStart = host.nowMs()
        while (!guard.classify(cart).isCheckout && guard.classify(cart).kinds.isEmpty() && host.nowMs() - waitStart < 5_000) {
            cart = host.awaitSettled(cart.id, 1_000) ?: host.current() ?: cart
        }
        return cart
    }

    private suspend fun adjustQuantity(start: ScreenSnapshot, flow: Flow, slots: Map<String, String>): StepResult.Stop? {
        val want = slots["qty"]?.toIntOrNull() ?: return null
        if (flow.steps.any { it is Step.RepeatTap }) return null // the flow sets quantity itself
        val item = slots["item"]
        var snap = start
        repeat(want + 3) {
            val row = cartRow(snap, item) ?: return if (want > 1) StepResult.Stop(RunStatus.HALTED, "I added ${item ?: "the item"} but couldn't find its quantity buttons in the cart.") else null
            val (count, plus, minus) = row
            if (count == want) {
                if (want > 1) events += "set quantity to $want"
                return null
            }
            val button = if (count < want) plus else minus.takeIf { count > 1 } ?: return null
            var o = act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, button.index)), GateContext(explicitlyTaught = true, resolverConfidence = 1.0), snap)
            if (o is ActionOutcome.Failed) {
                // The row was redrawn under us (Zomato redraws it after every change): read it again, once.
                snap = host.awaitSettled(snap.id, 1_500) ?: host.current() ?: return null
                val again = cartRow(snap, item) ?: return StepResult.Stop(RunStatus.HALTED, "I couldn't find the quantity buttons again.")
                if (again.first == want) return null.also { if (want > 1) events += "set quantity to $want" }
                val b = if (again.first < want) again.second else again.third.takeIf { again.first > 1 } ?: return null
                o = act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, b.index)), GateContext(explicitlyTaught = true, resolverConfidence = 1.0), snap)
            }
            if (o !is ActionOutcome.Performed) return tripped() ?: StepResult.Stop(RunStatus.HALTED, "I couldn't change the quantity (${describe(o)}).")
            // Wait for the new count before the next tap, so a late redraw isn't tapped twice.
            val before = count
            val waitStart = host.nowMs()
            snap = host.current() ?: return null
            while (cartRow(snap, item)?.first == before && host.nowMs() - waitStart < 3_000) {
                snap = host.awaitSettled(snap.id, 700) ?: host.current() ?: return null
            }
        }
        return StepResult.Stop(RunStatus.HALTED, "I couldn't get the quantity to $want.")
    }

    /** The cart line for [item]: its displayed count and its "+" / "−" buttons (same row on screen). */
    private fun cartRow(snap: ScreenSnapshot, item: String?): Triple<Int, UiElement, UiElement>? {
        val els = snap.appElements().filter { it.visible }
        fun cy(e: UiElement) = (e.bounds.top + e.bounds.bottom) / 2
        // Unlabelled icon buttons (Zomato's cart stepper) are recognised by their view ids.
        // (Their "text" is an icon-font glyph: no letters or digits.)
        fun idSays(e: UiElement, words: Set<String>) = e.label.orEmpty().none { it.isLetterOrDigit() } && e.clickable &&
            TextNormalizer.viewIdTokens(e.viewId).any { it in words }
        fun isPlus(e: UiElement) = e.label?.trim() == "+" || TextNormalizer.normalize(e.label).let { it.contains("add one more") || it.contains("increase") } ||
            idSays(e, setOf("add", "plus", "increment", "increase", "inc"))
        fun isMinus(e: UiElement) = e.label?.trim() in setOf("−", "-") || TextNormalizer.normalize(e.label).let { it.contains("remove one") || it.contains("decrease") } ||
            idSays(e, setOf("remove", "minus", "decrement", "decrease", "subtract", "dec", "reduce"))
        val pluses = els.filter(::isPlus)
        val anchor = item?.let { i -> els.firstOrNull { ElementResolver.valueMatch(i, it.label, emptyList()) >= 0.8 } }
        val plus = if (anchor != null) pluses.minByOrNull { kotlin.math.abs(cy(it) - cy(anchor)) } else pluses.singleOrNull()
        plus ?: return null
        val minus = els.filter(::isMinus).minByOrNull { kotlin.math.abs(cy(it) - cy(plus)) + kotlin.math.abs(it.bounds.left - plus.bounds.left) / 4 } ?: return null
        val count = els.filter { e -> e.label?.trim()?.all(Char::isDigit) == true && kotlin.math.abs(cy(e) - cy(plus)) < 60 && e.bounds.left in minus.bounds.left..plus.bounds.right }
            .firstNotNullOfOrNull { it.label?.trim()?.toIntOrNull() } ?: return null
        return Triple(count, plus, minus)
    }

    /** The "add" button of an item-options sheet ("Choose customization for …" + "Add Item | ₹511"). */
    private fun customisationSheet(snap: ScreenSnapshot): UiElement? {
        val labels = popupLabels(snap).map(TextNormalizer::normalize)
        if (labels.none { l -> CUSTOMISE_WORDS.any { l.contains(it) } }) return null
        return snap.appElements().firstOrNull { e ->
            e.visible && e.label != null && TextNormalizer.normalize(e.label).let { l -> ADD_ITEM_WORDS.any { l.startsWith(it) } }
        }
    }

    private suspend fun handleCustomisation(snap: ScreenSnapshot, slots: Map<String, String>, stepIndex: Int? = null): StepResult.Stop? {
        val button = customisationSheet(snap) ?: return null
        val item = slots["item"] ?: "This item"
        if (customisationHandled) {
            // Still open after "Add Item": the dish has a required choice with no default.
            return StepResult.Stop(RunStatus.HALTED, "$item needs you to pick some options, like size or type. I've left them open for you to choose.")
        }
        customisationHandled = true
        // The teacher got past this sheet (its taps aren't always reported): keep the choices
        // that are already selected, like the size, and say so at the end. A required choice with
        // nothing selected keeps the sheet open and stops the run below.
        val price = SafetyLexicon.amountOf(TextNormalizer.tokens(button.label))
        events += "added $item with the preselected options"
        val now = host.current() ?: snap
        val fresh = customisationSheet(now) ?: return StepResult.Stop(RunStatus.HALTED, "The options sheet closed before I could add $item.")
        val o = act(PlannedAction.Click(now.id, Descriptors.clickableFor(now, fresh.index)), GateContext(explicitlyTaught = true, resolverConfidence = 1.0), now)
        if (o !is ActionOutcome.Performed) return tripped() ?: StepResult.Stop(RunStatus.HALTED, "I couldn't add $item.")
        // Give the sheet time to close; if it stays, a required choice is missing.
        var after = host.current() ?: return null
        val waitStart = host.nowMs()
        while (customisationSheet(after) != null && host.nowMs() - waitStart < 2_500) {
            after = host.awaitSettled(after.id, 800) ?: host.current() ?: return null
        }
        return if (customisationSheet(after) != null) {
            StepResult.Stop(RunStatus.HALTED, "$item needs you to pick some options, like size or type. I've left them open for you to choose.")
        } else {
            if (stepIndex != null) completedItemOptions = CompletedItemOptions(stepIndex, TextNormalizer.normalize(item), snap.packageName)
            notes += "I added $item with the options that were already selected" + (price?.let { ", $it" } ?: "") + "."
            null
        }
    }

    private fun isItemOptionsConfirmation(step: Step): Boolean = step is Step.Tap && step.slot == null &&
        step.pick == null && step.target.className.endsWith("Button") &&
        TextNormalizer.normalize(step.target.text ?: step.target.contentDescription).let { it == "add item" || it.startsWith("add item ") }

    /**
     * A taught "ADD" tap may only land on something that says add (the button, or a clickable
     * whose text says so): never on the dish name when the ADD button has become "− 1 +".
     */
    private fun saysAdd(snap: ScreenSnapshot, r: Resolution): Boolean {
        val labels = (listOf(snap.elements[r.index], snap.elements[r.actionIndex]) + snap.descendants(r.actionIndex, maxDepth = 2))
            .mapNotNull { it.label?.let(TextNormalizer::tokens) }
        return labels.any { "add" in it }
    }

    /** A taught tap on a shop's "Add to cart" / "Add to bag" button (not a menu's small "ADD"). */
    private fun isCartButtonTap(step: Step): Boolean {
        if (step !is Step.Tap || step.pick != null || step.slot != null) return false
        val label = TextNormalizer.normalize(step.target.text ?: step.target.contentDescription)
        return label == "add to cart" || label == "add to bag" || label == "add to basket"
    }

    /** A taught "ADD" / "Add to cart" tap. */
    private fun isAddTap(step: Step): Boolean {
        if (step !is Step.Tap || step.pick != null) return false
        val label = TextNormalizer.normalize(step.target.text ?: step.target.contentDescription)
        if (label == "add" || label == "add to cart" || label == "add item" || label == "add to bag") return true
        // An unlabelled add button known by its view id: Domino's "btnAdd", "add_button", "addToCart".
        if (label.isNotBlank()) return false
        val words = TextNormalizer.viewIdTokens(step.target.viewId).filter { it !in setOf("btn", "button", "bt", "iv", "tv", "view", "cta") }
        return "add" in words && words.all { it in setOf("add", "to", "cart", "item", "bag") }
    }

    /** A taught tap whose target is a search button or box (by its label, row text or view id). */
    private fun isSearchTap(step: Step): Boolean {
        if (step !is Step.Tap || step.slot != null || step.pick != null) return false
        val t = step.target
        val words = (listOfNotNull(t.text, t.contentDescription) + t.context).flatMap(TextNormalizer::tokens) +
            TextNormalizer.viewIdTokens(t.viewId)
        return "search" in words
    }

    /** A focus tap immediately before typing a restaurant/item search into that same field. */
    private fun isTaughtSearchFieldTap(step: Step, next: Step?): Boolean {
        if (step !is Step.Tap || step.slot != null || step.pick != null || next !is Step.TypeText) return false
        val t = step.target
        if (!t.className.endsWith("EditText") || t.className != next.target.className) return false
        val fieldWords = listOfNotNull(t.text, t.contentDescription).flatMap(TextNormalizer::tokens) +
            TextNormalizer.viewIdTokens(t.viewId)
        if (fieldWords.any { it in LOCATION_WORDS }) return false
        if (next.slot !in SourceSlots.names + "item" && "search" !in fieldWords) return false
        return t == next.target || !t.viewId.isNullOrBlank() && t.viewId == next.target.viewId
    }

    /** Food delivery recovery must not switch into a separate dining or diet destination. */
    private fun isUnrelatedDeliveryMode(flow: Flow, snap: ScreenSnapshot, index: Int): Boolean {
        if (flow.slots.none { it.name == "restaurant" } || flow.slots.none { it.name == "item" }) return false
        fun mode(label: String?): String? = TextNormalizer.normalize(label).let { l ->
            DELIVERY_OTHER_MODES.firstOrNull { l == it || l.startsWith("$it tab ") || it == "healthy mode" && l.startsWith("$it ") }
        }
        val actionIndex = Descriptors.clickableFor(snap, index)
        val labels = listOfNotNull(snap.elements[index].label, snap.elements[actionIndex].label) +
            snap.descendants(actionIndex, maxDepth = 2).mapNotNull { it.label }.toList()
        val destination = labels.firstNotNullOfOrNull(::mode) ?: return false
        // An explicitly taught visit remains valid; only autonomous detours are refused.
        return flow.steps.none { taught ->
            taught is Step.Tap && listOfNotNull(taught.target.text, taught.target.contentDescription).any { mode(it) == destination }
        }
    }

    /** A non-editable "Search" box/button (upper part of the screen) that opens the search field. */
    private fun searchOpener(snap: ScreenSnapshot): UiElement? {
        val hit = snap.appElements()
            .filter { it.visible && it.enabled && onScreen(snap, it) && !it.editable && it.bounds.top < snap.screenHeight / 2 }
            .filter { !isLocationBox(it) && !isLocationBox(snap.elements[Descriptors.clickableFor(snap, it.index)]) }
            .filter { e ->
                val l = TextNormalizer.normalize(e.label)
                l == "search" || l.startsWith("search for") || l.startsWith("search or") || l.contains("open search") ||
                    // "Search Apps & Games" (Play Store): a short "search …" box label.
                    (l.startsWith("search ") && l.split(' ').size <= 5 && snap.elements[Descriptors.clickableFor(snap, e.index)].clickable) ||
                    (e.clickable && TextNormalizer.viewIdTokens(e.viewId).let { "search" in it && ("box" in it || "bar" in it || "edit" in it) }) ||
                    // Myntra names the bar itself ("HPSearchBar"); its tappable part is a child
                    // showing rotating hints ("Pants", "Dresses", …).
                    l.replace(" ", "").let { it.endsWith("searchbar") || it.endsWith("searchbox") }
            }
            .minByOrNull { if (it.clickable) 0 else 1 }
            // No search box up top: a "Search" tab in the bottom navigation bar (Play Store).
            ?: snap.appElements().firstOrNull { e ->
                e.visible && e.enabled && onScreen(snap, e) && !e.editable && e.bounds.top > snap.screenHeight * 3 / 4 &&
                    TextNormalizer.normalize(e.label).let { it == "search" || it.startsWith("search tab") } &&
                    snap.elements[Descriptors.clickableFor(snap, e.index)].clickable
            }
            ?: return null
        if (snap.elements[Descriptors.clickableFor(snap, hit.index)].clickable) return hit
        return snap.descendants(hit.index).filter { it.visible && it.enabled && it.clickable && onScreen(snap, it) }
            .maxByOrNull { it.bounds.area } ?: hit
    }

    /** A unique native bottom Home/Delivery tab, never an address name or another mode. */
    private fun deliveryHomeTab(snap: ScreenSnapshot): UiElement? = snap.appElements().filter { e ->
        if (!e.visible || !e.enabled || !onScreen(snap, e) || e.bounds.top <= snap.screenHeight * 3 / 4 ||
            TextNormalizer.normalize(e.label) !in setOf("home", "delivery")) return@filter false
        val row = snap.elements[Descriptors.clickableFor(snap, e.index)]
        if (!row.clickable || !onScreen(snap, row) || row.bounds.width > snap.screenWidth / 2 ||
            row.bounds.height > snap.screenHeight / 5) return@filter false
        generateSequence(e.parent.takeIf { it >= 0 }) { p -> snap.elements[p].parent.takeIf { it >= 0 } }
            .take(5).any { p -> TextNormalizer.viewIdTokens(snap.elements[p].viewId).any { it in setOf("navigation", "nav") } }
    }.toList().singleOrNull()

    private suspend fun returnToDeliveryHome(snap: ScreenSnapshot, home: UiElement): StepResult.Stop? {
        if (risk.assess(snap, home).risk != com.echoflow.core.safety.ActionRisk.SAFE ||
            GestureSafety.blocker(snap, home.index) != null) return StepResult.Stop(RunStatus.HALTED,
                "I couldn't safely return to the delivery Home tab.")
        events += "returned directly to the delivery Home tab"
        val o = act(PlannedAction.Click(snap.id, home.index, gesture = true),
            GateContext(explicitlyTaught = true, resolverConfidence = 0.9), snap)
        if (o !is ActionOutcome.Performed) return tripped() ?: StepResult.Stop(RunStatus.HALTED,
            "I couldn't open the delivery Home tab (${describe(o)}).")
        val started = host.nowMs()
        var after = host.current() ?: snap
        while (searchOpener(after) == null && after.appElements().none {
                it.visible && it.enabled && it.editable && !it.password && !isLocationBox(it) && onScreen(after, it) }) {
            tripped()?.let { return it }
            if (after.packageName != snap.packageName || host.nowMs() - started >= ADDRESS_SETTLE_MS)
                return StepResult.Stop(RunStatus.HALTED, "The delivery Home search didn't appear after the single Home tap.")
            after = host.awaitSettled(after.id, 1_000) ?: host.current()
                ?: return StepResult.Stop(RunStatus.HALTED, "I couldn't see the delivery Home screen.")
        }
        return null
    }

    /**
     * A size picker that opens after "Add to bag" (Myntra): with one size, pick it; with several,
     * ask which. Then tap the sheet's Done / Add to bag. Null when there's no such sheet.
     */
    private suspend fun handleSizeSheet(): StepResult.Stop? {
        val snap = readable(host.current()) ?: return null
        val els = snap.appElements().filter { it.visible }
        val heading = els.any { e -> TextNormalizer.normalize(e.label).let { it == "select size" || it.startsWith("size ") || it == "size" } }
        if (!heading) return null
        fun name(e: UiElement) = snap.descendants(e.index, maxDepth = 3).firstNotNullOfOrNull { it.label?.takeIf { l -> "size" !in l.lowercase() } } ?: e.label.orEmpty()
        val sizes = els.filter { e ->
            e.clickable && (e.viewId.orEmpty() + " " + e.label.orEmpty()).contains("size", ignoreCase = true) &&
                listOf("chart", "guide").none { (e.label ?: "").contains(it, ignoreCase = true) }
        }.filter { name(it).isNotBlank() }
        fun confirm(s: ScreenSnapshot) = s.appElements().filter { it.visible && (it.clickable || it.className.contains("Button")) }.firstOrNull { e ->
            // (Myntra's is described "buy_done_button" with a "DONE" text inside.)
            val labels = (listOfNotNull(e.label) + s.descendants(e.index, maxDepth = 2).mapNotNull { it.label }).map(TextNormalizer::normalize)
            labels.any { it in SIZE_CONFIRM } && risk.assess(s, e).risk == com.echoflow.core.safety.ActionRisk.SAFE
        }
        val size = when (sizes.size) {
            0 -> null
            1 -> sizes.single()
            else -> {
                val names = sizes.map(::name).distinct().take(8)
                val answer = host.ask("Which size should I pick? I can see: ${names.joinToString(", ")}.", names)
                    ?: return StepResult.Stop(RunStatus.NO_ANSWER, "I needed a size and didn't get one, so nothing was added.")
                sizes.firstOrNull { TextNormalizer.normalize(name(it)) == TextNormalizer.normalize(answer) }
                    ?: sizes.firstOrNull { ElementResolver.textMatch(name(it), answer) > 0 }
                    ?: return StepResult.Stop(RunStatus.HALTED, "\"$answer\" isn't one of the sizes (${names.joinToString(", ")}), so nothing was added.")
            }
        }
        var now = snap
        if (size != null) {
            events += "picked size \"${name(size)}\""
            act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, size.index)), GateContext(explicitlyTaught = true, resolverConfidence = 0.9), snap)
            now = readable(host.current()) ?: snap
        }
        val done = confirm(now) ?: return StepResult.Stop(RunStatus.HALTED, "I picked a size but couldn't find the button to add it to the bag.")
        events += "tapped \"${done.label ?: "Done"}\" on the size sheet"
        val o = act(PlannedAction.Click(now.id, Descriptors.clickableFor(now, done.index)), GateContext(explicitlyTaught = true, resolverConfidence = 0.9), now)
        return if (o is ActionOutcome.Performed) tripped() else tripped() ?: StepResult.Stop(RunStatus.HALTED, "I couldn't add it to the bag (${describe(o)}).")
    }

    /** A delivery-location box ("Search for area, street name…", pincode), not a product search. */
    private fun isLocationBox(e: UiElement): Boolean {
        val words = listOfNotNull(e.label, e.hintText).flatMap(TextNormalizer::tokens) + TextNormalizer.viewIdTokens(e.viewId)
        return words.any { it in LOCATION_WORDS }
    }

    /** The first (top-most) result whose own label contains [item], below the search field. */
    /**
     * An "Add to cart / bag / basket" button, by its label or its view id (Amazon's is labelled
     * "Submit", id add-to-cart-button). Never one whose label or id says buy now / pay / order.
     */
    private fun addToCartButton(snap: ScreenSnapshot): UiElement? = snap.appElements()
        // (Myntra's main button is a text inside a tappable bar.)
        .filter { it.visible && (it.clickable || it.className.contains("Button") || snap.elements[Descriptors.clickableFor(snap, it.index)].clickable) }
        .filter { e ->
            val label = TextNormalizer.normalize(e.label)
            val id = TextNormalizer.viewIdTokens(e.viewId)
            ADD_TO_CART_LABELS.any { label == it || label.startsWith("$it ") } ||
                ("add" in id && listOf("cart", "bag", "basket").any { it in id })
        }
        // Not a "Similar products" carousel card's own button: that adds a different item.
        .filter { e -> generateSequence(snap.elements.getOrNull(e.parent)) { snap.elements.getOrNull(it.parent) }.none { it.className.endsWith("HorizontalScrollView") } }
        .filter { e -> risk.assess(snap, e).risk == com.echoflow.core.safety.ActionRisk.SAFE }
        .minByOrNull { it.bounds.top }

    /**
     * The first search result, by position. Product cards (a title with a price or a star rating
     * just below it) come first, which skips AI summaries and video ads above the list; among the
     * first few, one whose title names the item wins. Without product cards: the first clickable
     * row with a title-like label (3+ words).
     */
    /** Elements inside an AI-written summary block ("Researched by AI" on Amazon): never results. */
    private fun aiSummary(snap: ScreenSnapshot): Set<Int> {
        val marks = snap.appElements().filter { e -> TextNormalizer.normalize(e.label).let { it == "researched by ai" || it.startsWith("ai generated") || it.contains("summarised by ai") || it.contains("summarized by ai") } }
        val out = mutableSetOf<Int>()
        for (m in marks) {
            var top = m.parent
            var hops = 0
            while (top >= 0 && hops < 4 && !snap.elements[top].clickable) { top = snap.elements[top].parent; hops++ }
            if (top >= 0) out += snap.descendants(top, maxDepth = 12).map { it.index } + top
        }
        return out
    }

    private fun topResult(snap: ScreenSnapshot, item: String?, allowNonProducts: Boolean = true): UiElement? {
        val summary = aiSummary(snap)
        val els = snap.appElements().filter { it.visible && it.index !in summary }
        // Amazon heads its list with "Results"; banners and AI summaries sit above it.
        val listTop = els.firstOrNull { TextNormalizer.normalize(it.label) in RESULTS_HEADINGS }?.bounds?.bottom ?: 0
        val rows = els
            .filter { !it.editable && it.bounds.top > snap.screenHeight / 8 && it.bounds.top >= listTop }
            .filter { e -> (e.label?.trim()?.split(Regex("\\s+"))?.size ?: 0) in 3..40 && (e.label?.length ?: 0) >= 15 }
            .filter { Descriptors.clickableFor(snap, it.index).let { c -> snap.elements[c].clickable } }
            .filter { e ->
                TextNormalizer.normalize(e.label).let { l ->
                    !l.startsWith("view sponsored") && !l.startsWith("sponsored ad from") && !l.startsWith("results for") && !l.startsWith("showing results") &&
                        !l.startsWith("ref ") && !l.contains("http") && !l.contains("location") &&
                        !l.contains("filter") && !l.endsWith(" icon") &&
                        // Bottom navigation ("Home Tab 1 of 6") and a card's rating line aren't titles.
                        !NAV_TAB.containsMatchIn(l) && !notATitle(l) && !e.label.orEmpty().trim().startsWith("₹") &&
                        // A delivery address line ("…, Bengaluru, Karnataka 560001, India") isn't a result.
                        !PINCODE.containsMatchIn(e.label.orEmpty()) && !l.endsWith(" india")
                }
            }
            .sortedBy { it.bounds.top * 10 + it.bounds.left }
            .distinctBy { Descriptors.clickableFor(snap, it.index) }
        fun productLike(e: UiElement) = els.any { o ->
            o.bounds.top >= e.bounds.top && o.bounds.top <= e.bounds.bottom + PRODUCT_DETAIL_SPAN &&
                o.bounds.left < e.bounds.right && o.bounds.right > e.bounds.left &&
                (TextNormalizer.tokens(o.label).let { t -> t.size in 1..6 && (TextNormalizer.containsPhrase(t, OUT_OF_5) || SafetyLexicon.amountOf(t) != null) } ||
                    // A bare star rating under the title ("4.4").
                    STAR_RATING.matches(o.label.orEmpty().trim()))
        }
        val products = rows.filter(::productLike)
        // "The first result" means the first real product, not an ad; an ad product only if no
        // real one is on screen, and other rows only when there are no products at all.
        val pool = products.filterNot { sponsored(snap, it) }
            .ifEmpty { products }
            .ifEmpty { if (allowNonProducts) rows.filterNot { sponsored(snap, it) }.ifEmpty { rows } else emptyList() }
        if (item != null) pool.take(4).firstOrNull { ElementResolver.valueMatch(item, it.label, emptyList()) > 0 }?.let { return it }
        return pool.firstOrNull()
    }

    /** At least half of the searched words appear in one of the top product titles. */
    private fun resemblesSearch(snap: ScreenSnapshot, want: String): Boolean {
        val words = TextNormalizer.tokens(want).filter { it.length >= 3 }.map { if (it.length > 4 && it.endsWith("s")) it.dropLast(1) else it }
        if (words.isEmpty()) return true
        val need = (words.size + 1) / 2
        val searched = TextNormalizer.normalize(want)
        val summary = aiSummary(snap)
        val titles = snap.appElements()
            .filter { it.visible && it.index !in summary && !it.editable && it.bounds.top > snap.screenHeight / 8 && (it.label?.length ?: 0) >= 15 }
            .mapNotNull { it.label }
            .filter { l -> TextNormalizer.normalize(l).let { n -> !notATitle(n) && n != searched } }
            .take(12)
        return titles.any { t ->
            val tokens = TextNormalizer.tokens(t)
            words.count { w -> tokens.any { tok -> tok == w || tok.startsWith(w) || (w.length >= 4 && tok.contains(w)) } } >= need
        }
    }

    /** Price, rating and badge lines on a product card: never its title. */
    private fun notATitle(n: String): Boolean =
        n.contains("out of 5 stars") || n.contains("bought in past") || n.startsWith("researched by") || n.contains("mrp") ||
            n.contains("m r p") || n.startsWith("results for") || n.startsWith("showing results") || n.contains("search") ||
            n.startsWith("view sponsored") || n.contains("sponsored video") || n.startsWith("shop the ") || n.contains("store on amazon") ||
            n.startsWith("pause") || n.startsWith("play ") || n.contains("credit card") || n.contains("debit card") || n.contains("cashback") || Regex("^\\W*\\d").containsMatchIn(n)

    /** The product's title on its card: the longest label that isn't a price, rating or badge. */
    private fun cardTitle(snap: ScreenSnapshot, e: UiElement): String {
        // The result's own text is its title when it reads like one (a bank-offer line on the card can be longer).
        e.label?.takeIf { l -> l.length >= 15 && !notATitle(TextNormalizer.normalize(l)) && !l.trim().startsWith("₹") && !l.contains("credit card", ignoreCase = true) }
            ?.let { return productName(it) }
        val card = Descriptors.clickableFor(snap, e.index)
        val labels = (listOf(e) + snap.descendants(card, maxDepth = 8)).mapNotNull { it.label }
            .filter { l -> !notATitle(TextNormalizer.normalize(l)) && !l.trim().startsWith("₹") }
        return productName(labels.maxByOrNull { productName(it).length } ?: e.label.orEmpty())
    }

    private fun sponsored(snap: ScreenSnapshot, e: UiElement): Boolean {
        if (TextNormalizer.normalize(e.label).startsWith("sponsored")) return true
        // Only a card-sized container counts: a list-wide one holds other cards' "Sponsored" labels too.
        val card = Descriptors.clickableFor(snap, e.index)
        if (card == e.index || snap.elements[card].bounds.height > snap.screenHeight / 2) return false
        return snap.descendants(card, maxDepth = 6).any { TextNormalizer.normalize(it.label).let { l -> l == "sponsored" || l.startsWith("sponsored ad") } }
    }

    /** "Go to detail page for "JETech Matte Case for iPhone…" Not eligible…" → "JETech Matte Case for iPhone…". */
    private fun productName(label: String): String {
        // (Myntra puts brand and product on two lines.)
        var t = label.replace(Regex("\\s+"), " ").trim().removePrefix("Go to detail page for").trim()
        t = t.replace(Regex("^Sponsored Ad\\s*-\\s*", RegexOption.IGNORE_CASE), "")
        if (t.startsWith("\"")) t = t.drop(1).substringBefore("\"")
        return if (t.length <= 60) t else t.take(57).substringBeforeLast(' ') + "…"
    }

    /** Options already set on a product page: "Size: XL", "Colour: Fog Teal". */
    private fun variantsOn(snap: ScreenSnapshot): List<String> {
        val labelled = snap.appElements().filter { it.visible && !it.label.isNullOrBlank() }
        val found = mutableListOf<String>()
        labelled.forEachIndexed { k, e ->
            val l = e.label!!.trim()
            VARIANT.find(l)?.let { m -> found += "${m.groupValues[1].lowercase()} ${m.groupValues[2].trim()}"; return@forEachIndexed }
            // Split across two elements: "Size:" then "XL" (Amazon).
            VARIANT_NAME.find(l)?.let { m ->
                labelled.getOrNull(k + 1)?.label?.trim()?.takeIf { it.length in 1..24 && VARIANT_NAME.find(it) == null }
                    ?.let { v -> found += "${m.groupValues[1].lowercase()} $v" }
            }
        }
        return found.distinctBy { it.substringBefore(' ') }.take(2)
    }

    private fun firstResult(snap: ScreenSnapshot, item: String): UiElement? = snap.appElements()
        .filter { it.visible && !it.editable && it.bounds.top > snap.screenHeight / 8 && (it.label?.length ?: 0) >= item.length }
        .filter { ElementResolver.valueMatch(item, it.label, emptyList()) >= 0.8 }
        .filter { Descriptors.clickableFor(snap, it.index).let { c -> snap.elements[c].clickable } }
        .minByOrNull { it.bounds.top * 10 + it.bounds.left }

    /** Waits (up to [OPAQUE_GRACE_MS]) for a blank loading frame to be replaced by real content. */
    private suspend fun readable(snap: ScreenSnapshot?): ScreenSnapshot? {
        var s = snap ?: return null
        val start = host.nowMs()
        while (guard.classify(s).kinds == setOf(SensitiveKind.OPAQUE_UNKNOWN) && host.nowMs() - start < OPAQUE_GRACE_MS) {
            s = host.awaitSettled(s.id, 1_000) ?: host.current() ?: return s
        }
        return s
    }

    private suspend fun openCart(snap: ScreenSnapshot): ScreenSnapshot? {
        val button = snap.appElements()
            .filter { it.visible && it.label != null }
            .firstOrNull { e -> TextNormalizer.normalize(e.label).let { l -> CART_WORDS.any { w -> l == w || l.startsWith("$w ") } } }
            ?: return null
        events += "opened the cart via \"${button.label}\""
        val o = act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, button.index)), GateContext(explicitlyTaught = true, resolverConfidence = 0.9), snap)
        return if (o is ActionOutcome.Performed) host.awaitSettled(snap.id, 3_000) ?: host.current() else null
    }

    private fun lookahead(steps: List<Step>, i: Int, snap: ScreenSnapshot, slots: Map<String, String>): Int? {
        for (j in i + 1 until minOf(steps.size, i + 4)) {
            val later = steps[j]
            // Only plain taps may be skipped; typing or value-dependent steps must always run.
            val skipped = steps.subList(i, j)
            if (skipped.any { it !is Step.Tap || it.slot != null }) return null
            val r = resolve(later, snap, slots) ?: continue
            if (r.score >= LOOKAHEAD_SCORE) return j
        }
        return null
    }

    // ---- popups and dialogs ----

    private data class Dialog(val kind: String, val text: String)

    /** Dialogs asking to throw away state (replace/clear cart). These always go to the user. */
    private fun decisionDialog(snap: ScreenSnapshot): Dialog? {
        val labels = popupLabels(snap)
        val joined = labels.joinToString(" ").let(TextNormalizer::normalize)
        val hit = listOf("replace cart", "items already in cart", "start afresh", "clear cart", "discard", "replace item",
            "your cart contains", "items from another", "different restaurant").firstOrNull { joined.contains(it) }
        return hit?.let { Dialog("replace-cart", labels.filter { it.length > 15 }.maxByOrNull { it.length } ?: labels.first()) }
    }

    private suspend fun handleDecisionDialog(before: ScreenSnapshot, d: Dialog): StepResult? {
        val answer = host.ask("Your cart already has other items. The app says: ${d.text.trim()} Should I replace them?", listOf("yes", "no"))
        val yes = answer != null && isYes(answer)
        events += "asked about existing cart: ${if (yes) "replace" else "keep"}"
        val words = if (yes) listOf("replace", "yes", "start afresh", "clear", "ok") else listOf("no", "cancel", "keep")
        // Asking took seconds; act on the screen as it is now.
        val snap = host.current() ?: before
        if (decisionDialog(snap) == null) return StepResult.Stop(RunStatus.HALTED, "The cart dialog closed before I could answer it.")
        // Buttons only (the dialog title "Replace cart item?" also starts with "replace").
        val buttons = snap.appElements().filter { it.visible && it.label != null && (it.clickable || it.className.contains("Button")) }
        fun norm(e: UiElement) = TextNormalizer.tokens(e.label).joinToString(" ")
        val button = buttons.firstOrNull { e -> words.any { norm(e) == it } }
            ?: buttons.firstOrNull { e -> words.any { w -> norm(e).startsWith("$w ") } }
        if (!yes) {
            button?.let { act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, it.index)), GateContext(isRecovery = true), snap) }
            return StepResult.Stop(if (answer == null) RunStatus.NO_ANSWER else RunStatus.HALTED, "I kept your existing cart and stopped, as you asked.")
        }
        if (button == null) return StepResult.Stop(RunStatus.HALTED, "I couldn't find the replace button on the cart dialog.")
        // The user explicitly agreed, so this counts as a taught, fully confident step.
        val o = act(PlannedAction.Click(snap.id, Descriptors.clickableFor(snap, button.index)), GateContext(explicitlyTaught = true, resolverConfidence = 1.0), snap)
        return if (o is ActionOutcome.Performed) null else StepResult.Stop(RunStatus.HALTED, "I couldn't replace the cart items (${describe(o)}).")
    }

    /** Labels inside a popup: a smaller application window on top, or a dialog/bottom-sheet node. */
    private fun popupLabels(snap: ScreenSnapshot): List<String> {
        val appWindows = snap.windows.filter { it.type == WindowType.APPLICATION }
        val top = appWindows.maxByOrNull { it.layer }
        val popupWindow = top?.takeIf { appWindows.size > 1 && it.bounds.area < snap.screenArea * 0.9 }
        // A bottom-sheet dialog fills the screen (its dimmed background is "touch_outside").
        val sheetWindow = snap.elements.firstOrNull { it.viewId?.endsWith(":id/touch_outside") == true }?.windowId
        val inPopup: (UiElement) -> Boolean = if (sheetWindow != null) {
            { it.windowId == sheetWindow }
        } else if (popupWindow != null) {
            { it.windowId == popupWindow.id }
        } else {
            val roots = snap.elements.filter { e -> POPUP_CLASSES.any { e.className.contains(it, ignoreCase = true) } || e.viewId?.contains("dialog", true) == true || e.viewId?.contains("bottom_sheet", true) == true }
            val ids = roots.flatMap { r -> listOf(r.index) + snap.descendants(r.index).map { it.index }.toList() }.toSet()
            ({ it.index in ids })
        }
        return snap.elements.filter { it.visible && inPopup(it) }.mapNotNull { it.label }
    }

    /** The app says a search found nothing. */
    private fun noResults(snap: ScreenSnapshot): Boolean = snap.appElements().any { e ->
        e.visible && TextNormalizer.normalize(e.label).let { l -> l.isNotEmpty() && l.split(' ').size <= 14 && NO_RESULTS.any { l.contains(it) } }
    }

    /** "Try again" / "Retry" (exact labels only, never "Retry payment") on an error page. */
    private fun retryButton(snap: ScreenSnapshot): Int? {
        val labels = snap.appElements().filter { it.visible }.mapNotNull { it.label?.let(TextNormalizer::normalize) }
        if (labels.none { l -> ERROR_TEXTS.any { l.contains(it) } }) return null
        return snap.appElements().firstOrNull { e ->
            e.visible && e.label != null && (e.clickable || e.className.contains("Button")) &&
                TextNormalizer.normalize(e.label) in RETRY_LABELS
        }?.index
    }

    private fun dismissButton(snap: ScreenSnapshot): Int? {
        val labels = popupLabels(snap)
        if (labels.isEmpty()) return null
        // An unlabelled ✕ found by its id ("crossButton", "close_button") closes without agreeing to anything.
        val sheetWindow = snap.elements.firstOrNull { it.viewId?.endsWith(":id/touch_outside") == true }?.windowId
        snap.appElements().firstOrNull { e ->
            e.visible && e.clickable && e.label.isNullOrBlank() && (sheetWindow == null || e.windowId == sheetWindow) &&
                TextNormalizer.viewIdTokens(e.viewId).let { t -> t.any { it in CLOSE_ID_WORDS } && t.none { it in setOf("cart", "order", "account") } }
        }?.let { return it.index }
        val candidates = snap.appElements().filter { e -> e.visible && e.label != null && e.label in labels }
        return candidates.firstOrNull { e ->
            val t = TextNormalizer.tokens(e.label).joinToString(" ")
            DISMISS.any { w -> t == w } || (e.text.isNullOrBlank() && DISMISS_DESC.any { w -> t == w || t.startsWith("$w ") })
        }?.index
    }

    // ---- helpers ----

    private fun scrollableList(snap: ScreenSnapshot): UiElement? =
        snap.appElements().filter { it.scrollable && it.visible }.maxByOrNull { it.bounds.area }
            // Web pages (Amazon's product page) often don't flag themselves scrollable.
            ?: snap.appElements().filter { e -> e.visible && SCROLL_CLASSES.any { e.className.endsWith(it) } && e.bounds.area * 3 > snap.screenArea }
                .maxByOrNull { it.bounds.area }

    /** Labels of elements that look like the taught target (same class/parent): list options. */
    private fun optionsLike(snap: ScreenSnapshot, target: ElementDescriptor): List<String> {
        val parentSig = target.parentSignature
        // If the slot lives in the row (an "ADD" next to a dish name), offer the rows' names.
        val slotInRow = target.context.any { it.contains("{") } && target.text?.contains("{") != true && target.contentDescription?.contains("{") != true
        return snap.appElements()
            .filter { it.visible && it.label != null && it.className == target.className && (parentSig == null || snap.elements.getOrNull(it.parent)?.let(Descriptors::signature) == parentSig) }
            .mapNotNull { e ->
                if (slotInRow) {
                    Descriptors.rowContext(snap, e.index).firstOrNull { l -> l.any(Char::isLetter) && !l.trim().startsWith("₹") && l != e.label }
                } else {
                    e.label
                }
            }
            .map { it.take(40) }
            .distinct()
            .take(5)
    }

    private fun offlineMessage(i: Int) =
        "The phone isn't connected to the internet, so the app couldn't load. I stopped at step ${i + 1} without adding anything. Connect and ask me again."

    private fun stuckMessage(step: Step, i: Int, total: Int, snap: ScreenSnapshot?, slots: Map<String, String>): String {
        val shown = stepTarget(step)?.fill(slots)?.display
        // A label goes in quotes; a phrase ("the button near …", "the next button") doesn't.
        val what = when {
            step is Step.TypeText -> "the box to type in"
            shown == null -> "the next button"
            shown.startsWith("the button near") -> shown
            else -> "\"$shown\""
        }
        val language = snap?.let { nonLatinShare(it) } ?: 0.0
        return when {
            language > 0.5 -> "The app seems to be in a different language, so I can't find $what (step ${i + 1} of $total). Please switch the app back to English."
            else -> "I couldn't find $what on this screen (step ${i + 1} of $total), so I stopped without tapping anything."
        }
    }

    private fun nonLatinShare(snap: ScreenSnapshot): Double {
        val labels = snap.appElements().mapNotNull { it.label }.filter { it.any(Char::isLetter) }
        if (labels.isEmpty()) return 0.0
        return labels.count { l -> l.count { it.isLetter() && it.code > 0x24F } > l.count { it.isLetter() } / 2 }.toDouble() / labels.size
    }

    private fun stepTarget(step: Step): ElementDescriptor? = when (step) {
        is Step.Tap -> step.target
        is Step.TypeText -> step.target
        is Step.RepeatTap -> step.target
        is Step.LaunchApp -> null
    }

    private fun isLauncher(pkg: String) = LAUNCHER.containsMatchIn(pkg)

    private fun isOwnOrSystem(pkg: String) = pkg == "com.echoflow" || pkg.startsWith("com.android.systemui")

    private fun result(status: RunStatus, message: String, i: Int, steps: List<Step>) = ReplayResult(
        status = status,
        message = (notes + message).joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) },
        stoppedAtStep = i + 1,
        totalSteps = steps.size,
        stepDescription = steps.getOrNull(i)?.description,
        events = events.toList(),
        sawOnScreen = if (status == RunStatus.HALTED || status == RunStatus.NO_ANSWER) whatISaw() else emptyList(),
    )

    /**
     * The screen a stuck run ended on, as short labels: redacted (typed text, numbers and emails
     * masked), and nothing at all from payment, OTP, password, login or unreadable screens.
     */
    private fun whatISaw(): List<String> {
        val snap = host.current() ?: return emptyList()
        if (guard.classify(snap).kinds.isNotEmpty()) return emptyList()
        return RecoveryPrompt.screenItems(snap)
            .mapNotNull { item -> item.label?.takeIf { it.length in 2..60 && it.any(Char::isLetter) }?.let { if (item.inPopup) "$it (pop-up)" else it } }
            .distinct()
            .take(14)
    }

    /**
     * Enter is pressed for the user only in a search box, never in a chat/comment/compose box, where
     * Enter can send or post the text:
     *  - a multi-line or message-type field: never;
     *  - the field says search (hint, id, class or description): yes, even "Search messages";
     *  - the field says message, comment, note…: no;
     *  - the field says nothing (a Compose box whose placeholder is gone): only if the teacher
     *    opened it from a search control (the step right before typing was "Search").
     * Evidence comes from the field itself, as seen now and as taught, never from the lesson's words.
     */
    private fun isSearchField(e: UiElement, steps: List<Step>, typeIndex: Int): Boolean {
        if (com.echoflow.core.model.InputTypes.isMessageLike(e.inputType)) return false
        val taught = (steps.getOrNull(typeIndex) as? Step.TypeText)?.target
        val words = (TextNormalizer.tokens(e.hintText) + TextNormalizer.tokens(e.contentDescription) +
            TextNormalizer.viewIdTokens(e.viewId) + TextNormalizer.viewIdTokens(e.className.substringAfterLast('.')) +
            TextNormalizer.viewIdTokens(taught?.viewId) + TextNormalizer.tokens(taught?.contentDescription) +
            TextNormalizer.viewIdTokens(taught?.parentSignature)).toSet()
        if (words.any { it in SEARCH_FIELD_WORDS }) return true
        if (words.any { it in MESSAGE_FIELD_WORDS }) return false
        val opener = (steps.getOrNull(typeIndex - 1) as? Step.Tap)?.target ?: return false
        return (TextNormalizer.tokens(opener.text) + TextNormalizer.tokens(opener.contentDescription) +
            TextNormalizer.viewIdTokens(opener.viewId)).any { it in SEARCH_FIELD_WORDS }
    }

    companion object {
        private val SEARCH_FIELD_WORDS = setOf("search", "find", "query", "lookup")
        private val DIGIT = Regex("\\d") // masks ticking numbers when comparing advice screens
        private val MESSAGE_FIELD_WORDS = setOf(
            "message", "messages", "msg", "reply", "comment", "comments", "chat", "compose", "caption",
            "note", "notes", "body", "post", "status", "tweet", "mail", "email", "subject", "write", "review",
        )
        const val STEP_BUDGET_MS = 12_000L
        /** AI help: at most this many suggestions per step, only after the step was stuck this long. */
        const val MAX_ADVICE = 3
        const val ADVISE_AFTER_MS = 5_000L
        const val ADVICE_TARGET_CONFIDENCE = 0.75
        const val MAX_RESULT_OPENS = 3
        private val DISTANCE = Regex("^\\d+(\\.\\d+)?\\s*(m|km|mi)$", RegexOption.IGNORE_CASE)
        /** How long after pressing enter to wait for a searched value before asking (T10: < 30 s). */
        const val QUICK_ASK_MS = 4_000L
        const val ADD_EFFECT_WAIT_MS = 3_000L
        private const val SOURCE_EFFECT_WAIT_MS = 2_000L
        private val STAR_RATING = Regex("[1-5]\\.[0-9]")
        private val NAV_TAB = Regex("\\btab \\d+ of \\d+\\b")
        private val NEGATIONS = setOf("not", "no", "dont", "don't", "except", "but", "instead", "nahi", "mat")
        private val GENERIC_ADDRESS_NAMES = setOf("other", "others", "new", "current")
        private val ADDRESS_ALIASES = mapOf(
            setOf("ghar", "mera ghar", "my place", "house") to "home",
            setOf("office", "daftar", "my office", "workplace") to "work",
        )
        private val VARIANT_NAME = Regex("^(size|colour|color)\\s*:?$", RegexOption.IGNORE_CASE)
        private val VARIANT = Regex("^(size|colour|color)\\s*:\\s*(.{1,24})$", RegexOption.IGNORE_CASE)
        /** Home-screen apps (Samsung One UI, Pixel, MIUI, Lawnchair and others). */
        private val LAUNCHER = Regex("launcher|\\.home$|\\.homescreen|lawnchair|trebuchet", RegexOption.IGNORE_CASE)
        private val CART_BAR = Regex("^\\d+ items? added")
        private val UNAVAILABLE = listOf(
            "outside delivery range", "not delivering", "doesn t deliver", "does not deliver", "not serviceable",
            "currently closed", "temporarily closed", "closed now", "closed for", "currently unavailable",
            "not accepting orders", "sold out", "out of stock",
        )
        private val NO_RESULTS = listOf(
            "no results", "no result found", "no matching", "nothing found", "no items found", "no dishes",
            "couldn t find", "couldnt find", "could not find", "didn t find", "did not match", "no match", "0 results",
            "no products", "we couldn t", "sorry we",
        )
        const val MAX_PRODUCT_SCROLLS = 8
        private val ADD_TO_CART_LABELS = listOf("add to cart", "add to bag", "add to basket", "add to trolley")
        /** How far below a result title its price/rating may sit (px) to count as a product card. */
        const val PRODUCT_DETAIL_SPAN = 450
        private val OUT_OF_5 = listOf("out", "of", "5")
        private val RESULTS_HEADINGS = setOf("results", "search results", "all results")
        private val SCROLL_CLASSES = listOf("WebView", "RecyclerView", "ScrollView", "ListView")
        private val ERROR_TEXTS = listOf(
            "something went wrong", "went wrong", "couldn t load", "couldnt load", "could not load", "unable to load",
            "no internet", "not connected", "oops", "failed to load", "please try again",
        )
        private val RETRY_LABELS = setOf("try again", "retry", "reload", "refresh", "tap to retry")
        const val SLOT_TAP_SCORE = 0.5
        const val FIELD_SCORE = 0.45
        const val LOOKAHEAD_SCORE = 0.85
        /** The next taught control, by its own view id, proving the source already opened. */
        const val SOURCE_OPEN_SCORE = 0.75
        const val MAX_SCROLLS = 3
        const val OPAQUE_GRACE_MS = 6_000L
        private const val ADDRESS_SETTLE_MS = 4_000L
        const val LOOKAHEAD_AFTER_MS = 2_500L
        private val ADDRESS_HEADINGS = listOf("select a saved address", "select delivery address","select a delivery address", "choose a delivery address",
            "choose delivery address", "select address", "saved addresses", "deliver to", "choose address", "select delivery location")
        private val ADDRESS_BARS = listOf("selected address is", "delivering to", "deliver to", "delivery address")
        private val NOT_ADDRESS = listOf(
            "enter location", "add address", "add new", "use current location", "grant", "search",
            "buy", "offer", "pay", "save", "bank", "card", "emi", "coupon", "deal",
            // The home screen's own "Deliver to …" bar and "Use my current location" aren't saved addresses.
            "deliver", "current location",
        )
        /** How long a results list gets to show product cards before other rows count as results. */
        const val NON_PRODUCT_WAIT_MS = 3_000L
        private val PINCODE = Regex("(?<!\\d)\\d{6}(?!\\d)")
        private val SIZE_CONFIRM = setOf("done", "add to bag", "add to cart", "confirm", "continue")
        private val LOCATION_WORDS = setOf("location", "address", "pincode", "pin", "area", "locality", "city")
        private val DELIVERY_OTHER_MODES = setOf("dining", "dine out", "dineout", "healthy mode")
        private val CUSTOMISE_WORDS = listOf(
            "customization", "customisation", "customize", "customise", "choose your", "add ons", "addons",
            "choose from variant", "select any", "select up to", "choose any", "required",
        )
        private val ADD_ITEM_WORDS = listOf("add item", "add to cart", "add to bag")
        private val CART_WORDS =listOf("view cart", "checkout", "go to cart", "view bag", "go to bag", "proceed to cart")
        private val POPUP_CLASSES = listOf("Dialog", "BottomSheet", "PopupWindow")
        private val DISMISS = listOf("close", "not now", "no thanks", "skip", "later", "maybe later", "dismiss", "got it", "okay got it", "ok got it", "got it thanks", "ok", "okay", "x", "×", "✕", "cancel")
        private val CLOSE_ID_WORDS = setOf("close", "cross", "dismiss")
        private val DISMISS_DESC = listOf("close", "dismiss", "cross", "close button", "navigate up")

        fun isYes(answer: String): Boolean {
            val t = TextNormalizer.tokens(answer)
            if (t.any { it in setOf("no", "not", "dont", "nope", "nahi", "cancel", "stop") }) return false
            return t.any { it in setOf("yes", "yeah", "yep", "sure", "ok", "okay", "replace", "haan", "ha", "correct", "right", "go", "confirm", "do") }
        }

        fun wordNumber(answer: String): Int? = TextNormalizer.tokens(answer).firstNotNullOfOrNull {
            it.toIntOrNull() ?: com.echoflow.core.nlu.Utterances.numberWords[it]
        }

        /** "pizza" for an item taught as "margherita pizza", "restaurant", "quantity"… */
        fun slotWord(name: String, def: SlotDef?): String = when (name) {
            "item" -> def?.qualifiers?.lastOrNull() ?: "item"
            "qty" -> "quantity"
            else -> name
        }

        /** B3: "Which restaurant should I order from? Last time it was dominos." */
        fun slotQuestion(name: String, def: SlotDef?): String {
            val last = def?.taughtValue?.takeIf { it.isNotBlank() && name != "qty" }?.let { " Last time it was $it." } ?: ""
            return when (name) {
                "restaurant" -> "Which restaurant should I order from?$last"
                "store" -> "Which store or seller should I use?$last"
                "address" -> "Which address should I deliver to?$last"
                "qty" -> "How many should I order?"
                else -> "Which ${slotWord(name, def)} do you want?$last"
            }
        }

        /** "from Domino's" -> "dominos"; "same as last time" -> the taught value. */
        fun slotAnswer(answer: String, def: SlotDef?): String {
            var words = TextNormalizer.tokens(answer)
            if (def != null && (words.isEmpty() || words.joinToString(" ") in SAME_ANSWERS)) return def.taughtValue
            while (words.size > 1 && words.first() in setOf("from", "the", "a", "an", "at", "to", "order", "get", "some", "i", "want")) words = words.drop(1)
            val q = def?.qualifiers.orEmpty().map(IntentMatcher::singular).toSet()
            val kept = words.filter { IntentMatcher.singular(it) !in q }
            return (kept.ifEmpty { words }).joinToString(" ")
        }

        private val SAME_ANSWERS = setOf(
            "same", "same one", "the same", "same as last time", "same as before", "last one", "the last one",
            "yes", "yeah", "usual", "the usual", "same place", "same restaurant", "yes same",
        )
    }
}
