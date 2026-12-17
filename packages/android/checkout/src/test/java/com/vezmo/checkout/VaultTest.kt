package com.vezmo.checkout

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.util.Calendar
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A vault app's ids (the vault's own SDK encrypts for them; here FakeEncrypter). The dev API's fake ones: FAKE_IDS. */
private val IDS = CardFieldIds("team_sandbox", "app_sandbox_test")
private val FAKE_IDS = CardFieldIds("team_fake", "app_fake_test")
private val NOW: Calendar = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 16) }

private fun vaultConfig(
    name: String? = "Avery Example",
    email: String? = "avery@example.com",
    address: CustomerAddress? = CustomerAddress("10001", "US"),
) = config(enabledMethods = setOf("card"), localOffer = null).copy(
    publishableKey = "",
    cardEngine = "vault",
    cardFields = IDS,
    customerName = name,
    customerEmail = email,
    customerAddress = address,
)

/** A fresh card for each press (the session drops the number and security code once encrypted). */
private fun entry(number: String = "4242424242424242") = VaultEntry(number, 12, 2030, "123", VaultBilling())

private fun bankStep(url: String = "https://bank.example/3ds?sig=1") =
    VaultAnswer("requires_action", "rp_1", nextAction = NextAction("bank_step", url))

private val PAID = VaultAnswer("succeeded", "rp_1", "pay_1", "VT1")

/** The API, faked for the new card fields: each answer can be queued, every call is recorded. */
private class VaultApi(var config: CheckoutConfig = vaultConfig()) : CheckoutApi {
    class Pay(val card: VaultCard, val billing: VaultBilling, val clientRequestId: String, val subscription: Boolean)

    val pays = mutableListOf<Pay>()
    val confirms = mutableListOf<String>()
    var checkouts = 0
    val payAnswers = ArrayDeque<() -> VaultAnswer>()
    var payAnswer: () -> VaultAnswer = { PAID }
    val confirmAnswers = ArrayDeque<() -> VaultAnswer>()
    var confirmAnswer: () -> VaultAnswer = { PAID }
    var status = SessionStatus("succeeded", "pay_1", "VT1")
    val statuses = ArrayDeque<SessionStatus>()
    var subscriptionView: CheckoutConfig? = null
    var payError: VezmoApiError? = null

    override suspend fun checkout(token: String, currency: String?): CheckoutConfig {
        checkouts++
        return config
    }

    override suspend fun payVault(token: String, card: VaultCard, billing: VaultBilling, clientRequestId: String, subscription: Boolean): VaultAnswer {
        pays += Pay(card, billing, clientRequestId, subscription)
        return (payAnswers.removeFirstOrNull() ?: payAnswer)()
    }

    override suspend fun confirmVault(token: String, routedPaymentId: String, subscription: Boolean): VaultAnswer {
        confirms += routedPaymentId
        return (confirmAnswers.removeFirstOrNull() ?: confirmAnswer)()
    }

    override suspend fun status(token: String) = statuses.removeFirstOrNull() ?: status

    override suspend fun subscription(token: String, currency: String?) = subscriptionView ?: error("not a subscription")

    override suspend fun pay(token: String, confirmationToken: String, localOffer: String?, returnUrl: String?): PayResponse =
        throw payError ?: IllegalStateException("today's card form")

    override suspend fun intent(token: String, localOffer: String?): SessionIntent = error("today's card form")

    override suspend fun startQr(method: QrMethod, start: QrStart): QrPayment = error("today's card form")

    override fun checkoutPageUrl(token: String) = ""

    override suspend fun confirm(token: String, paymentIntentId: String) = error("today's card form")

    override suspend fun subscriptionPay(token: String, confirmationToken: String, localOffer: String?): PayResponse = error("today's card form")

    override suspend fun subscriptionConfirm(token: String, intentId: String): CheckoutResult = error("today's card form")
}

