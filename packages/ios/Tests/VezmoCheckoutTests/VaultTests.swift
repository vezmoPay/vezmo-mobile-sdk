import XCTest
@testable import VezmoCheckout

/// Encrypts as the card vault would: a ciphertext stand-in that never carries the value (as the dev fakes' `ev:test:`).
@MainActor
final class FakeEncrypter: CardEncrypter {
  var calls = 0
  var fail = false

  func encrypt(_ value: String, ids: CardFieldIds) async throws -> String {
    if fail { throw NotEncrypted() }
    calls += 1
    return "ev:test:\(calls)"
  }
}

/// The bank's page: answers `outcomes` one per step, or (`waits`) stays open until the sheet closes it.
@MainActor
final class FakeBankStep: BankStepPort {
  var outcomes: [BankStepOutcome] = []
  var waits = false
  var opened: [(url: URL, again: Bool)] = []
  var closes = 0
  private var open: CheckedContinuation<BankStepOutcome, Never>?

  func openBankStep(_ url: URL, again: Bool) async -> BankStepOutcome {
    opened.append((url, again))
    if waits { return await withCheckedContinuation { open = $0 } }
    return outcomes.isEmpty ? .done : outcomes.removeFirst()
  }

  func closeBankStep() {
    closes += 1
    open?.resume(returning: .closed)
    open = nil
  }
}

/// A vault app's ids (the vault's own SDK encrypts for them; here FakeEncrypter). The dev API's fake ones: `fakeIds`.
private let ids = CardFieldIds(teamId: "team_sandbox", appId: "app_sandbox_test")
private let fakeIds = CardFieldIds(teamId: "team_fake", appId: "app_fake_test")
private let now = ISO8601DateFormatter().date(from: "2026-12-16T12:00:00Z")!

private func vaultConfig(name: String? = "Avery Example", email: String? = "avery@example.com", address: CustomerAddress? = CustomerAddress(postalCode: "10001", country: "US")) -> CheckoutConfig {
  var c = makeConfig(enabled: ["card": true], localOffer: nil)
  c.publishableKey = nil
  c.cardEngine = "vault"
  c.cardFields = ids
  c.customerName = name
  c.customerEmail = email
  c.customerAddress = address
  return c
}

/// A fresh card for each press (the session drops the number and security code once encrypted).
private func makeEntry(_ number: String = "4242424242424242") -> VaultEntry {
  VaultEntry(number: number, expMonth: 12, expYear: 2030, cvc: "123", billing: VaultBilling())
}
private let PAID = VaultAnswer(state: "succeeded", routedPaymentId: "rp_1", paymentId: "pay_1", transactionId: "VT1")

private func bankStep(_ url: String = "https://bank.example/3ds?sig=1", rp: String = "rp_1") -> VaultAnswer {
  VaultAnswer(state: "requires_action", routedPaymentId: rp, nextAction: NextAction(type: "bank_step", url: url, authenticationSessionId: nil))
}

final class CardCheckTests: XCTestCase {
  func testChecksTheCardAsTheWebCheckoutDoes() {
    XCTAssertTrue(CardCheck.luhn("4242424242424242"))
    XCTAssertFalse(CardCheck.luhn("4242424242424241"))
    XCTAssertEqual(CardCheck.formatNumber("4242424242424242"), "4242 4242 4242 4242")
    XCTAssertEqual(CardCheck.formatNumber("3782 8224 6310 0051 9"), "3782 822463 10005")
    XCTAssertEqual(CardCheck.formatExpiry("1230"), "12 / 30")
    XCTAssertEqual(CardCheck.formatExpiry("4"), "04")
    XCTAssertEqual(CardBrand("5555555555554444"), .mastercard)
    XCTAssertEqual(CardBrand("6011111111111117"), .discover)

    func problem(_ n: String, _ e: String = "12 / 30", _ c: String = "123") -> String? {
      CardCheck.problem(number: n, expiry: e, cvc: c, now: now)
    }
    XCTAssertNil(problem("4242 4242 4242 4242"))
    XCTAssertEqual(problem("4242 4242"), CardCheck.numberIncomplete)
    XCTAssertEqual(problem("4242 4242 4242 4241"), CardCheck.numberInvalid)
    XCTAssertEqual(problem("4242424242424242", "12 / "), CardCheck.expiryIncomplete)
    XCTAssertEqual(problem("4242424242424242", "11 / 26"), CardCheck.expiryPast)
    XCTAssertNil(problem("4242424242424242", "12 / 26"))
    XCTAssertEqual(problem("4242424242424242", "12 / 30", "12"), CardCheck.cvcIncomplete)
    XCTAssertEqual(problem("378282246310005", "12 / 30", "123"), CardCheck.cvcIncomplete)
    XCTAssertNil(problem("378282246310005", "12 / 30", "1234"))
  }

