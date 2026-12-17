package com.vezmo.checkout

import androidx.compose.ui.graphics.painter.Painter
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** What the engine's element (pay-later, Cash App rows) can be asked to do. */
internal interface ElementPort {
    fun confirm()

    fun resolveConfirmation(clientSecret: String?, errorMessage: String?)

    fun clearSelection()
}

/**
 * What the card flow can be asked to do: the card form, the bank step (Instant ACH), paying with what they chose,
 * answering its confirmation.
 */
internal interface CardFlowPort {
    fun presentCard()

    fun confirmCard()

    fun presentBank()

    fun confirmBank()

    fun resolveConfirmation(clientSecret: String?, errorMessage: String?)
}

/** The card from the card form, for the sheet's own Card row (or the bank account linked for Instant ACH). */
internal data class CardChoice(
    /** "•••• 4242". */
    val label: String,
    /** The network's logo, when the engine gives one. */
    val image: Painter?,
)

internal sealed interface SessionPhase {
    data object Loading : SessionPhase

    data class Ready(val error: VezmoError?) : SessionPhase

    data object Paying : SessionPhase

    /** UPI or Pix started: the buyer finishes in their bank app; we watch the session. */
    data class Waiting(val method: QrMethod, val qr: QrPayment) : SessionPhase

    data class Done(val result: CheckoutResult) : SessionPhase

    /** The session can't be paid (expired, already paid, the business can't take payments). */
    data class Closed(val result: CheckoutResult) : SessionPhase
}

/** The selected way to pay: the sheet's Card row, one of the element's rows, our UPI or Pix row, or our Instant ACH row. */
internal enum class Method { Card, Element, Upi, Pix, InstantAch }

internal data class SessionSnapshot(
    val phase: SessionPhase = SessionPhase.Loading,
    val config: CheckoutConfig? = null,
    /** The buyer chose to pay in their own currency. */
    val payLocal: Boolean = false,
    val charge: Charge? = null,
    val methods: SheetMethods? = null,
    /** The element has a method selected and can be paid. */
    val canPay: Boolean = false,
    /** The selected method as the element names it ("Klarna"). */
    val option: String? = null,
    /** The method the buyer paid with, kept for the receipt (the element clears its selection after paying). */
    val paidWith: String? = null,
    /** The same as Vezmo's server read it from the payment (the card's network for its logo). */
    val paidMethod: PaidMethod? = null,
    /** The engine couldn't load (shown in the sheet with Try again). */
    val elementError: String? = null,
    /** Bumped by Try again: rebuilds the engine's views. */
    val elementAttempt: Int = 0,
    val method: Method = Method.Element,
    /** The card typed in the card form, kept when the buyer looks at another method and comes back. */
    val card: CardChoice? = null,
    /** The bank account linked in the engine's bank step for Instant ACH, kept the same way. */
    val bank: CardChoice? = null,
)

private const val PRICE_CHANGED = "The price in your currency just changed. Check the new amount and pay again."

/** The engine isn't set up for this payment (it is loading, or loading again after a currency switch). */
internal const val ENGINE_LOADING = "The card form is still loading. Try again in a moment."
internal const val WALLET_LOADING = "Google Pay is still loading. Try again in a moment."
internal const val BANK_LOADING = "Instant ACH is still loading. Try again in a moment."

/** What the sheet and the receipt call an Instant ACH payment. */
internal const val INSTANT_ACH = "Instant ACH"

/**
 * One checkout, from the session's client token (or a subscription checkout's token) to a result. The money decisions
 * are the server's: this only moves the buyer's confirmation token to Vezmo and the answer back to the engine.
 */