/** Encrypts as the card vault would: a ciphertext stand-in that never carries the value (as the dev fakes' `ev:test:`). */
private class FakeEncrypter : CardEncrypter {
    var calls = 0
    var fail = false

    override suspend fun encrypt(value: String, ids: CardFieldIds): String {
        if (fail) throw NotEncrypted()
        calls++
        return "ev:test:$calls"
    }
}

/** The bank's page: answers [outcomes] one per step, or ([waits]) stays open until the sheet closes it. */
private class FakeBankStep : BankStepPort {
    val outcomes = ArrayDeque<BankStepOutcome>()
    var waits = false
    val opened = mutableListOf<Pair<String, Boolean>>()
    var closes = 0
    private var open: CompletableDeferred<BankStepOutcome>? = null

    override suspend fun openBankStep(url: String, again: Boolean): BankStepOutcome {
        opened += url to again
        if (waits) return CompletableDeferred<BankStepOutcome>().also { open = it }.await()
        return outcomes.removeFirstOrNull() ?: BankStepOutcome.Done
    }

    override fun closeBankStep() {
        closes++
        open?.complete(BankStepOutcome.Closed)
        open = null
    }
}

class CardCheckTest {
    @Test
    fun `checks the card as the web checkout does`() {
        assertTrue(CardCheck.luhn("4242424242424242"))
        assertFalse(CardCheck.luhn("4242424242424241"))
        assertEquals("4242 4242 4242 4242", CardCheck.formatNumber("4242424242424242"))
        assertEquals("3782 822463 10005", CardCheck.formatNumber("3782 8224 6310 0051 9"))
        assertEquals("12 / 30", CardCheck.formatExpiry("1230"))
        assertEquals("04", CardCheck.formatExpiry("4"))
        assertEquals(CardBrand.Mastercard, CardBrand.of("5555555555554444"))
        assertEquals(CardBrand.Discover, CardBrand.of("6011111111111117"))

        fun problem(n: String, e: String = "12 / 30", c: String = "123") = CardCheck.problem(n, e, c, NOW)
        assertNull(problem("4242 4242 4242 4242"))
        assertEquals(CardCheck.NUMBER_INCOMPLETE, problem("4242 4242"))
        assertEquals(CardCheck.NUMBER_INVALID, problem("4242 4242 4242 4241"))
        assertEquals(CardCheck.EXPIRY_INCOMPLETE, problem("4242424242424242", "12 / "))
        assertEquals(CardCheck.EXPIRY_PAST, problem("4242424242424242", "11 / 26"))
        assertNull(problem("4242424242424242", "12 / 26"))
        assertEquals(CardCheck.CVC_INCOMPLETE, problem("4242424242424242", "12 / 30", "12"))
        assertEquals(CardCheck.CVC_INCOMPLETE, problem("378282246310005", "12 / 30", "123"))
        assertNull(problem("378282246310005", "12 / 30", "1234"))
    }

    @Test
    fun `the card never prints itself`() {
        assertEquals("VaultEntry(•••• 4242)", entry().toString())
    }

    @Test
    fun `the bank step ends on Vezmo's return page`() {
        assertTrue(isBankStepReturn("https://user.dev.vezmo.com/pay/return?s=t&rp=rp_1"))
        assertTrue(isBankStepReturn("https://user.vezmo.com/pay/return/"))
        assertFalse(isBankStepReturn("http://user.vezmo.com/pay/return"))
        assertFalse(isBankStepReturn("https://bank.example/3ds"))
        assertFalse(isBankStepReturn("acme://pay/return"))
        assertFalse(isBankStepReturn(null))
    }
}