  func testTheCardNeverPrintsItself() {
    XCTAssertEqual("\(makeEntry())", "VaultEntry(•••• 4242)")
    XCTAssertFalse(String(reflecting: makeEntry()).contains("4242424242424242"))
  }
}

@MainActor
final class VaultFormTests: XCTestCase {
  func testAsksOnlyWhatTheSessionLacks() {
    let full = VaultFormModel()
    full.seed(vaultConfig())
    XCTAssertFalse(full.askName || full.askEmail || full.askAddress)
    full.number = "4242 4242 4242 4242"
    full.expiry = "12 / 30"
    full.cvc = "123"
    let e = full.entry(now: now)
    XCTAssertEqual(e?.number, "4242424242424242")
    XCTAssertEqual(e?.expMonth, 12)
    XCTAssertEqual(e?.expYear, 2030)
    // The session's own, sent as they are (a subscription's pay has no fallback).
    XCTAssertEqual(e?.billing, VaultBilling(name: "Avery Example", email: "avery@example.com", postalCode: "10001", country: "US"))

    let bare = VaultFormModel()
    bare.seed(vaultConfig(name: nil, email: " ", address: nil), region: "GB")
    XCTAssertTrue(bare.askName && bare.askEmail && bare.askAddress)
    XCTAssertEqual(bare.country, "GB")
    bare.number = "4242424242424242"
    bare.expiry = "1230"
    bare.cvc = "123"
    XCTAssertNil(bare.entry(now: now))
    XCTAssertEqual(bare.problem(now: now), "Enter your name.")
    bare.name = "Avery Example"
    bare.email = "avery@example.com"
    XCTAssertEqual(bare.problem(now: now), "Enter the card, the name on it, your country and postal code.")
    bare.postalCode = "SW1A 1AA"
    XCTAssertEqual(bare.entry(now: now)?.billing, VaultBilling(name: "Avery Example", email: "avery@example.com", postalCode: "SW1A 1AA", country: "GB"))
  }

  func testASubscriptionAlwaysAsksTheCountryAndPostalCode() {
    var c = vaultConfig()
    c.subscription = SubscriptionPlan(ref: "SUB-1", mode: "payment", planName: "Pro", recurringAmount: 9.99, currency: "USD",
                                      interval: "MONTH", intervalCount: 1, consentText: "You agree.")
    let m = VaultFormModel()
    m.seed(c)
    XCTAssertTrue(m.askAddress)
    XCTAssertEqual(m.country, "US")
    XCTAssertEqual(m.postalCode, "10001")
  }

  func testAnEmailIsCheckedAsVezmoChecksIt() {
    let m = VaultFormModel()
    m.seed(vaultConfig(email: nil))
    m.number = "4242424242424242"
    m.expiry = "1230"
    m.cvc = "123"
    for bad in ["a@b", "avery@", "avery example@example.com", "avery@example"] {
      m.email = bad
      XCTAssertEqual(m.problem(now: now), "Enter your email to pay.", bad)
    }
    m.email = "avery.o'neil+shop@mail.example.com"
    XCTAssertNil(m.problem(now: now))
  }
}

@MainActor
final class VaultSessionTests: XCTestCase {
  private var api: FakeAPI!
  private var encrypter: FakeEncrypter!
  private var bank: FakeBankStep!
  private var session: CheckoutSession!
  private var snap: SessionSnapshot { session.snapshot }

  private func start(_ config: CheckoutConfig = vaultConfig(), kind: CheckoutKind = .payment, apiHost: String? = nil) async {
    api = FakeAPI(config: config)
    encrypter = FakeEncrypter()
    bank = FakeBankStep()
    session = CheckoutSession(api: api, token: "tok", returnURL: "acme://vezmo", kind: kind, encrypter: encrypter, apiHost: apiHost)
    session.attachBankStep(bank)
    // Vezmo is asked while a bank page is open only when a test wants it.
    session.askGaps = [60_000_000_000]
    session.retryGap = 0
    await session.load()
  }