internal class CheckoutSession(
    private val api: CheckoutApi,
    val token: String,
    private val returnUrl: String?,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    /** The token is a subscription checkout's: cards and Google Pay; a first payment or a free trial. */
    val subscription: Boolean = false,
    /** The new card fields: the card's encryption, and the bank's page. */
    private val encrypter: CardEncrypter = VaultEncrypter(),
    val bankStep: BankStepPort = SheetBankStep(),
    /** The API host this session talks to: the dev stand-in for the card vault runs against a dev host only. */
    private val apiHost: String? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val _state = MutableStateFlow(SessionSnapshot())
    val state: StateFlow<SessionSnapshot> = _state
    private val snapshot get() = _state.value

    private var element: ElementPort? = null
    private var cardFlow: CardFlowPort? = null

    /** Which engine view started the payment in progress (its confirmation is answered there). */
    private var confirmViaCard = false
    private var lastPay: PayResponse? = null
    private var lastError: VezmoError? = null
    private var watching: Job? = null
    private var qrIntentId: String? = null

    /** The card form was opened by the buyer: the card it returns becomes the selection. */
    private var awaitingCard = false

    /** The bank step was opened by the buyer: the account it links becomes the selection. */
    private var awaitingBank = false

    /** Vezmo's answer when /pay itself got none (a timeout, a dropped connection) but the payment went through. */
    private var recovered: CheckoutResult? = null

    /** The buyer asked to close and Vezmo is being asked whether a UPI or Pix payment went through. */
    private var closing = false

    /** The press of Pay on the new card fields that Vezmo hasn't decided yet (see VaultPress). */
    private var vaultPress: VaultPress? = null

    /** How long the sheet waits between asks while a bank's page is open, and between tries of a payment in progress. */
    var askGapsMs = listOf(1_500L, 1_500L, 1_500L, 1_500L, 3_000L, 5_000L, 8_000L)
    var askCapMs = 10_000L
    var askForMs = 20 * 60_000L
    var retryGapMs = 1_000L

    private fun set(change: SessionSnapshot.() -> SessionSnapshot) = _state.update(change)

    /** Runs [block] in the session's own scope (engine callbacks, the buyer coming back from a bank app). */
    fun post(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    fun attachElement(element: ElementPort?) {
        this.element = element
    }

    fun attachCardFlow(cardFlow: CardFlowPort?) {
        this.cardFlow = cardFlow
    }

    // ── loading and currency ───────────────────────────────────────────────
    /**
     * @param recovering the sheet is open again after its activity or the app's process was gone (maybe in the middle
     *   of a payment): a session already paid is that payment's result, from Vezmo, rather than "already paid".
     */
    suspend fun load(recovering: Boolean = false) {
        try {
            val config = fetchConfig()
            // The buyer's own currency is offered first when there is an offer (as on the web checkout).
            apply(config, config.localOffer != null)
            // Only out of Loading: after the process was killed mid-payment, the engine's result can arrive first.
            set { if (phase == SessionPhase.Loading) copy(phase = SessionPhase.Ready(null)) else this }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (snapshot.phase != SessionPhase.Loading) return
            if (recovering && !subscription && (e as? VezmoApiError)?.code == VezmoError.Code.AlreadyPaid) {
                val paid = try {
                    resultFromStatus(api.status(token))?.takeIf { it.isPaid }
                } catch (_: VezmoApiError) {
                    null
                }
                if (paid != null) return set { copy(phase = SessionPhase.Done(paid)) }
            }
            close(e)
        }
    }

    /** The buyer switched between their own currency and the price's. */
    fun choosePayLocal(payLocal: Boolean) {
        val config = snapshot.config ?: return
        if (snapshot.phase == SessionPhase.Paying) return
        apply(config, payLocal)
    }

    /** The element's selected method changed (null: nothing selected). Choosing one leaves the card, UPI or Pix. */
    fun setOption(label: String?) {
        val leave = label != null && snapshot.method != Method.Element && snapshot.phase is SessionPhase.Ready
        set { copy(canPay = label != null, option = label?.ifEmpty { null }, method = if (leave) Method.Element else method) }
    }

    /** The buyer tapped the Card row: the card already typed, or the card form to type one. */
    fun chooseCard() {
        if (snapshot.phase !is SessionPhase.Ready) return
        if (snapshot.card != null) {
            element?.clearSelection()
            set { copy(method = Method.Card, phase = SessionPhase.Ready(null)) }
        } else {
            changeCard()
        }
    }

    /** Change (or first type) the card. */
    fun changeCard() {
        if (snapshot.phase !is SessionPhase.Ready) return
        awaitingCard = true
        cardFlow?.presentCard()
    }

    /** The card form reported its card (or none). One the buyer just typed becomes the selection. */
    fun setCard(card: CardChoice?) {
        val chosen = card != null && awaitingCard && snapshot.phase is SessionPhase.Ready
        if (card != null) awaitingCard = false
        if (chosen) element?.clearSelection()
        set {
            if (chosen) copy(card = card, method = Method.Card, phase = SessionPhase.Ready(null)) else copy(card = card)
        }
    }

    /** The buyer tapped the Instant ACH row: the bank account already linked, or the bank step to link one. */
    fun chooseBank() {
        if (snapshot.phase !is SessionPhase.Ready) return
        if (snapshot.bank != null) {
            element?.clearSelection()
            set { copy(method = Method.InstantAch, phase = SessionPhase.Ready(null)) }
        } else {
            changeBank()
        }
    }

    /** Change (or first link) the bank account. */
    fun changeBank() {
        if (snapshot.phase !is SessionPhase.Ready) return
        awaitingBank = true
        cardFlow?.presentBank()
    }

    /** The bank step reported its account (or none). One the buyer just linked becomes the selection. */
    fun setBank(bank: CardChoice?) {
        val chosen = bank != null && awaitingBank && snapshot.phase is SessionPhase.Ready
        if (bank != null) awaitingBank = false
        if (chosen) element?.clearSelection()
        set {
            when {
                chosen -> copy(bank = bank, method = Method.InstantAch, phase = SessionPhase.Ready(null))
                // The bank step went away (the sheet's look changed): pick again.
                bank == null && method == Method.InstantAch && phase is SessionPhase.Ready -> copy(bank = null, method = Method.Element)
                else -> copy(bank = bank)
            }
        }
    }

    /** The engine refused (it isn't set up yet): back to the sheet, in our words. */
    fun engineNotReady(message: String = ENGINE_LOADING) {
        if (snapshot.phase is SessionPhase.Ready || snapshot.phase == SessionPhase.Paying) {
            set { copy(phase = SessionPhase.Ready(VezmoError(VezmoError.Code.Unknown, message))) }
        }
    }

    fun setElementError(message: String?) {
        set { copy(elementError = message, canPay = if (message != null) false else canPay) }
    }

    fun retryElement() {
        set { copy(elementError = null, elementAttempt = elementAttempt + 1) }
    }

    private fun apply(config: CheckoutConfig, payLocal: Boolean) {
        val charge = chargeOf(config, payLocal && config.localOffer != null)
        val methods = sheetMethods(config, charge)
        set {
            // A method that this currency doesn't offer falls back to the element.
            val m = when {
                method == Method.Upi && !methods.upi -> Method.Element
                method == Method.Pix && !methods.pix -> Method.Element
                method == Method.InstantAch && !methods.instantAch -> Method.Element
                else -> method
            }
            copy(config = config, payLocal = charge.localOffer != null, charge = charge, methods = methods, method = m)
        }
    }

    /** UPI or Pix (the sheet's own rows) or back to the element; one method is selected at a time. */
    fun chooseMethod(method: Method) {
        if (snapshot.phase !is SessionPhase.Ready) return
        if (method != Method.Element) element?.clearSelection()
        set { copy(method = method, phase = SessionPhase.Ready(null)) }
    }

    // ── UPI and Pix ────────────────────────────────────────────────────────
    /** Start UPI or Pix: the UPI app link or the Pix code comes back; then we watch the session until it is paid. */
    suspend fun payWithQr(method: QrMethod, billing: QrBilling) {
        if (snapshot.phase !is SessionPhase.Ready) return
        set { copy(phase = SessionPhase.Paying, paidWith = method.title) }
        try {
            val intent = api.intent(token, snapshot.charge?.localOffer)
            qrIntentId = intent.id
            val qr = api.startQr(
                method,
                QrStart(intent.clientSecret, intent.connectedAccountId, intent.livemode, api.checkoutPageUrl(token), billing),
            )
            set { copy(phase = SessionPhase.Waiting(method, qr)) }
            watch()
        } catch (e: VezmoApiError) {
            if (e.code == VezmoError.Code.Expired || e.code == VezmoError.Code.AlreadyPaid) return close(e)
            // UPI and Pix are always in the buyer's currency: an offer that ran out is fetched again, not resent.
            if (e.reason == "local_price_changed") {
                refreshOffer()
                return set { copy(phase = SessionPhase.Ready(VezmoError(VezmoError.Code.Unknown, PRICE_CHANGED))) }
            }
            set { copy(phase = SessionPhase.Ready(e.toVezmoError())) }
        }
    }

    /** The buyer gave up waiting: back to the sheet (a payment made meanwhile still settles). */
    fun stopWaiting() {
        unwatch()
        if (snapshot.phase is SessionPhase.Waiting) set { copy(phase = SessionPhase.Ready(null)) }
    }

    /** Check now (the buyer came back from their bank app). */
    suspend fun checkNow() {
        if (snapshot.phase !is SessionPhase.Waiting) return
        val status = try {
            api.status(token)
        } catch (_: VezmoApiError) {
            return
        }
        val result = resultFromStatus(status)
        if (result == null || snapshot.phase !is SessionPhase.Waiting) return
        unwatch(currentCoroutineContext()[Job])
        if (result is CheckoutResult.Failed) {
            set { copy(phase = SessionPhase.Ready(VezmoError(VezmoError.Code.Declined, "The payment didn’t go through. Try again."))) }
            return
        }
        // Recorded now rather than when the webhook arrives (as the web checkout does).
        qrIntentId?.let { id -> runCatching { api.confirm(token, id) } }
        set { copy(phase = SessionPhase.Done(result)) }
    }

    private fun watch() {
        unwatch()
        watching = scope.launch {
            // A code lasts 10 minutes; stop watching a little after (every 2 seconds for 11 minutes).
            val self = coroutineContext[Job]
            repeat(330) {
                delay(2_000)
                checkNow()
                if (watching !== self) return@launch
            }
            unwatch(self)
            if (snapshot.phase is SessionPhase.Waiting) set { copy(phase = SessionPhase.Ready(null)) }
        }
    }

    /** Stops the watcher; [self] is the watcher itself when it stops on its own (it is not cancelled mid-step). */
    private fun unwatch(self: Job? = null) {
        val job = watching
        watching = null
        if (job != null && job !== self) job.cancel()
    }

    /** The sheet is going away. */
    fun dispose() {
        scope.cancel()
    }

    // ── paying ─────────────────────────────────────────────────────────────
    fun pay() {
        if (snapshot.phase !is SessionPhase.Ready || !canPay(snapshot)) return
        val method = snapshot.method
        // Cards and Instant ACH are the card flow's; the rest the element's.
        val viaCard = method == Method.Card || method == Method.InstantAch
        if (if (viaCard) cardFlow == null else element == null) return
        lastPay = null
        lastError = null
        recovered = null
        confirmViaCard = viaCard
        set {
            val label = when (method) {
                Method.Card -> card?.label
                Method.InstantAch -> INSTANT_ACH
                else -> option
            }
            copy(phase = SessionPhase.Paying, paidWith = label)
        }
        when (method) {
            Method.Card -> cardFlow?.confirmCard()
            Method.InstantAch -> cardFlow?.confirmBank()
            else -> element?.confirm()
        }
    }

    /** An express wallet button was tapped (Google Pay): its payment has started in the card flow. */
    fun walletStarted(wallet: String) {
        if (snapshot.phase !is SessionPhase.Ready) return
        lastPay = null
        lastError = null
        recovered = null
        confirmViaCard = true
        val name = when (wallet) {
            "google_pay" -> "Google Pay"
            "apple_pay" -> "Apple Pay"
            else -> wallet
        }
        set { copy(phase = SessionPhase.Paying, paidWith = name) }
    }

    /** The engine view that started the payment in progress answers its confirmation. */
    private fun resolve(clientSecret: String?, errorMessage: String?) {
        if (confirmViaCard) cardFlow?.resolveConfirmation(clientSecret, errorMessage) else element?.resolveConfirmation(clientSecret, errorMessage)
    }

    /** The engine made a confirmation token: Vezmo prices and confirms the payment with it. */
    suspend fun onConfirmationToken(id: String) {
        val charge = snapshot.charge
        try {
            val res = if (subscription) {
                api.subscriptionPay(token, id, charge?.localOffer)
            } else {
                api.pay(token, id, charge?.localOffer, returnUrl)
            }
            lastPay = res
            res.method?.let { m -> set { copy(paidMethod = m) } }
            resolve(res.clientSecret, if (res.clientSecret != null) null else DECLINED.message)
        } catch (e: VezmoApiError) {
            // No answer (a timeout, a dropped connection): the payment may have gone through all the same. Vezmo says.
            if (e.code == VezmoError.Code.Network) {
                paidAfterNoAnswer()?.let { landed ->
                    recovered = landed
                    resolve(null, "")
                    return
                }
            }
            val error = when (e.reason) {
                "local_price_changed" -> {
                    refreshOffer()
                    VezmoError(VezmoError.Code.Unknown, PRICE_CHANGED)
                }
                // The business moved to the new card fields since the sheet opened: the checkout again, so the sheet
                // shows them.
                "card_engine_changed" -> {
                    refreshOffer()
                    VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR)
                }
                else -> e.toVezmoError()
            }
            lastError = error
            resolve(null, error.message)
            if (e.code == VezmoError.Code.Expired || e.code == VezmoError.Code.AlreadyPaid) close(e)
        }
    }

    /** The engine finished: completed (maybe after 3D Secure), canceled, or failed. */
    suspend fun onConfirmResult(status: ConfirmStatus, message: String) {
        if (snapshot.phase is SessionPhase.Closed) return
        when (status) {
            ConfirmStatus.Canceled -> set { copy(phase = SessionPhase.Ready(null)) }
            ConfirmStatus.Failed -> {
                // The engine gave up for want of Vezmo's answer, but the payment went through; or it failed after Vezmo
                // had already taken the payment. Either way the payment is the result, never the engine's words.
                (recovered ?: lastPay?.let(::resultFromPay))?.let { paid ->
                    set { copy(phase = SessionPhase.Done(paid)) }
                    return
                }
                val error = lastError ?: when (val verdict = deviceFailure()) {
                    null -> null
                    is CheckoutResult.Failed -> verdict.error
                    else -> {
                        set { copy(phase = SessionPhase.Done(verdict)) }
                        return
                    }
                }
                // Without Vezmo's answer, the engine's own words only for a payment Vezmo handed it: a failure before any
                // (the engine not set up, a wallet that couldn't start) is never shown in its words.
                val fallback = if (lastPay == null) {
                    VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR)
                } else {
                    VezmoError(VezmoError.Code.Declined, message.ifEmpty { DECLINED.message })
                }
                set { copy(phase = SessionPhase.Ready(error ?: fallback)) }
            }
            ConfirmStatus.Completed -> {
                // A payment our server already recorded is done; one finished on the device (3D Secure, a redirect)
                // is recorded now, then read back.
                val fromPay = lastPay?.let(::resultFromPay)
                if (fromPay != null) {
                    set { copy(phase = SessionPhase.Done(fromPay)) }
                    return
                }
                if (subscription) {
                    val result = startedSubscription(intentIdOf(lastPay?.clientSecret))
                    set { copy(phase = SessionPhase.Done(result)) }
                    return
                }
                intentIdOf(lastPay?.clientSecret)?.let { id ->
                    // The webhook records it either way; the status below is the answer.
                    runCatching { api.confirm(token, id) }
                }
                val result = settledResult()
                set { copy(phase = SessionPhase.Done(result)) }
            }
        }
    }

    /**
     * A payment Vezmo handed to the device (3D Secure, a browser, a bank app) that failed or was lost there: Vezmo's
     * verdict. Paid after all; or why not, in Vezmo's words (the same on every phone, where the engine words a decline
     * differently), its confirm step recording the decline at once. Null when Vezmo has no answer.
     */
    private suspend fun deviceFailure(): CheckoutResult? {
        val id = intentIdOf(lastPay?.clientSecret)?.takeIf { lastPay?.state == "requires_action" } ?: return null
        if (!subscription) {
            // The session's state first: a step only lost (the payment still waiting on it) has no verdict to confirm.
            val status = try {
                api.status(token)
            } catch (_: VezmoApiError) {
                return null
            }
            resultFromStatus(status)?.let { if (it !is CheckoutResult.Failed) return it }
            if (status.state != "failed") return null
        }
        return try {
            if (subscription) {
                api.subscriptionConfirm(token, id)
            } else {
                api.confirm(token, id)
                null
            }
        } catch (e: VezmoApiError) {
            if (e.code == VezmoError.Code.Declined) CheckoutResult.Failed(e.toVezmoError()) else null
        }
    }

    /** The buyer's currency offer no longer holds: fetch the new one; the buyer sees the new amount before paying again. */
    private fun refreshOffer() = post { runCatching { fetchConfig() }.getOrNull()?.let { apply(it, snapshot.payLocal) } }

    private suspend fun fetchConfig(): CheckoutConfig = if (subscription) api.subscription(token) else api.checkout(token)

    /** A subscription started on the device (after 3D Secure): Vezmo records it and says how it stands. */
    private suspend fun startedSubscription(intentId: String?): CheckoutResult {
        if (intentId != null) {
            try {
                return api.subscriptionConfirm(token, intentId)
            } catch (_: VezmoApiError) {
                // Recorded from the processor's notice instead; the merchant's webhook tells them.
            }
        }
        val ref = snapshot.config?.subscription?.ref ?: ""
        return CheckoutResult.Processing(null, SubscriptionResult(ref, SubscriptionResult.Status.Incomplete))
    }

    /**
     * /pay got no answer: whether the payment went through anyway, from the session's status (a subscription: whether
     * it is set up). A few tries while the connection comes back; null when Vezmo says it didn't, or can't be reached
     * (the buyer sees the network error and can pay again: Vezmo never charges a session twice).
     */
    private suspend fun paidAfterNoAnswer(): CheckoutResult? {
        repeat(3) { attempt ->
            if (attempt > 0) delay(1_500)
            try {
                if (subscription) {
                    val view = api.subscription(token)
                    // The new card fields: a payment under way (Vezmo says so) has started; the webhook says how it ends.
                    if (snapshot.config?.vault == true && view.paymentPending) {
                        val ref = snapshot.config?.subscription?.ref ?: ""
                        return CheckoutResult.Processing(null, SubscriptionResult(ref, SubscriptionResult.Status.Incomplete))
                    }
                    return null // still open: not started
                }
                return resultFromStatus(api.status(token))?.takeIf { it.isPaid }
            } catch (e: VezmoApiError) {
                when {
                    e.code == VezmoError.Code.Network -> Unit // try again
                    subscription && e.code == VezmoError.Code.AlreadyPaid -> {
                        // Started; the webhook says how (trialing or active).
                        val ref = snapshot.config?.subscription?.ref ?: ""
                        return CheckoutResult.Processing(null, SubscriptionResult(ref, SubscriptionResult.Status.Incomplete))
                    }
                    else -> return null
                }
            }
        }
        return null
    }

    /** The session's state, polled briefly while the server catches up with a payment just made. */
    private suspend fun settledResult(): CheckoutResult {
        repeat(5) {
            try {
                resultFromStatus(api.status(token))?.let { return it }
            } catch (_: VezmoApiError) {
                // retry
            }
            delay(1_500)
        }
        // Paid on the device and not yet visible: the webhook will tell the merchant's server.
        return CheckoutResult.Processing(snapshot.config?.paymentId ?: "")
    }

    // ── the new card fields ────────────────────────────────────────────────
    /**
     * A press of Pay that Vezmo hasn't decided yet: its id, its card encrypted once and who pays. It is sent again
     * exactly as it was (Vezmo knows a press by them) before any other, until Vezmo decides it. Never the card in the
     * clear.
     */
    private class VaultPress(val id: String, val card: VaultCard, val billing: VaultBilling, val last4: String, val brand: String?)

    /** The press is decided: the next one is a new payment. */
    private fun vaultDecided() {
        vaultPress = null
    }

    /**
     * Pay with the new card fields: the card encrypted on the phone, Vezmo prices and pays it, the bank's step(s) in our
     * web view with Vezmo asked after each, at most three. A press Vezmo never answered goes first, as it was: only a
     * decided failure frees the card just typed.
     */
    suspend fun payVault(entry: VaultEntry) {
        val config = snapshot.config
        if (snapshot.phase !is SessionPhase.Ready || config == null || !config.vault) return
        val ids = config.cardFields ?: return
        set { copy(phase = SessionPhase.Paying) }
        var answer: VaultAnswer? = null
        vaultPress?.let { held ->
            showPaying(held)
            try {
                answer = send(held)
                entry.wipe()
            } catch (e: VezmoApiError) {
                if (!freesPress(e)) {
                    entry.wipe()
                    return vaultRefused(e)
                }
                vaultDecided()
            }
        }
        if (answer == null) {
            val press = newPress(entry, ids) ?: return vaultReady(VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR))
            vaultPress = press
            showPaying(press)
            answer = try {
                send(press)
            } catch (e: VezmoApiError) {
                return vaultRefused(e)
            }
        }
        var current = answer ?: return
        var steps = 0
        while (current.state == "requires_action") {
            val rp = current.routedPaymentId ?: break
            val step = current.nextAction ?: break
            // The payment stays open at Vezmo: the next press picks it up again (the same press).
            if (steps >= MAX_BANK_STEPS) return vaultReady(VezmoError(VezmoError.Code.Declined, BANK_STEP_AGAIN))
            steps++
            // ponytail: the vault's own 3D Secure has no native SDK and no page of ours to open yet; Vezmo never hands an
            // app one (api#3504). Add a web page for `authenticate` if that ever changes.
            val url = step.url
            if (step.type != "bank_step" || url.isNullOrEmpty()) return vaultReady(VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR))
            when (val raced = bankStepRace(url, steps > 1, rp, step)) {
                is Raced.Answer -> current = raced.answer
                is Raced.Refusal -> return vaultRefused(raced.error)
                is Raced.Outcome -> {
                    current = try {
                        retryingInProgress { confirmVaultAnswer(rp) }
                    } catch (e: VezmoApiError) {
                        // Not about the card (the network, our server): the payment may be taken; Vezmo finishes it.
                        if (!definite(e)) return vaultSettled()
                        return vaultRefused(e)
                    }
                    if (raced.outcome == BankStepOutcome.Closed && current.state == "requires_action") {
                        return vaultReady(VezmoError(VezmoError.Code.Unknown, BANK_STEP_CLOSED))
                    }
                }
            }
        }
        vaultFinish(current)
    }

    /** The card from the form, encrypted, as a new press. The plaintext is dropped right after, whatever happens. */
    private suspend fun newPress(entry: VaultEntry, ids: CardFieldIds): VaultPress? =
        try {
            // The dev API's fake card fields: the dev stand-in (refused off a dev host), never the vault's SDK.
            val vault: CardEncrypter = if (ids.teamId == DevStandIn.TEAM_ID) DevStandIn(apiHost) else encrypter
            VaultPress(
                UUID.randomUUID().toString(),
                VaultCard(vault.encrypt(entry.number, ids), vault.encrypt(entry.cvc, ids), entry.expMonth, entry.expYear),
                entry.billing,
                entry.last4,
                entry.brand.mark?.name?.lowercase(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            entry.wipe()
        }

    private fun showPaying(press: VaultPress) =
        set { copy(paidWith = "•••• ${press.last4}", paidMethod = PaidMethod("card", press.brand, press.last4, null)) }

    /**
     * …/pay with this press. A 409 naming this card's payment already open (its bank step left earlier) carries on with
     * that payment through …/confirm.
     */
    private suspend fun send(press: VaultPress): VaultAnswer =
        try {
            retryingInProgress(adoptNamed = true) { api.payVault(token, press.card, press.billing, press.id, subscription) }
        } catch (e: VezmoApiError) {
            val open = e.routedPaymentId?.takeIf { e.reason == "payment_in_progress" } ?: throw e
            retryingInProgress { confirmVaultAnswer(open) }
        }

    private sealed interface Raced {
        data class Outcome(val outcome: BankStepOutcome) : Raced

        data class Answer(val answer: VaultAnswer) : Raced

        data class Refusal(val error: VezmoApiError) : Raced
    }

    /**
     * The bank's page and Vezmo, raced: while the page is open Vezmo is asked on a gentle backoff, so a bank page that
     * never sends the buyer back still ends. Whichever decides first wins; the page closes either way.
     */
    private suspend fun bankStepRace(url: String, again: Boolean, rp: String, step: NextAction): Raced = coroutineScope {
        val page = async { Raced.Outcome(bankStep.openBankStep(url, again)) }
        val ask = async { askWhileOpen(rp, step) }
        val first: Raced = select {
            page.onAwait { it }
            // Nothing decided while it was open: the page's end decides.
            ask.onAwait { it ?: page.await() }
        }
        ask.cancel()
        bankStep.closeBankStep()
        first
    }

    /** Vezmo asked while the bank's page is open; null: nothing decided (the page's end decides). */
    private suspend fun askWhileOpen(rp: String, step: NextAction): Raced? {
        var waited = 0L
        var i = 0
        while (waited < askForMs) {
            val gap = askGapsMs.getOrElse(i++) { askCapMs }
            delay(gap)
            waited += maxOf(gap, 1L)
            try {
                val a = confirmVaultAnswer(rp)
                val still = a.state == "processing" || (a.state == "requires_action" && sameStep(a.nextAction, step))
                if (!still) return Raced.Answer(a)
            } catch (e: VezmoApiError) {
                if (definite(e)) return Raced.Refusal(e)
                if (!askAgain(e)) return null
            }
        }
        return null
    }

    /** …/confirm; `already_paid` there is this checkout paid (by this payment). */
    private suspend fun confirmVaultAnswer(rp: String): VaultAnswer =
        try {
            api.confirmVault(token, rp, subscription)
        } catch (e: VezmoApiError) {
            when (e.reason) {
                "already_paid" -> VaultAnswer("succeeded", rp)
                // The business moved meanwhile: this payment is still Vezmo's to finish, never a reason to pay again.
                "card_engine_changed" -> VaultAnswer("processing", rp)
                else -> throw e
            }
        }

    /**
     * A call asked again a few times (a second apart) while Vezmo holds the payment for a moment. [adoptNamed] (…/pay):
     * a 409 naming an open payment is answered by that payment instead (the caller follows it).
     */
    private suspend fun <T> retryingInProgress(adoptNamed: Boolean = false, call: suspend () -> T): T {
        var tries = 0
        while (true) {
            try {
                return call()
            } catch (e: VezmoApiError) {
                if (e.reason != "payment_in_progress" || (adoptNamed && e.routedPaymentId != null) || tries >= 4) throw e
                tries++
                delay(retryGapMs)
            }
        }
    }

    /** The payment is decided (or still being decided): the result. */
    private suspend fun vaultFinish(answer: VaultAnswer) {
        when (answer.state) {
            "succeeded" -> {
                vaultDecided()
                val config = snapshot.config
                val result = if (subscription) {
                    val ref = answer.subscriptionRef ?: config?.subscription?.ref ?: ""
                    CheckoutResult.Succeeded(answer.paymentId, answer.transactionId, subscriptionOf(ref, answer.subscriptionStatus ?: "active"))
                } else {
                    CheckoutResult.Succeeded(answer.paymentId ?: config?.paymentId, answer.transactionId)
                }
                set { copy(phase = SessionPhase.Done(result)) }
            }
            "processing" -> {
                vaultDecided()
                vaultSettled()
            }
            // Not decided (an answer it couldn't read): the next press asks about the same payment.
            else -> vaultReady(VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR))
        }
    }

    /** Paid, money on its way, or not known yet: the session's state for a moment, else processing (the webhook says). */
    private suspend fun vaultSettled() {
        if (subscription) {
            val ref = snapshot.config?.subscription?.ref ?: ""
            return set { copy(phase = SessionPhase.Done(CheckoutResult.Processing(null, SubscriptionResult(ref, SubscriptionResult.Status.Incomplete)))) }
        }
        val result = settledResult()
        // A decline seen here was decided after Pay: the buyer may try again, with a new payment.
        if (result is CheckoutResult.Failed) {
            vaultDecided()
            return vaultReady(result.error)
        }
        set { copy(phase = SessionPhase.Done(result)) }
    }

    /** Vezmo refused the press (or never answered it): the sheet says why, in Vezmo's words. */
    private suspend fun vaultRefused(e: VezmoApiError) {
        when (e.reason) {
            "already_paid" -> {
                vaultDecided()
                return close(e)
            }
            "card_engine_changed" -> {
                // The business's card form changed since the sheet opened: the new one, then the buyer pays again.
                vaultDecided()
                runCatching { fetchConfig() }.getOrNull()?.let { apply(it, false) }
                return vaultReady(VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR))
            }
            // Still being decided: the same press may be sent again (kept id).
            "payment_in_progress" -> return vaultReady(e.toVezmoError())
        }
        if (e.code == VezmoError.Code.Expired) return close(e)
        // No answer to trust: the payment may have gone through. Vezmo says; else the same press may be sent again.
        if (outcomeUnknown(e)) {
            paidAfterNoAnswer()?.let { paid ->
                vaultDecided()
                return set { copy(phase = SessionPhase.Done(paid)) }
            }
            return vaultReady(if (e.code == VezmoError.Code.Network) e.toVezmoError() else VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR))
        }
        vaultDecided()
        // `card_changed` and other refusals: start Pay again.
        vaultReady(if (e.reason == "card_changed") VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR) else e.toVezmoError())
    }

    private fun vaultReady(error: VezmoError) = set { copy(phase = SessionPhase.Ready(error), paidMethod = null) }

    // ── closing ────────────────────────────────────────────────────────────
    /**
     * The buyer closed the sheet. A UPI or Pix payment started here may still go through in their bank app, so Vezmo is
     * asked first. Paid: the sheet shows the receipt and stays open (null). Still waiting on the bank app: `Processing`
     * (the webhook says how it ends). Otherwise `Canceled`.
     */
    suspend fun closeRequested(): CheckoutResult? {
        val phase = snapshot.phase
        // A card press Vezmo hasn't decided may still go through: Processing (the webhook says how it ends), never
        // Canceled.
        if (vaultPress != null && phase is SessionPhase.Ready) {
            return if (subscription) {
                CheckoutResult.Processing(null, SubscriptionResult(snapshot.config?.subscription?.ref ?: "", SubscriptionResult.Status.Incomplete))
            } else {
                CheckoutResult.Processing(snapshot.config?.paymentId)
            }
        }
        if (qrIntentId == null || (phase !is SessionPhase.Ready && phase !is SessionPhase.Waiting)) return CheckoutResult.Canceled
        // A second tap while Vezmo is asked waits for the first.
        if (closing) return null
        closing = true
        try {
            val waiting = phase is SessionPhase.Waiting
            unwatch()
            // The buyer is waiting for the sheet to close: a few seconds at most. The request runs on its own (a blocking
            // read can't be cut short), and an answer after that is left to the webhook.
            val status = withTimeoutOrNull(5_000) {
                scope.async { runCatching { api.status(token) }.getOrNull() }.await()
            }
            val result = status?.let(::resultFromStatus)
            if (result != null) {
                if (!result.isPaid) return CheckoutResult.Canceled
                qrIntentId?.let { id -> runCatching { api.confirm(token, id) } }
                set { copy(phase = SessionPhase.Done(result)) }
                return null
            }
            // No verdict yet: the buyer can still pay in their bank app (or Vezmo couldn't be reached).
            return if (waiting) CheckoutResult.Processing(snapshot.config?.paymentId) else CheckoutResult.Canceled
        } finally {
            closing = false
        }
    }

    private fun close(e: Exception) {
        val err = (e as? VezmoApiError)?.toVezmoError() ?: VezmoError(VezmoError.Code.Network, "Check your connection and try again.")
        val error = if (err.code == VezmoError.Code.Expired) EXPIRED else err
        set { copy(phase = SessionPhase.Closed(CheckoutResult.Failed(error))) }
    }

    companion object {
        /**
         * The Pay button can be pressed: a typed card on the Card row, a linked bank on the Instant ACH row, or a method
         * chosen in the element.
         */
        fun canPay(s: SessionSnapshot): Boolean =
            when (s.method) {
                Method.Card -> s.card != null
                Method.InstantAch -> s.bank != null
                Method.Element -> s.canPay
                else -> false
            }
    }
}