class VaultFormTest {
    @Test
    fun `asks only what the session lacks`() {
        val full = VaultFormState(vaultConfig())
        assertFalse(full.askName || full.askEmail || full.askAddress)
        full.number("4242424242424242")
        assertEquals("4242 4242 4242 4242", full.number)
        full.expiry("1230")
        full.cvc("123")
        val e = full.submit(NOW)!!
        assertEquals("4242424242424242", e.number)
        assertEquals(12, e.expMonth)
        assertEquals(2030, e.expYear)
        // The session's own, sent as they are (a subscription's pay has no fallback).
        assertEquals(VaultBilling("Avery Example", "avery@example.com", "10001", "US"), e.billing)

        val bare = VaultFormState(vaultConfig(name = null, email = " ", address = null), region = "GB")
        assertTrue(bare.askName && bare.askEmail && bare.askAddress)
        assertEquals("GB", bare.country)
        bare.number("4242424242424242")
        bare.expiry("1230")
        bare.cvc("123")
        assertNull(bare.submit(NOW))
        assertEquals("Enter your name.", bare.problem(NOW))
        bare.name("Avery Example")
        bare.email("avery@example.com")
        assertEquals("Enter the card, the name on it, your country and postal code.", bare.problem(NOW))
        bare.postalCode("SW1A 1AA")
        assertEquals(VaultBilling("Avery Example", "avery@example.com", "SW1A 1AA", "GB"), bare.submit(NOW)?.billing)
    }

    @Test
    fun `a subscription always asks the country and postal code`() {
        val plan = SubscriptionPlan("SUB-1", "payment", "Pro", 9.99, "USD", "MONTH", 1, null, null, "You agree.")
        val form = VaultFormState(vaultConfig().copy(subscription = plan))
        assertTrue(form.askAddress)
        assertEquals("US", form.country)
        assertEquals("10001", form.postalCode)
    }

    /** Types [keys] one at a time where the cursor is, as a keyboard does, through the form's formatting. */
    private fun typed(keys: String, format: (String) -> String): String {
        var value = ""
        var field = TextFieldValue("")
        for (key in keys) {
            val shown = cardFieldShown(field, value)
            val at = shown.selection.end
            field = TextFieldValue(shown.text.substring(0, at) + key + shown.text.substring(at), TextRange(at + 1))
            value = format(field.text)
        }
        return cardFieldShown(field, value).text
    }

    @Test
    fun `typed digits stay in order while the field formats them`() {
        val form = VaultFormState(vaultConfig())
        assertEquals("4242 4242 4242 4242", typed("4242424242424242") { form.number(it); form.number })
        assertEquals("4000 0027 6000 3184", typed("4000002760003184") { form.number(it); form.number })
        assertEquals("3782 822463 10005", typed("378282246310005") { form.number(it); form.number })
        assertEquals("12 / 30", typed("1230") { form.expiry(it); form.expiry })
    }