  func testPaysTheEncryptedCardOnlyAndShowsTheReceipt() async throws {
    await start()
    await session.payVault(makeEntry())
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
    let sent = try XCTUnwrap(api.vaultPays.first)
    XCTAssertEqual(sent.card, VaultCard(number: "ev:test:1", cvc: "ev:test:2", expMonth: 12, expYear: 2030))
    XCTAssertEqual(sent.billing, VaultBilling())
    XCTAssertFalse(sent.subscription)
    XCTAssertNotNil(UUID(uuidString: sent.clientRequestId))
    // No raw card number or security code anywhere in what was sent.
    let body = "\(sent.card.json) \(sent.billing.json)"
    XCTAssertFalse(body.contains("4242424242424242") || body.contains("123,") || body.contains("\"123\""))
    XCTAssertEqual(snap.paidMethod?.last4, "4242")
    XCTAssertEqual(Mark.forBrand(snap.paidMethod?.brand), .visa)
    // Nothing of today's card form.
    XCTAssertTrue(api.payCalls.isEmpty)
  }

  func testTheSamePressIdGoesAgainOnlyAfterAnAnswerThatNeverCame() async throws {
    await start()
    api.statusAnswer = SessionStatus(state: "open", paymentId: "pay_1", transactionId: nil)
    api.vaultPayOnce = [
      { throw VezmoAPIError(.network, "Check your connection and try again.") },
      { throw VezmoAPIError(.declined, "Your card was declined.", httpStatus: 400, reason: "card_declined") },
    ]
    let first = makeEntry()
    await session.payVault(first)
    XCTAssertEqual(snap.phase, .ready(error: networkError))
    // The plaintext is dropped once encrypted; only the ciphertext is kept for the retry.
    XCTAssertEqual(first.number, "")
    XCTAssertEqual(first.cvc, "")
    // Pay again: the held press first, exactly as it was. Declined for good: the card just typed goes, as a new press.
    await session.payVault(makeEntry())
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
    let ids = api.vaultPays.map(\.clientRequestId)
    XCTAssertEqual(ids.count, 3)
    XCTAssertEqual(ids[0], ids[1])
    XCTAssertNotEqual(ids[1], ids[2])
    XCTAssertEqual(api.vaultPays[0].card, api.vaultPays[1].card)
    XCTAssertNotEqual(api.vaultPays[1].card, api.vaultPays[2].card)
    XCTAssertEqual(encrypter.calls, 4)
  }

  func testAnotherCardAfterAnUnansweredPressReplaysThatPressFirst() async {
    await start()
    api.statusAnswer = SessionStatus(state: "open", paymentId: "pay_1", transactionId: nil)
    api.vaultPayOnce = [{ throw VezmoAPIError(.network, "Check your connection and try again.") }]
    await session.payVault(makeEntry())
    // The buyer types another card: the first press is still Vezmo's to decide, so it goes again (and is paid).
    let other = makeEntry("5555555555554444")
    await session.payVault(other)
    XCTAssertEqual(api.vaultPays.count, 2)
    XCTAssertEqual(api.vaultPays[1].clientRequestId, api.vaultPays[0].clientRequestId)
    XCTAssertEqual(api.vaultPays[1].card, api.vaultPays[0].card)
    XCTAssertEqual(encrypter.calls, 2)
    XCTAssertEqual(other.number, "")
    XCTAssertEqual(Mark.forBrand(snap.paidMethod?.brand), .visa)
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
  }

  func testClosingWithAnUnansweredPressIsProcessingNeverCanceled() async {
    await start()
    api.statusAnswer = SessionStatus(state: "open", paymentId: "pay_1", transactionId: nil)
    api.vaultPayAnswer = { throw VezmoAPIError(.unknown, "Something went wrong. Please try again.", httpStatus: 503) }
    await session.payVault(makeEntry())
    XCTAssertTrue(snap.phase.isReady)
    let closed = await session.closeRequested()
    XCTAssertEqual(closed, .processing(paymentId: "pay_1", subscription: nil))
  }

  func testConfirmSayingTheCardFormChangedIsStillThisPayment() async {
    await start()
    api.vaultPayAnswer = { bankStep() }
    api.vaultConfirmAnswer = { throw VezmoAPIError(.unknown, "Reload this page and try again.", httpStatus: 409, reason: "card_engine_changed") }
    await session.payVault(makeEntry())
    // Read from the session (still Vezmo's to finish), never the old card form loaded again.
    XCTAssertEqual(api.checkoutCalls, 1)
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
  }