internal enum class ConfirmStatus { Completed, Canceled, Failed }

/** The new card fields' bank step (the web checkout's words). */
internal const val BANK_STEP_CLOSED = "You closed your bank’s page. Nothing was charged."
internal const val BANK_STEP_AGAIN = "Your bank asked to verify this payment again. Nothing was charged; please try again."

/** At most three bank steps for one payment (as the web checkout). */
internal const val MAX_BANK_STEPS = 3

/** The same step the page shows (the bank's page may be signed anew on every read: compared without its query). */
internal fun sameStep(a: NextAction?, b: NextAction?): Boolean {
    if (a == null || b == null || a.type != b.type) return false
    if (a.type == "authenticate") return a.authenticationSessionId == b.authenticationSessionId
    fun page(u: String?) = u?.substringBefore('#')?.substringBefore('?')
    return page(a.url) == page(b.url)
}

/**
 * Vezmo answered about this payment for good: a decline (400), a request it can't take (422), a conflict that won't
 * change (409), never a payment still in progress or already paid.
 */
internal fun definite(e: VezmoApiError): Boolean {
    val status = e.httpStatus ?: return false
    return status == 400 || status == 422 || (status == 409 && e.reason != "payment_in_progress" && e.reason != "already_paid")
}

/** Vezmo busy for a moment (the network, a time-out, a limit, a server error, a step under way): ask again later. */
internal fun askAgain(e: VezmoApiError): Boolean {
    val status = e.httpStatus ?: return true
    return status == 408 || status == 429 || status >= 500 || e.reason == "payment_in_progress"
}

/** Vezmo refused the held press for good (a decline, a request it can't take): the card just typed may go instead. */
internal fun freesPress(e: VezmoApiError) = definite(e) && e.reason != "card_engine_changed"

/**
 * …/pay got no answer to trust (none, a time-out, a server error, an answer it couldn't read): the payment may have
 * been taken. `not_started` is Vezmo saying it wasn't.
 */
internal fun outcomeUnknown(e: VezmoApiError): Boolean {
    if (e.reason == "not_started") return false
    val status = e.httpStatus ?: return true
    return status == 408 || status >= 500 || status in 200..299
}