    @Test
    fun `an email is checked as Vezmo checks it`() {
        val form = VaultFormState(vaultConfig(email = null))
        form.number("4242424242424242")
        form.expiry("1230")
        form.cvc("123")
        for (bad in listOf("a@b", "avery@", "avery example@example.com", "avery@example")) {
            form.email(bad)
            assertEquals(bad, "Enter your email to pay.", form.problem(NOW))
        }
        form.email("avery.o'neil+shop@mail.example.com")
        assertNull(form.problem(NOW))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class VaultSetup(scope: TestScope, subscription: Boolean = false, apiHost: String? = null) {
    val api = VaultApi()
    val encrypter = FakeEncrypter()
    val bank = FakeBankStep()
    val session = CheckoutSession(
        api,
        "tok",
        null,
        UnconfinedTestDispatcher(scope.testScheduler),
        subscription = subscription,
        encrypter = encrypter,
        bankStep = bank,
        apiHost = apiHost,
    ).also { it.retryGapMs = 0 }
    val snap get() = session.state.value
}

class VaultSessionTest {
    private fun test(
        subscription: Boolean = false,
        apiHost: String? = null,
        prepare: VaultSetup.() -> Unit = {},
        block: suspend TestScope.(VaultSetup) -> Unit,
    ) = runTest {
        val t = VaultSetup(this, subscription, apiHost).apply(prepare)
        t.session.load()
        try {
            block(t)
        } finally {
            t.session.dispose()
        }
    }

    @Test
    fun `pays the encrypted card only and shows the receipt`() = test { t ->
        t.session.payVault(entry())
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
        val sent = t.api.pays.single()
        assertEquals(VaultCard("ev:test:1", "ev:test:2", 12, 2030), sent.card)
        assertEquals(VaultBilling(), sent.billing)
        assertFalse(sent.subscription)
        UUID.fromString(sent.clientRequestId)
        // No raw card number or security code anywhere in what was sent.
        val body = sent.card.toString() + sent.billing.toString()
        assertFalse(body.contains("4242424242424242") || body.contains("cvc=123"))
        assertEquals("4242", t.snap.paidMethod?.last4)
        assertEquals(Mark.Visa, Mark.forBrand(t.snap.paidMethod?.brand))
    }

    @Test
    fun `the same press id goes again only after an answer that never came`() = test { t ->
        t.api.status = SessionStatus("open", "pay_1", null)
        t.api.payAnswers += { throw VezmoApiError(VezmoError.Code.Network, "Check your connection and try again.", null) }
        t.api.payAnswers += { throw VezmoApiError(VezmoError.Code.Declined, "Your card was declined.", 400, "card_declined") }
        val first = entry()
        t.session.payVault(first)
        assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Network, "Check your connection and try again.")), t.snap.phase)
        // The plaintext is dropped once encrypted; only the ciphertext is kept for the retry.
        assertEquals("", first.number)
        assertEquals("", first.cvc)
        // Pay again: the held press first, exactly as it was. Declined for good: the card just typed goes, as a new press.
        t.session.payVault(entry())
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
        val ids = t.api.pays.map { it.clientRequestId }
        assertEquals(3, ids.size)
        assertEquals(ids[0], ids[1])
        assertNotEquals(ids[1], ids[2])
        assertEquals(t.api.pays[0].card, t.api.pays[1].card)
        assertNotEquals(t.api.pays[1].card, t.api.pays[2].card)
        assertEquals(4, t.encrypter.calls)
    }

    @Test
    fun `this card's payment already open is picked up through confirm`() = test { t ->
        t.api.payAnswer = {
            throw VezmoApiError(VezmoError.Code.Unknown, "Another payment for this is starting. Try again in a moment.", 409, "payment_in_progress", "rp_open")
        }
        t.api.confirmAnswers += { bankStep() }
        t.session.payVault(entry())
        // Never asked again as "in progress": the open payment is the answer.
        assertEquals(1, t.api.pays.size)
        assertEquals("rp_open", t.api.confirms.first())
        assertEquals(1, t.bank.opened.size)
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
    }

    @Test
    fun `a decline seen only on the session makes the next press a new payment`() = test { t ->
        t.api.payAnswers += { VaultAnswer("processing", "rp_1") }
        t.api.statuses += SessionStatus("failed", "pay_1", null)
        t.session.payVault(entry())
        assertTrue(t.snap.phase is SessionPhase.Ready)
        t.session.payVault(entry())
        assertNotEquals(t.api.pays[0].clientRequestId, t.api.pays[1].clientRequestId)
    }

    @Test
    fun `today's card form reloads when the business moved meanwhile`() = test(prepare = { api.config = config(enabledMethods = setOf("card", "klarna"), localOffer = null) }) { t ->
        val resolved = mutableListOf<Pair<String?, String?>>()
        t.session.attachElement(object : ElementPort {
            override fun confirm() = Unit

            override fun resolveConfirmation(clientSecret: String?, errorMessage: String?) {
                resolved += clientSecret to errorMessage
            }

            override fun clearSelection() = Unit
        })
        t.api.config = vaultConfig()
        t.api.payError = VezmoApiError(VezmoError.Code.Unknown, "Reload this page and try again.", 409, "card_engine_changed")
        t.session.setOption("Klarna")
        t.session.pay()
        t.session.onConfirmationToken("ctoken_1")
        assertEquals(listOf(null to DEFAULT_ERROR), resolved)
        assertEquals(true, t.snap.config?.vault)
        assertFalse(t.snap.phase is SessionPhase.Closed)
    }

    @Test
    fun `another card after an unanswered press replays that press first`() = test { t ->
        t.api.status = SessionStatus("open", "pay_1", null)
        t.api.payAnswers += { throw VezmoApiError(VezmoError.Code.Network, "Check your connection and try again.", null) }
        t.session.payVault(entry())
        // The buyer types another card: the first press is still Vezmo's to decide, so it goes again (and is paid).
        val other = entry("5555555555554444")
        t.session.payVault(other)
        assertEquals(2, t.api.pays.size)
        assertEquals(t.api.pays[0].clientRequestId, t.api.pays[1].clientRequestId)
        assertEquals(t.api.pays[0].card, t.api.pays[1].card)
        assertEquals(2, t.encrypter.calls)
        assertEquals("", other.number)
        assertEquals(Mark.Visa, Mark.forBrand(t.snap.paidMethod?.brand))
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
    }

    @Test
    fun `closing with an unanswered press is processing, never canceled`() = test { t ->
        t.api.status = SessionStatus("open", "pay_1", null)
        t.api.payAnswer = { throw VezmoApiError(VezmoError.Code.Unknown, "Something went wrong. Please try again.", 503) }
        t.session.payVault(entry())
        assertTrue(t.snap.phase is SessionPhase.Ready)
        assertEquals(CheckoutResult.Processing("pay_1"), t.session.closeRequested())
    }

    @Test
    fun `confirm saying the card form changed is still this payment`() = test(prepare = { session.askGapsMs = listOf(60_000_000L) }) { t ->
        t.api.payAnswer = { bankStep() }
        t.api.confirmAnswer = { throw VezmoApiError(VezmoError.Code.Unknown, "Reload this page and try again.", 409, "card_engine_changed") }
        t.session.payVault(entry())
        // Read from the session (still Vezmo's to finish), never the old card form loaded again.
        assertEquals(1, t.api.checkouts)
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
    }

    @Test
    fun `confirm naming the payment in progress is asked again`() = test(prepare = { session.askGapsMs = listOf(60_000_000L) }) { t ->
        t.api.payAnswer = { bankStep() }
        t.api.confirmAnswers += { throw VezmoApiError(VezmoError.Code.Unknown, "Busy.", 409, "payment_in_progress", "rp_1") }
        t.api.confirmAnswers += { throw VezmoApiError(VezmoError.Code.Declined, "Your card was declined.", 400, "card_declined") }
        t.session.payVault(entry())
        assertEquals(2, t.api.confirms.size)
        assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Declined, "Your card was declined.")), t.snap.phase)
    }

    @Test
    fun `an answer that never came but paid is the receipt`() = test { t ->
        t.api.payAnswer = { throw VezmoApiError(VezmoError.Code.Unknown, "Something went wrong. Please try again.", 502) }
        t.session.payVault(entry())
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
    }

    @Test
    fun `only already_paid is paid`() = test { t ->
        t.api.payAnswer = { throw VezmoApiError(VezmoError.Code.Unknown, "This payment is already being processed. Please wait a moment.", 409, "payment_in_progress") }
        t.session.payVault(entry())
        // Asked again a few times, then said as it is; never "already paid".
        assertEquals(5, t.api.pays.size)
        assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Unknown, "This payment is already being processed. Please wait a moment.")), t.snap.phase)

        t.api.payAnswer = { throw VezmoApiError(VezmoError.Code.AlreadyPaid, "This payment has already been made.", 409, "already_paid") }
        t.session.payVault(entry())
        assertEquals(SessionPhase.Closed(CheckoutResult.Failed(VezmoError(VezmoError.Code.AlreadyPaid, "This payment has already been made."))), t.snap.phase)
    }

    @Test
    fun `a checkout whose card form changed is loaded again`() = test { t ->
        t.api.config = config(enabledMethods = setOf("card"), localOffer = null)
        t.api.payAnswer = { throw VezmoApiError(VezmoError.Code.Unknown, "Reload this page and try again.", 409, "card_engine_changed") }
        t.session.payVault(entry())
        assertEquals(2, t.api.checkouts)
        assertEquals(false, t.snap.config?.vault)
        assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR)), t.snap.phase)
    }

    @Test
    fun `the bank's page then Vezmo asked`() = test(prepare = { session.askGapsMs = listOf(60_000_000L) }) { t ->
        t.api.payAnswer = { bankStep() }
        t.session.payVault(entry())
        assertEquals(listOf("https://bank.example/3ds?sig=1" to false), t.bank.opened)
        assertEquals(listOf("rp_1"), t.api.confirms)
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
    }

    @Test
    fun `at most three bank steps`() = test(prepare = { session.askGapsMs = listOf(60_000_000L) }) { t ->
        t.api.payAnswer = { bankStep("https://bank.example/1") }
        t.api.confirmAnswers += { bankStep("https://bank.example/2") }
        t.api.confirmAnswers += { bankStep("https://bank.example/3") }
        t.api.confirmAnswer = { bankStep("https://bank.example/4") }
        t.session.payVault(entry())
        assertEquals(listOf(false, true, true), t.bank.opened.map { it.second })
        assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Declined, BANK_STEP_AGAIN)), t.snap.phase)
    }

    @Test
    fun `closing the bank's page while it waits charges nothing`() = test(prepare = { session.askGapsMs = listOf(60_000_000L) }) { t ->
        t.bank.outcomes += BankStepOutcome.Closed
        t.api.payAnswer = { bankStep() }
        t.api.confirmAnswer = { bankStep("https://bank.example/3ds?sig=2") }
        t.session.payVault(entry())
        assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Unknown, BANK_STEP_CLOSED)), t.snap.phase)
        // Pay again: the same payment (still open at Vezmo) and its bank page again, never a new payment.
        t.api.confirmAnswer = { PAID }
        t.session.payVault(entry())
        assertEquals(t.api.pays[0].clientRequestId, t.api.pays[1].clientRequestId)
        assertEquals(t.api.pays[0].card, t.api.pays[1].card)
        assertEquals(2, t.bank.opened.size)
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
    }

    @Test
    fun `Vezmo deciding while the bank's page is open closes it`() = test(prepare = {
        bank.waits = true
        session.askGapsMs = listOf(0L)
        session.askCapMs = 0L
    }) { t ->
        t.api.payAnswer = { bankStep() }
        // Still on the same page (signed anew), then paid.
        t.api.confirmAnswers += { bankStep("https://bank.example/3ds?sig=2") }
        t.session.payVault(entry())
        assertEquals(1, t.bank.closes)
        assertEquals(2, t.api.confirms.size)
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
    }

    @Test
    fun `the vault's 3D Secure session is not taken yet`() = test { t ->
        t.api.payAnswer = { VaultAnswer("requires_action", "rp_1", nextAction = NextAction("authenticate", authenticationSessionId = "tds_1")) }
        t.session.payVault(entry())
        assertTrue(t.bank.opened.isEmpty())
        assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR)), t.snap.phase)
    }

    @Test
    fun `a payment still being decided is read from the session`() = test { t ->
        t.api.payAnswer = { VaultAnswer("processing", "rp_1") }
        t.api.status = SessionStatus("processing", "pay_1", null)
        t.session.payVault(entry())
        assertEquals(SessionPhase.Done(CheckoutResult.Processing("pay_1")), t.snap.phase)
    }

    @Test
    fun `a free trial starts on the new card fields`() = test(subscription = true, prepare = {
        val plan = SubscriptionPlan("SUB-1", "setup", "Pro", 9.99, "USD", "MONTH", 1, 14, null, "You agree.")
        api.subscriptionView = vaultConfig().copy(subscription = plan)
        api.payAnswer = { VaultAnswer("succeeded", "rp_1", subscriptionStatus = "trialing", subscriptionRef = "SUB-1") }
    }) { t ->
        assertEquals(true, t.snap.config?.vault)
        t.session.payVault(entry())
        assertTrue(t.api.pays.single().subscription)
        assertEquals(
            SessionPhase.Done(CheckoutResult.Succeeded(null, null, SubscriptionResult("SUB-1", SubscriptionResult.Status.Trialing))),
            t.snap.phase,
        )
    }

    // The dev stand-in for the card vault (the web's fakeCardEngineOn): the dev API's fake card fields, on a dev host only.
    private val devFields: VaultSetup.() -> Unit = { api.config = api.config.copy(cardFields = FAKE_IDS) }

    @Test
    fun `the dev stand-in sends a shared test card as its token on a dev host`() = test(apiHost = "api.dev.vezmo.com", prepare = devFields) { t ->
        t.session.payVault(entry())
        assertEquals(VaultCard("ev:test:visa_ok", "ev:test:cvc", 12, 2030), t.api.pays.single().card)
        assertEquals(0, t.encrypter.calls)
        assertEquals(SessionPhase.Done(CheckoutResult.Succeeded("pay_1", "VT1")), t.snap.phase)
    }

    @Test
    fun `the dev stand-in refuses any other card and sends nothing`() = test(apiHost = "api.dev.vezmo.com", prepare = devFields) { t ->
        t.session.payVault(entry("4111111111111111"))
        assertTrue(t.api.pays.isEmpty())
        assertEquals(0, t.encrypter.calls)
        assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR)), t.snap.phase)
    }

    @Test
    fun `the dev fields off a dev host are refused and nothing is sent`() {
        for (host in listOf("api.vezmo.com", "dev.vezmo.com.example.com", null)) {
            test(apiHost = host, prepare = devFields) { t ->
                t.session.payVault(entry())
                assertTrue("$host", t.api.pays.isEmpty())
                assertEquals(0, t.encrypter.calls)
                assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR)), t.snap.phase)
            }
        }
    }

    @Test
    fun `a real vault app is encrypted by the vault's SDK even on a dev host`() = test(apiHost = "api.dev.vezmo.com") { t ->
        t.session.payVault(entry())
        assertEquals(2, t.encrypter.calls)
        assertTrue(t.api.pays.single().card.number.startsWith("ev:"))
    }

    @Test
    fun `dev hosts are Vezmo's dev ones and the machine's own`() {
        for (host in listOf("api.dev.vezmo.com", "API.DEV.VEZMO.COM", "localhost", "127.0.0.1", "10.0.2.2")) assertTrue(host, DevStandIn.isDevHost(host))
        for (host in listOf("api.vezmo.com", "dev.vezmo.com", "api.dev.vezmo.com.example.com", "devvezmo.com", "", null)) {
            assertFalse("$host", DevStandIn.isDevHost(host))
        }
        assertEquals("api.dev.vezmo.com", DevStandIn.hostOf("https://api.dev.vezmo.com/api/v1"))
        assertEquals("10.0.2.2", DevStandIn.hostOf("http://10.0.2.2:3000/api/v1"))
    }

    @Test
    fun `a card that can't be encrypted is never sent`() = test { t ->
        t.encrypter.fail = true
        t.session.payVault(entry())
        assertTrue(t.api.pays.isEmpty())
        assertEquals(SessionPhase.Ready(VezmoError(VezmoError.Code.Unknown, DEFAULT_ERROR)), t.snap.phase)
    }
}