  func testConfirmNamingThePaymentInProgressIsAskedAgain() async {
    await start()
    api.vaultPayAnswer = { bankStep() }
    api.vaultConfirmOnce = [
      { throw VezmoAPIError(.unknown, "Busy.", httpStatus: 409, reason: "payment_in_progress", routedPaymentId: "rp_1") },
      { throw VezmoAPIError(.declined, "Your card was declined.", httpStatus: 400, reason: "card_declined") },
    ]
    await session.payVault(makeEntry())
    XCTAssertEqual(api.vaultConfirms.count, 2)
    XCTAssertEqual(snap.phase, .ready(error: VezmoError(code: .declined, message: "Your card was declined.")))
  }

  func testThisCardsPaymentAlreadyOpenIsPickedUpThroughConfirm() async {
    await start()
    api.vaultPayAnswer = {
      throw VezmoAPIError(.unknown, "Another payment for this is starting. Try again in a moment.", httpStatus: 409,
                          reason: "payment_in_progress", routedPaymentId: "rp_open")
    }
    api.vaultConfirmOnce = [{ bankStep() }]
    await session.payVault(makeEntry())
    // Never asked again as "in progress": the open payment is the answer.
    XCTAssertEqual(api.vaultPays.count, 1)
    XCTAssertEqual(api.vaultConfirms.first, "rp_open")
    XCTAssertEqual(bank.opened.count, 1)
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
  }

  func testADeclineSeenOnlyOnTheSessionMakesTheNextPressANewPayment() async {
    await start()
    api.vaultPayOnce = [{ VaultAnswer(state: "processing", routedPaymentId: "rp_1") }]
    api.statusOnce = [SessionStatus(state: "failed", paymentId: "pay_1", transactionId: nil)]
    await session.payVault(makeEntry())
    XCTAssertTrue(snap.phase.isReady)
    await session.payVault(makeEntry())
    XCTAssertNotEqual(api.vaultPays[0].clientRequestId, api.vaultPays[1].clientRequestId)
  }

  func testTodaysCardFormReloadsWhenTheBusinessMovedMeanwhile() async {
    await start(makeConfig(enabled: ["card": true, "klarna": true], localOffer: nil))
    let element = FakeElement()
    session.attachElement(element)
    api.config = vaultConfig()
    api.payAnswer = { throw VezmoAPIError(.unknown, "Reload this page and try again.", httpStatus: 409, reason: "card_engine_changed") }
    session.setOption("Klarna")
    session.pay()
    await session.onConfirmationToken("ctoken_1")
    XCTAssertEqual(element.resolutions, [[nil, notCompleted]])
    XCTAssertEqual(snap.config?.vault, true)
    XCTAssertFalse(snap.phase.isClosed)
  }

  func testAnAnswerThatNeverCameButPaidIsTheReceipt() async {
    await start()
    api.vaultPayAnswer = { throw VezmoAPIError(.unknown, "Something went wrong. Please try again.", httpStatus: 502) }
    await session.payVault(makeEntry())
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
  }

  func testOnlyAlreadyPaidIsPaid() async {
    await start()
    let inProgress = { () throws -> VaultAnswer in
      throw VezmoAPIError(.unknown, "This payment is already being processed. Please wait a moment.", httpStatus: 409, reason: "payment_in_progress")
    }
    api.vaultPayAnswer = inProgress
    await session.payVault(makeEntry())
    // Asked again a few times, then said as it is; never "already paid".
    XCTAssertEqual(api.vaultPays.count, 5)
    XCTAssertEqual(snap.phase, .ready(error: VezmoError(code: .unknown, message: "This payment is already being processed. Please wait a moment.")))

    api.vaultPayAnswer = { throw VezmoAPIError(.alreadyPaid, "This payment has already been made.", httpStatus: 409, reason: "already_paid") }
    await session.payVault(makeEntry())
    XCTAssertEqual(snap.phase, .closed(.failed(VezmoError(code: .alreadyPaid, message: "This payment has already been made."))))
  }

  func testACheckoutWhoseCardFormChangedIsLoadedAgain() async {
    await start()
    api.config = makeConfig(enabled: ["card": true], localOffer: nil)
    api.vaultPayAnswer = { throw VezmoAPIError(.unknown, "Reload this page and try again.", httpStatus: 409, reason: "card_engine_changed") }
    await session.payVault(makeEntry())
    XCTAssertEqual(api.checkoutCalls, 2)
    XCTAssertEqual(snap.config?.vault, false)
    XCTAssertEqual(snap.phase, .ready(error: VezmoError(code: .unknown, message: notCompleted)))
  }

  func testTheBanksPageThenVezmoAsked() async {
    await start()
    api.vaultPayAnswer = { bankStep() }
    await session.payVault(makeEntry())
    XCTAssertEqual(bank.opened.map(\.url.absoluteString), ["https://bank.example/3ds?sig=1"])
    XCTAssertEqual(bank.opened.first?.again, false)
    XCTAssertEqual(api.vaultConfirms, ["rp_1"])
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
  }

  func testAtMostThreeBankSteps() async {
    await start()
    api.vaultPayAnswer = { bankStep("https://bank.example/1") }
    api.vaultConfirmOnce = [{ bankStep("https://bank.example/2") }, { bankStep("https://bank.example/3") }]
    api.vaultConfirmAnswer = { bankStep("https://bank.example/4") }
    await session.payVault(makeEntry())
    XCTAssertEqual(bank.opened.count, 3)
    XCTAssertEqual(bank.opened.map(\.again), [false, true, true])
    XCTAssertEqual(snap.phase, .ready(error: VezmoError(code: .declined, message: bankStepAgain)))
  }

  func testClosingTheBanksPageWhileItWaitsChargesNothing() async {
    await start()
    bank.outcomes = [.closed]
    api.vaultPayAnswer = { bankStep() }
    api.vaultConfirmAnswer = { bankStep("https://bank.example/3ds?sig=2") }
    await session.payVault(makeEntry())
    XCTAssertEqual(snap.phase, .ready(error: VezmoError(code: .unknown, message: bankStepClosed)))
    // Pay again: the same payment (still open at Vezmo) and its bank page again, never a new payment.
    api.vaultConfirmAnswer = { PAID }
    await session.payVault(makeEntry())
    XCTAssertEqual(api.vaultPays[1].clientRequestId, api.vaultPays[0].clientRequestId)
    XCTAssertEqual(api.vaultPays[1].card, api.vaultPays[0].card)
    XCTAssertEqual(bank.opened.count, 2)
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
  }

  func testVezmoDecidingWhileTheBanksPageIsOpenClosesIt() async {
    await start()
    bank.waits = true
    session.askGaps = [0]
    session.askCap = 0
    api.vaultPayAnswer = { bankStep() }
    // Still on the same page (signed anew), then paid.
    api.vaultConfirmOnce = [{ bankStep("https://bank.example/3ds?sig=2") }]
    await session.payVault(makeEntry())
    XCTAssertEqual(bank.closes, 1)
    XCTAssertEqual(api.vaultConfirms.count, 2)
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
  }

  func testTheVaults3DSecureSessionIsNotTakenYet() async {
    await start()
    api.vaultPayAnswer = { VaultAnswer(state: "requires_action", routedPaymentId: "rp_1", nextAction: NextAction(type: "authenticate", url: nil, authenticationSessionId: "tds_1")) }
    await session.payVault(makeEntry())
    XCTAssertTrue(bank.opened.isEmpty)
    XCTAssertEqual(snap.phase, .ready(error: VezmoError(code: .unknown, message: notCompleted)))
  }

  func testAPaymentStillBeingDecidedIsReadFromTheSession() async {
    await start()
    api.vaultPayAnswer = { VaultAnswer(state: "processing", routedPaymentId: "rp_1") }
    api.statusAnswer = SessionStatus(state: "processing", paymentId: "pay_1", transactionId: nil)
    await session.payVault(makeEntry())
    XCTAssertEqual(snap.phase, .done(.processing(paymentId: "pay_1", subscription: nil)))
  }

  func testAFreeTrialStartsOnTheNewCardFields() async {
    var view = SubscriptionView(
      subscriptionRef: "SUB-1", mode: "setup", publishableKey: nil, connectedAccountId: nil, amount: 0, recurringAmount: 9.99,
      currency: "USD", planName: "Pro", interval: "MONTH", intervalCount: 1, trialDays: 14, merchant: nil, customer: nil,
      consentText: "You agree.", localOffer: nil, livemode: false, nextChargeAt: nil, manageUrl: nil
    )
    view.cardEngine = "vault"
    view.cardFields = ids
    api = FakeAPI(config: vaultConfig())
    api.view = view
    api.vaultPayAnswer = { VaultAnswer(state: "succeeded", routedPaymentId: "rp_1", subscription: .init(status: "trialing", subscriptionRef: "SUB-1")) }
    session = CheckoutSession(api: api, token: "subtok", returnURL: nil, kind: .subscription, encrypter: FakeEncrypter())
    await session.load()
    XCTAssertEqual(snap.config?.vault, true)
    await session.payVault(makeEntry())
    XCTAssertEqual(api.vaultPays.first?.subscription, true)
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: nil, transactionId: nil, subscription: SubscriptionResult(ref: "SUB-1", status: .trialing))))
  }

  func testACardThatCantBeEncryptedIsNeverSent() async {
    await start()
    encrypter.fail = true
    await session.payVault(makeEntry())
    XCTAssertTrue(api.vaultPays.isEmpty)
    XCTAssertEqual(snap.phase, .ready(error: VezmoError(code: .unknown, message: notCompleted)))
  }

  // The dev stand-in for the card vault (the web's fakeCardEngineOn): the dev API's fake card fields, on a dev host only.
  private func devFieldsConfig() -> CheckoutConfig {
    var c = vaultConfig()
    c.cardFields = fakeIds
    return c
  }

  func testTheDevStandInSendsTheSharedTestCardAsItsTokenOnADevHost() async throws {
    await start(devFieldsConfig(), apiHost: "api.dev.vezmo.com")
    await session.payVault(makeEntry())
    let sent = try XCTUnwrap(api.vaultPays.first)
    XCTAssertEqual(sent.card, VaultCard(number: "ev:test:visa_ok", cvc: "ev:test:cvc", expMonth: 12, expYear: 2030))
    XCTAssertEqual(encrypter.calls, 0)
    XCTAssertEqual(snap.phase, .done(.succeeded(paymentId: "pay_1", transactionId: "VT1", subscription: nil)))
  }

  func testTheDevStandInRefusesAnyOtherCardAndSendsNothing() async {
    await start(devFieldsConfig(), apiHost: "api.dev.vezmo.com")
    await session.payVault(makeEntry("4111111111111111"))
    XCTAssertTrue(api.vaultPays.isEmpty)
    XCTAssertEqual(encrypter.calls, 0)
    XCTAssertEqual(snap.phase, .ready(error: VezmoError(code: .unknown, message: notCompleted)))
  }

  func testTheDevFieldsOffADevHostAreRefusedAndNothingIsSent() async {
    for host in ["api.vezmo.com", "dev.vezmo.com.example.com", nil] as [String?] {
      await start(devFieldsConfig(), apiHost: host)
      await session.payVault(makeEntry())
      XCTAssertTrue(api.vaultPays.isEmpty, "\(host ?? "no host")")
      XCTAssertEqual(encrypter.calls, 0)
      XCTAssertEqual(snap.phase, .ready(error: VezmoError(code: .unknown, message: notCompleted)))
    }
  }

  func testARealVaultAppIsEncryptedByTheVaultsSDKEvenOnADevHost() async throws {
    await start(apiHost: "api.dev.vezmo.com")
    await session.payVault(makeEntry())
    XCTAssertEqual(encrypter.calls, 2)
    XCTAssertEqual(try XCTUnwrap(api.vaultPays.first).card.number, "ev:test:1")
  }

  func testDevHostsAreVezmosDevOnesAndTheMachinesOwn() {
    for host in ["api.dev.vezmo.com", "API.DEV.VEZMO.COM", "localhost", "127.0.0.1", "10.0.2.2"] {
      XCTAssertTrue(DevStandIn.isDevHost(host), host)
    }
    for host in ["api.vezmo.com", "dev.vezmo.com", "api.dev.vezmo.com.example.com", "devvezmo.com", ""] {
      XCTAssertFalse(DevStandIn.isDevHost(host), host)
    }
    XCTAssertFalse(DevStandIn.isDevHost(nil))
  }

  func testTheBanksStepEndsOnVezmosReturnPage() {
    XCTAssertTrue(isBankStepReturn(URL(string: "https://user.dev.vezmo.com/pay/return?s=t&rp=rp_1")))
    XCTAssertTrue(isBankStepReturn(URL(string: "https://user.vezmo.com/pay/return/")))
    XCTAssertFalse(isBankStepReturn(URL(string: "http://user.vezmo.com/pay/return")))
    XCTAssertFalse(isBankStepReturn(URL(string: "https://bank.example/3ds")))
    XCTAssertFalse(isBankStepReturn(URL(string: "acme://pay/return")))
  }
}
