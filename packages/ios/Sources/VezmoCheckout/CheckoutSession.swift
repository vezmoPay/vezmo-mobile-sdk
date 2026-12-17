import Combine
import UIKit

/// What the engine's element (pay-later rows, Cash App…) can be asked to do.
@MainActor
protocol ElementPort: AnyObject {
  func confirm()
  func resolveConfirmation(clientSecret: String?, errorMessage: String?)
  func clearSelection()
}

/// What the card flow can be asked to do: the card form, the bank step (Instant ACH), paying with what they chose,
/// answering its confirmation.
@MainActor
protocol CardFlowPort: AnyObject {
  func presentCard()
  func confirmCard()
  func presentBank()
  func confirmBank()
  func resolveConfirmation(clientSecret: String?, errorMessage: String?)
}

/// The card from the native card form, for the sheet's own Card row (or the bank account linked for Instant ACH).
struct CardChoice: Equatable {
  /// "•••• 4242".
  var label: String
  /// The network's logo when the engine gives one.
  var image: UIImage?
}

enum ConfirmStatus {
  case completed, canceled, failed
}

enum SessionPhase: Equatable {
  case loading
  case ready(error: VezmoError?)
  case paying
  /// UPI or Pix started: the buyer finishes in their bank app; we watch the session.
  case waiting(method: QrMethod, qr: QrPayment)
  case done(CheckoutResult)
  /// The session can't be paid (expired, already paid, the business can't take payments).
  case closed(CheckoutResult)

  var isReady: Bool { if case .ready = self { return true } else { return false } }
  var isWaiting: Bool { if case .waiting = self { return true } else { return false } }
  var isClosed: Bool { if case .closed = self { return true } else { return false } }
}

/// The selected way to pay: the sheet's Card row, one of the element's rows (pay-later), our UPI or Pix row, or our
/// Instant ACH row.
enum PayMethod: Equatable {
  case card, element, upi, pix, instantAch

  var qr: QrMethod? { self == .upi ? .upi : self == .pix ? .pix : nil }
}

struct SessionSnapshot: Equatable {
  var phase: SessionPhase = .loading
  var config: CheckoutConfig?
  /// The buyer chose to pay in their own currency.
  var payLocal = false
  var charge: Charge?
  var methods: SheetMethods?
  /// The element has a method selected and can be paid.
  var canPay = false
  /// The selected method as the element names it ("Klarna").
  var option: String?
  /// The method the buyer paid with, kept for the receipt (the element clears its selection after paying).
  var paidWith: String?
  /// The same as Vezmo's server read it from the payment (the card's network for its logo).
  var paidMethod: PaidMethod?
  /// The engine couldn't load (shown in the sheet with Try again).
  var elementError: String?
  /// Bumped by Try again: rebuilds the engine.
  var elementAttempt = 0
  var method: PayMethod = .element
  /// The card typed in the card form, kept when the buyer looks at another method and comes back.
  var card: CardChoice?
  /// The bank account linked in the engine's bank step for Instant ACH, kept the same way.
  var bank: CardChoice?
}

private let priceChanged = "The price in your currency just changed. Check the new amount and pay again."
/// The engine isn't set up for this payment (it is loading, or loading again after a currency switch).
let engineLoading = "The card form is still loading. Try again in a moment."
let walletLoading = "Apple Pay is still loading. Try again in a moment."
let bankLoading = "Instant ACH is still loading. Try again in a moment."
/// The engine failed before Vezmo was asked to take the payment: never its own words.
let notCompleted = "Your payment couldn’t be completed. Please try again."
/// What the receipt calls an Instant ACH payment.
let instantAchName = "Instant ACH"
/// The new card fields' bank step (the web checkout's words).
let bankStepClosed = "You closed your bank’s page. Nothing was charged."
let bankStepAgain = "Your bank asked to verify this payment again. Nothing was charged; please try again."
/// At most three bank steps for one payment (as the web checkout).
let maxBankSteps = 3

/// What the token is: an API checkout session's (a one-time payment) or a subscription checkout's (cards and Apple Pay;
/// a first payment or a free trial).
enum CheckoutKind {
  case payment, subscription
}

/// One checkout, from the session's client token (or a subscription checkout's token) to a result. The money
/// decisions are the server's: this only moves the buyer's confirmation token to Vezmo and the answer back to the
/// engine.
@MainActor
final class CheckoutSession: ObservableObject {
  @Published private(set) var snapshot = SessionSnapshot()

  private let api: CheckoutAPI
  private let token: String
  private let returnURL: String?
  private let kind: CheckoutKind
  private weak var element: ElementPort?
  private weak var cardFlow: CardFlowPort?
  /// The new card fields: the bank's page, and the card's encryption.
  private weak var bankStep: BankStepPort?
  private let encrypter: CardEncrypter
  /// The API host this session talks to: the dev stand-in for the card vault runs against a dev host only.
  private let apiHost: String?
  /// The press of Pay on the new card fields that Vezmo hasn't decided yet (see `VaultPress`).
  private var vaultPress: VaultPress?
  /// How long the sheet waits between asks while a bank's page is open, and for a payment still being decided.
  var askGaps: [UInt64] = [1_500, 1_500, 1_500, 1_500, 3_000, 5_000, 8_000].map { $0 * 1_000_000 }
  var askCap: UInt64 = 10_000_000_000
  var askFor: TimeInterval = 20 * 60
  var retryGap: UInt64 = 1_000_000_000
  /// Which engine view started the payment in progress (its confirmation is answered there).
  private var confirmViaCard = false
  private var lastPay: PayResponse?
  private var lastError: VezmoError?
  private var watching: Task<Void, Never>?
  private var qrIntentId: String?
  /// The card form was opened by the buyer: the card it returns becomes the selection.
  private var awaitingCard = false
  /// The bank step was opened by the buyer: the account it links becomes the selection.
  private var awaitingBank = false
  /// Vezmo's answer when /pay itself got none (a timeout, a dropped connection) but the payment went through.
  private var recovered: CheckoutResult?
  /// The buyer asked to close and Vezmo is being asked whether a UPI or Pix payment went through.
  private var closing = false

  init(api: CheckoutAPI, token: String, returnURL: String?, kind: CheckoutKind = .payment,
       encrypter: CardEncrypter? = nil, apiHost: String? = nil) {
    self.api = api
    self.token = token
    self.returnURL = returnURL
    self.kind = kind
    self.apiHost = apiHost
    // Made here, on the main actor (a default argument is evaluated outside it).
    self.encrypter = encrypter ?? VaultEncrypter()
  }

  /// The buyer's currency offer no longer holds: fetch the new one; the buyer sees the new amount before paying again.
  private func refreshOffer() async {
    if let config = try? await fetchConfig() { apply(config, payLocal: snapshot.payLocal) }
  }

  private func fetchConfig() async throws -> CheckoutConfig {
    if kind == .subscription {
      let view = try await api.subscription(token: token)
      return configFromSubscription(view)
    }
    return try await api.checkout(token: token)
  }

  private func set(_ change: (inout SessionSnapshot) -> Void) {
    var next = snapshot
    change(&next)
    if next != snapshot { snapshot = next }
  }

  func attachElement(_ element: ElementPort?) { self.element = element }
  func attachCardFlow(_ cardFlow: CardFlowPort?) { self.cardFlow = cardFlow }
  func attachBankStep(_ bankStep: BankStepPort?) { self.bankStep = bankStep }

  // MARK: Loading and currency

  func load() async {
    do {
      let config = try await fetchConfig()
      // The buyer's own currency is offered first when there is an offer (as on the web checkout).
      apply(config, payLocal: config.localOffer != nil)
      set { $0.phase = .ready(error: nil) }
    } catch {
      close(error)
    }
  }

  /// The buyer switched between their own currency and the price's.
  func choosePayLocal(_ payLocal: Bool) {
    guard let config = snapshot.config, snapshot.phase != .paying else { return }
    apply(config, payLocal: payLocal)
  }

  /// The element's selected method changed (nil: nothing selected). Choosing one leaves the card, UPI or Pix.
  func setOption(_ label: String?) {
    let leave = label != nil && snapshot.method != .element && snapshot.phase.isReady
    set {
      $0.canPay = label != nil
      $0.option = label.flatMap { $0.isEmpty ? nil : $0 }
      if leave { $0.method = .element }
    }
  }

  /// The buyer tapped the Card row: the card already typed, or the card form to type one.
  func chooseCard() {
    guard snapshot.phase.isReady else { return }
    if snapshot.card != nil {
      element?.clearSelection()
      set {
        $0.method = .card
        $0.phase = .ready(error: nil)
      }
    } else {
      changeCard()
    }
  }

  /// Change (or first type) the card.
  func changeCard() {
    guard snapshot.phase.isReady else { return }
    awaitingCard = true
    cardFlow?.presentCard()
  }

  /// The card form reported its card (or none). One the buyer just typed becomes the selection.
  func setCard(_ card: CardChoice?) {
    let chosen = card != nil && awaitingCard && snapshot.phase.isReady
    if card != nil { awaitingCard = false }
    if chosen { element?.clearSelection() }
    set {
      $0.card = card
      if chosen {
        $0.method = .card
        $0.phase = .ready(error: nil)
      }
    }
  }

  /// The buyer tapped the Instant ACH row: the bank account already linked, or the bank step to link one.
  func chooseBank() {
    guard snapshot.phase.isReady else { return }
    if snapshot.bank != nil {
      element?.clearSelection()
      set {
        $0.method = .instantAch
        $0.phase = .ready(error: nil)
      }
    } else {
      changeBank()
    }
  }

  /// Change (or first link) the bank account.
  func changeBank() {
    guard snapshot.phase.isReady else { return }
    awaitingBank = true
    cardFlow?.presentBank()
  }

  /// The bank step reported its account (or none). One the buyer just linked becomes the selection.
  func setBank(_ bank: CardChoice?) {
    let chosen = bank != nil && awaitingBank && snapshot.phase.isReady
    if bank != nil { awaitingBank = false }
    if chosen { element?.clearSelection() }
    set {
      $0.bank = bank
      if chosen {
        $0.method = .instantAch
        $0.phase = .ready(error: nil)
      } else if bank == nil && $0.method == .instantAch && $0.phase.isReady {
        // The bank step went away (the sheet's look changed): pick again.
        $0.method = .element
      }
    }
  }

  /// The Pay button can be pressed: a typed card on the Card row, a linked bank on the Instant ACH row, or a method
  /// chosen in the element.
  static func canPay(_ s: SessionSnapshot) -> Bool {
    switch s.method {
    case .card: return s.card != nil
    case .instantAch: return s.bank != nil
    case .element: return s.canPay
    case .upi, .pix: return false
    }
  }

  /// The engine refused (it isn't set up yet): back to the sheet, in our words.
  func engineNotReady(_ message: String = engineLoading) {
    guard snapshot.phase.isReady || snapshot.phase == .paying else { return }
    set { $0.phase = .ready(error: VezmoError(code: .unknown, message: message)) }
  }

  func setElementError(_ message: String?) {
    set {
      $0.elementError = message
      if message != nil { $0.canPay = false }
    }
  }

  func retryElement() {
    set {
      $0.elementError = nil
      $0.elementAttempt += 1
    }
  }

  private func apply(_ config: CheckoutConfig, payLocal: Bool) {
    let charge = chargeOf(config, payLocal: payLocal && config.localOffer != nil)
    let methods = sheetMethods(config, charge)
    set {
      // A method that this currency doesn't offer falls back to the element.
      if ($0.method == .upi && !methods.upi) || ($0.method == .pix && !methods.pix)
        || ($0.method == .instantAch && !methods.instantAch) { $0.method = .element }
      $0.config = config
      $0.payLocal = charge.localOffer != nil
      $0.charge = charge
      $0.methods = methods
    }
  }

  /// UPI or Pix (the sheet's own rows) or back to the element; one method is selected at a time.
  func chooseMethod(_ method: PayMethod) {
    guard snapshot.phase.isReady else { return }
    if method != .element { element?.clearSelection() }
    set {
      $0.method = method
      $0.phase = .ready(error: nil)
    }
  }

  // MARK: UPI and Pix

  /// Start UPI or Pix: the UPI app link or the Pix code comes back; then we watch the session until it is paid.
  func payWithQr(_ method: QrMethod, billing: QrBilling) async {
    guard snapshot.phase.isReady else { return }
    set {
      $0.phase = .paying
      $0.paidWith = method == .upi ? "UPI" : "Pix"
    }
    do {
      let intent = try await api.intent(token: token, localOffer: snapshot.charge?.localOffer)
      qrIntentId = intent.id
      let qr = try await api.startQr(method, intent: intent, returnURL: api.checkoutPageURL(token: token), billing: billing)
      set { $0.phase = .waiting(method: method, qr: qr) }
      watch()
    } catch {
      let apiError = error as? VezmoAPIError
      if apiError?.code == .expired || apiError?.code == .alreadyPaid { return close(error) }
      // UPI and Pix are always in the buyer's currency: an offer that ran out is fetched again, not resent.
      if apiError?.reason == "local_price_changed" {
        set { $0.phase = .ready(error: VezmoError(code: .unknown, message: priceChanged)) }
        return await refreshOffer()
      }
      set { $0.phase = .ready(error: apiError?.vezmoError ?? VezmoError(code: .unknown, message: declinedError.message)) }
    }
  }

  /// The buyer gave up waiting: back to the sheet (a payment made meanwhile still settles).
  func stopWaiting() {
    unwatch()
    if snapshot.phase.isWaiting { set { $0.phase = .ready(error: nil) } }
  }

  /// Check now (the buyer came back from their bank app).
  func checkNow() async {
    guard snapshot.phase.isWaiting else { return }
    guard let status = try? await api.status(token: token),
          let result = resultFromStatus(status),
          snapshot.phase.isWaiting else { return }
    // The watcher stops, but only once this check is over: it may be the watcher's own, and cancelling it now would
    // cancel the confirm call below with it.
    let watcher = watching
    watching = nil
    defer { watcher?.cancel() }
    if case .failed = result {
      set { $0.phase = .ready(error: VezmoError(code: .declined, message: "The payment didn’t go through. Try again.")) }
      return
    }
    // Recorded now rather than when the webhook arrives (as the web checkout does).
    if let qrIntentId { try? await api.confirm(token: token, paymentIntentId: qrIntentId) }
    set { $0.phase = .done(result) }
  }

  private func watch() {
    unwatch()
    let started = Date()
    watching = Task { [weak self] in
      while !Task.isCancelled {
        try? await Task.sleep(nanoseconds: 2_000_000_000)
        guard let self, !Task.isCancelled else { return }
        // A code lasts 10 minutes; stop watching a little after.
        if Date().timeIntervalSince(started) > 11 * 60 { return self.stopWaiting() }
        await self.checkNow()
      }
    }
  }

  private func unwatch() {
    watching?.cancel()
    watching = nil
  }

  /// The sheet is going away.
  func dispose() {
    unwatch()
  }

  // MARK: Paying

  func pay() {
    guard snapshot.phase.isReady, Self.canPay(snapshot) else { return }
    let method = snapshot.method
    // Cards and Instant ACH are the card flow's; the rest the element's.
    let viaCard = method == .card || method == .instantAch
    guard viaCard ? cardFlow != nil : element != nil else { return }
    lastPay = nil
    lastError = nil
    recovered = nil
    confirmViaCard = viaCard
    set {
      $0.phase = .paying
      $0.paidWith = method == .card ? $0.card?.label : method == .instantAch ? instantAchName : $0.option
    }
    switch method {
    case .card: cardFlow?.confirmCard()
    case .instantAch: cardFlow?.confirmBank()
    default: element?.confirm()
    }
  }

  /// An express wallet button was tapped (Apple Pay): its payment has started in the card flow.
  func walletStarted(_ wallet: String) {
    guard snapshot.phase.isReady else { return }
    lastPay = nil
    lastError = nil
    recovered = nil
    confirmViaCard = true
    set {
      $0.phase = .paying
      $0.paidWith = wallet == "apple_pay" ? "Apple Pay" : wallet == "google_pay" ? "Google Pay" : wallet
    }
  }

  /// The engine view that started the payment in progress answers its own confirmation.
  private func resolve(_ clientSecret: String?, _ errorMessage: String?) {
    if confirmViaCard {
      cardFlow?.resolveConfirmation(clientSecret: clientSecret, errorMessage: errorMessage)
    } else {
      element?.resolveConfirmation(clientSecret: clientSecret, errorMessage: errorMessage)
    }
  }

  /// The engine made a confirmation token: Vezmo prices and confirms the payment with it.
  func onConfirmationToken(_ id: String) async {
    do {
      let localOffer = snapshot.charge?.localOffer
      let res: PayResponse
      if kind == .subscription {
        let answer = try await api.subscriptionPay(token: token, confirmationToken: id, localOffer: localOffer, returnURL: returnURL)
        res = payFromSubscription(answer)
      } else {
        res = try await api.pay(token: token, confirmationToken: id, localOffer: localOffer, returnURL: returnURL)
      }
      lastPay = res
      if let method = res.method { set { $0.paidMethod = method } }
      resolve(res.clientSecret, res.clientSecret == nil ? declinedError.message : nil)
    } catch {
      let apiError = error as? VezmoAPIError
      // No answer (a timeout, a dropped connection): the payment may have gone through all the same. Vezmo says.
      if apiError?.code == .network, let landed = await paidAfterNoAnswer() {
        recovered = landed
        resolve(nil, "")
        return
      }
      if apiError?.reason == "local_price_changed" {
        let message = VezmoError(code: .unknown, message: priceChanged)
        lastError = message
        resolve(nil, message.message)
        await refreshOffer()
        return
      }
      // The business moved to the new card fields since the sheet opened: the checkout again, so the sheet shows them.
      if apiError?.reason == "card_engine_changed" {
        let message = VezmoError(code: .unknown, message: notCompleted)
        lastError = message
        resolve(nil, message.message)
        await refreshOffer()
        return
      }
      let message = apiError?.vezmoError ?? VezmoError(code: .unknown, message: declinedError.message)
      lastError = message
      resolve(nil, message.message)
      if apiError?.code == .expired || apiError?.code == .alreadyPaid { close(error) }
    }
  }

  /// The engine finished: completed (maybe after 3D Secure), canceled, or failed.
  func onConfirmResult(_ status: ConfirmStatus, message: String) async {
    if snapshot.phase.isClosed { return }
    switch status {
    case .canceled:
      set { $0.phase = .ready(error: nil) }
      return
    case .failed:
      // The engine gave up for want of Vezmo's answer, but the payment went through; or it failed after Vezmo had
      // already taken the payment. Either way the payment is the result, never the engine's words.
      if let paid = recovered ?? lastPay.flatMap(resultFromPay) {
        set { $0.phase = .done(paid) }
        return
      }
      var error = lastError
      if error == nil {
        switch await deviceFailure() {
        case .failed(let verdict)?: error = verdict
        case let paid?:
          set { $0.phase = .done(paid) }
          return
        case nil: break
        }
      }
      // Without Vezmo's answer, the engine's own words only for a payment Vezmo handed it: a failure before any (the
      // engine not set up, a wallet that couldn't start) is never shown in its words.
      let fallback = lastPay == nil
        ? VezmoError(code: .unknown, message: notCompleted)
        : VezmoError(code: .declined, message: message.isEmpty ? declinedError.message : message)
      let shown = error ?? fallback
      set { $0.phase = .ready(error: shown) }
      return
    case .completed:
      break
    }
    // A payment our server already recorded is done; one finished on the device (3D Secure, a redirect) is recorded
    // now, then read back.
    if let lastPay, let result = resultFromPay(lastPay) {
      set { $0.phase = .done(result) }
      return
    }
    let intentId = intentIdOf(lastPay?.clientSecret)
    if kind == .subscription {
      let result = await startedSubscription(intentId)
      set { $0.phase = .done(result) }
      return
    }
    if let intentId {
      // The webhook records it either way; the status below is the answer.
      try? await api.confirm(token: token, paymentIntentId: intentId)
    }
    let result = await settledResult()
    set { $0.phase = .done(result) }
  }

  /// A payment Vezmo handed to the device (3D Secure, a redirect) that failed or was lost there: Vezmo's verdict.
  /// Paid after all; or why not, in Vezmo's words (the same on every phone, where the engine words a decline
  /// differently), its confirm step recording the decline at once. Nil when Vezmo has no answer.
  private func deviceFailure() async -> CheckoutResult? {
    guard lastPay?.state == "requires_action", let intentId = intentIdOf(lastPay?.clientSecret) else { return nil }
    do {
      if kind == .subscription {
        return resultFromSubscriptionConfirm(try await api.subscriptionConfirm(token: token, intentId: intentId))
      }
      // The session's state first: a step only lost (the payment still waiting on it) has no verdict to confirm.
      guard let status = try? await api.status(token: token) else { return nil }
      if let result = resultFromStatus(status) {
        if case .failed = result {} else { return result }
      }
      guard status.state == "failed" else { return nil }
      try await api.confirm(token: token, paymentIntentId: intentId)
      return nil
    } catch let error as VezmoAPIError where error.code == .declined {
      return .failed(error.vezmoError)
    } catch {
      return nil
    }
  }

  /// A subscription started on the device (after 3D Secure): Vezmo records it and says how it stands.
  private func startedSubscription(_ intentId: String?) async -> CheckoutResult {
    if let intentId, let confirmed = try? await api.subscriptionConfirm(token: token, intentId: intentId) {
      return resultFromSubscriptionConfirm(confirmed)
    }
    // Recorded from the processor's notice instead; the merchant's webhook tells them.
    let ref = snapshot.config?.subscription?.ref ?? ""
    return .processing(paymentId: nil, subscription: SubscriptionResult(ref: ref, status: .incomplete))
  }

  /// /pay got no answer: whether the payment went through anyway, from the session's status (a subscription: whether
  /// it is set up). A few tries while the connection comes back; nil when Vezmo says it didn't, or can't be reached
  /// (the buyer sees the network error and can pay again: Vezmo never charges a session twice).
  private func paidAfterNoAnswer() async -> CheckoutResult? {
    for attempt in 0..<3 {
      if attempt > 0 { try? await Task.sleep(nanoseconds: 1_500_000_000) }
      if kind == .subscription {
        do {
          let view = try await api.subscription(token: token)
          // The new card fields: a payment under way (Vezmo says so) has started; the webhook says how it ends.
          if snapshot.config?.vault == true, view.paymentPending == true {
            let ref = snapshot.config?.subscription?.ref ?? ""
            return .processing(paymentId: nil, subscription: SubscriptionResult(ref: ref, status: .incomplete))
          }
          return nil // still open: not started
        } catch let error as VezmoAPIError where error.code == .alreadyPaid {
          // Started; the webhook says how (trialing or active).
          let ref = snapshot.config?.subscription?.ref ?? ""
          return .processing(paymentId: nil, subscription: SubscriptionResult(ref: ref, status: .incomplete))
        } catch let error as VezmoAPIError where error.code == .network {
          continue
        } catch {
          return nil
        }
      }
      do {
        let status = try await api.status(token: token)
        guard let paid = resultFromStatus(status), paid.isPaid else { return nil }
        return paid
      } catch {
        continue
      }
    }
    return nil
  }

  /// The session's state, polled briefly while the server catches up with a payment just made.
  private func settledResult() async -> CheckoutResult {
    for _ in 0..<5 {
      if let status = try? await api.status(token: token), let result = resultFromStatus(status) { return result }
      try? await Task.sleep(nanoseconds: 1_500_000_000)
    }
    // Paid on the device and not yet visible: the webhook will tell the merchant's server.
    return .processing(paymentId: snapshot.config?.paymentId ?? "", subscription: nil)
  }


  // MARK: The new card fields

  /// A press of Pay that Vezmo hasn't decided yet: its id, its card encrypted once and who pays. It is sent again exactly
  /// as it was (Vezmo knows a press by them) before any other, until Vezmo decides it. Never the card in the clear.
  private struct VaultPress {
    let id: String
    let card: VaultCard
    let billing: VaultBilling
    let last4: String
    let brand: String?
  }

  /// The press is decided: the next one is a new payment.
  private func vaultDecided() { vaultPress = nil }

  /// Pay with the new card fields: the card encrypted on the phone, Vezmo prices and pays it, the bank's step(s) in our
  /// web view with Vezmo asked after each, at most three. A press Vezmo never answered goes first, as it was: only a
  /// decided failure frees the card just typed.
  func payVault(_ entry: VaultEntry) async {
    guard snapshot.phase.isReady, let config = snapshot.config, config.vault, let ids = config.cardFields else { return }
    set { $0.phase = .paying }
    var answer: VaultAnswer?
    if let held = vaultPress {
      showPaying(held)
      switch await send(held) {
      case .success(let a):
        entry.wipe()
        answer = a
      case .failure(let error):
        guard Self.freesPress(error) else {
          entry.wipe()
          return await vaultRefused(error)
        }
        vaultDecided()
      }
    }
    if answer == nil {
      guard let press = await newPress(entry, ids) else { return vaultReady(VezmoError(code: .unknown, message: notCompleted)) }
      vaultPress = press
      showPaying(press)
      switch await send(press) {
      case .success(let a): answer = a
      case .failure(let error): return await vaultRefused(error)
      }
    }
    guard var answer else { return }
    var steps = 0
    while answer.state == "requires_action" {
      guard let rp = answer.routedPaymentId, let step = answer.nextAction else { break }
      // The payment stays open at Vezmo: the next press picks it up again (the same press).
      if steps >= maxBankSteps { return vaultReady(VezmoError(code: .declined, message: bankStepAgain)) }
      steps += 1
      // ponytail: the vault's own 3D Secure has no native SDK and no page of ours to open yet; Vezmo never hands an app
      // one (api#3504). Add a web page for `authenticate` if that ever changes.
      guard step.type == "bank_step", let url = step.url.flatMap(URL.init(string:)), let bankStep else {
        return vaultReady(VezmoError(code: .unknown, message: notCompleted))
      }
      let raced = await bankStepRace(bankStep, url, again: steps > 1, rp: rp, step: step)
      switch raced {
      case .answer(let next):
        answer = next
        continue
      case .refusal(let error):
        return await vaultRefused(error)
      case .outcome(let outcome):
        do {
          answer = try await retryingInProgress { try await self.confirmVaultAnswer(rp) }
        } catch {
          // Not about the card (the network, our server): the payment may be taken; Vezmo finishes it either way.
          if !Self.definite(error) { return await vaultSettled(nil) }
          return await vaultRefused(error)
        }
        if outcome == .closed && answer.state == "requires_action" {
          return vaultReady(VezmoError(code: .unknown, message: bankStepClosed))
        }
      }
    }
    await vaultFinish(answer)
  }

  /// The card from the form, encrypted, as a new press. The plaintext is dropped right after, whatever happens.
  private func newPress(_ entry: VaultEntry, _ ids: CardFieldIds) async -> VaultPress? {
    defer { entry.wipe() }
    do {
      // The dev API's fake card fields: the dev stand-in (refused off a dev host), never the vault's SDK.
      let encrypter: CardEncrypter = ids.teamId == DevStandIn.teamId ? DevStandIn(host: apiHost) : self.encrypter
      let number = try await encrypter.encrypt(entry.number, ids: ids)
      let cvc = try await encrypter.encrypt(entry.cvc, ids: ids)
      return VaultPress(
        id: UUID().uuidString,
        card: VaultCard(number: number, cvc: cvc, expMonth: entry.expMonth, expYear: entry.expYear),
        billing: entry.billing,
        last4: entry.last4,
        brand: entry.brand?.rawValue
      )
    } catch {
      engineLog.error("The card couldn’t be encrypted: \(String(describing: error), privacy: .public)")
      return nil
    }
  }

  private func showPaying(_ press: VaultPress) {
    set {
      $0.paidWith = "•••• \(press.last4)"
      $0.paidMethod = PaidMethod(type: "card", brand: press.brand, last4: press.last4, wallet: nil)
    }
  }

  /// …/pay with this press. A 409 naming this card's payment already open (its bank step left earlier) carries on with
  /// that payment through …/confirm.
  private func send(_ press: VaultPress) async -> Result<VaultAnswer, Error> {
    let subscription = kind == .subscription
    do {
      return .success(try await retryingInProgress(adoptNamed: true) {
        try await self.api.payVault(token: self.token, card: press.card, billing: press.billing, clientRequestId: press.id, subscription: subscription)
      })
    } catch let error as VezmoAPIError where error.reason == "payment_in_progress" && error.routedPaymentId != nil {
      do {
        return .success(try await retryingInProgress { try await self.confirmVaultAnswer(error.routedPaymentId ?? "") })
      } catch {
        return .failure(error)
      }
    } catch {
      return .failure(error)
    }
  }

  /// Vezmo refused the held press for good (a decline, a request it can't take): the card just typed may go instead.
  static func freesPress(_ error: Error) -> Bool {
    definite(error) && (error as? VezmoAPIError)?.reason != "card_engine_changed"
  }

  private enum Raced {
    case outcome(BankStepOutcome)
    case answer(VaultAnswer)
    case refusal(Error)
  }

  /// The bank's page and Vezmo, raced: while the page is open Vezmo is asked on a gentle backoff, so a bank page that
  /// never sends the buyer back still ends. Whichever decides first wins; the page closes either way.
  private func bankStepRace(_ port: BankStepPort, _ url: URL, again: Bool, rp: String, step: NextAction) async -> Raced {
    await withTaskGroup(of: Raced?.self) { group in
      group.addTask { @MainActor in .outcome(await port.openBankStep(url, again: again)) }
      group.addTask { @MainActor in await self.askWhileOpen(rp: rp, step: step) }
      var first: Raced?
      while first == nil, let next = await group.next() { first = next }
      group.cancelAll()
      port.closeBankStep()
      return first ?? .outcome(.closed)
    }
  }

  /// Vezmo asked while the bank's page is open; nil: nothing decided (the page's end decides).
  private func askWhileOpen(rp: String, step: NextAction) async -> Raced? {
    let until = Date().addingTimeInterval(askFor)
    var i = 0
    while Date() < until {
      try? await Task.sleep(nanoseconds: i < askGaps.count ? askGaps[i] : askCap)
      i += 1
      if Task.isCancelled { return nil }
      do {
        let a = try await confirmVaultAnswer(rp)
        if Task.isCancelled { return nil }
        let still = a.state == "processing" || (a.state == "requires_action" && Self.sameStep(a.nextAction, step))
        if !still { return .answer(a) }
      } catch {
        if Task.isCancelled { return nil }
        if Self.definite(error) { return .refusal(error) }
        if !Self.askAgain(error) { return nil }
      }
    }
    return nil
  }

  /// …/confirm; `already_paid` there is this checkout paid (by this payment).
  private func confirmVaultAnswer(_ rp: String) async throws -> VaultAnswer {
    do {
      return try await api.confirmVault(token: token, routedPaymentId: rp, subscription: kind == .subscription)
    } catch let error as VezmoAPIError where error.reason == "already_paid" {
      return VaultAnswer(state: "succeeded", routedPaymentId: rp)
    } catch let error as VezmoAPIError where error.reason == "card_engine_changed" {
      // The business moved meanwhile: this payment is still Vezmo's to finish, never a reason to pay again.
      return VaultAnswer(state: "processing", routedPaymentId: rp)
    }
  }

  /// A call asked again a few times (a second apart) while Vezmo holds the payment for a moment. `adoptNamed` (…/pay): a
  /// 409 naming an open payment is answered by that payment instead (the caller follows it).
  private func retryingInProgress<T>(adoptNamed: Bool = false, _ call: () async throws -> T) async throws -> T {
    var tries = 0
    while true {
      do {
        return try await call()
      } catch let error as VezmoAPIError
        where error.reason == "payment_in_progress" && !(adoptNamed && error.routedPaymentId != nil) && tries < 4 {
        tries += 1
        try? await Task.sleep(nanoseconds: retryGap)
      }
    }
  }

  /// The same step the page shows (the bank's page may be signed anew on every read: compared without its query).
  static func sameStep(_ a: NextAction?, _ b: NextAction?) -> Bool {
    guard let a, let b, a.type == b.type else { return false }
    if a.type == "authenticate" { return a.authenticationSessionId == b.authenticationSessionId }
    func page(_ s: String?) -> String? {
      guard let s, var c = URLComponents(string: s) else { return s }
      c.query = nil
      c.fragment = nil
      return c.string
    }
    return page(a.url) == page(b.url)
  }

  /// Vezmo answered about this payment for good: a decline (400), a request it can't take (422), a conflict that won't
  /// change (409), never a payment still in progress or already paid.
  static func definite(_ error: Error) -> Bool {
    guard let e = error as? VezmoAPIError, let status = e.httpStatus else { return false }
    return status == 400 || status == 422 || (status == 409 && e.reason != "payment_in_progress" && e.reason != "already_paid")
  }

  /// Vezmo busy for a moment (the network, a time-out, a limit, a server error, a step under way): ask again later.
  static func askAgain(_ error: Error) -> Bool {
    guard let e = error as? VezmoAPIError else { return true }
    guard let status = e.httpStatus else { return true }
    return status == 408 || status == 429 || status >= 500 || e.reason == "payment_in_progress"
  }

  /// …/pay got no answer to trust (none, a time-out, a server error, an answer it couldn't read): the payment may have
  /// been taken. `not_started` is Vezmo saying it wasn't.
  static func outcomeUnknown(_ e: VezmoAPIError) -> Bool {
    if e.reason == "not_started" { return false }
    guard let status = e.httpStatus else { return true }
    return status == 408 || status >= 500 || (200..<300).contains(status)
  }

  /// The payment is decided (or still being decided): the result.
  private func vaultFinish(_ answer: VaultAnswer) async {
    switch answer.state {
    case "succeeded":
      vaultDecided()
      let config = snapshot.config
      if kind == .subscription {
        let s = answer.subscription
        let ref = s?.subscriptionRef ?? config?.subscription?.ref ?? ""
        let sub = subscriptionOf(ref, s?.status ?? "active")
        let paymentId = answer.paymentId ?? s?.paymentId
        set { $0.phase = .done(.succeeded(paymentId: paymentId, transactionId: answer.transactionId ?? s?.transactionId, subscription: sub)) }
      } else {
        set { $0.phase = .done(.succeeded(paymentId: answer.paymentId ?? config?.paymentId, transactionId: answer.transactionId, subscription: nil)) }
      }
    case "processing":
      vaultDecided()
      await vaultSettled(answer.routedPaymentId)
    default:
      // Not decided (an answer it couldn't read): the next press asks about the same payment.
      vaultReady(VezmoError(code: .unknown, message: notCompleted))
    }
  }

  /// Paid, money on its way, or not known yet: the session's state for a moment, else `processing` (the webhook says).
  private func vaultSettled(_ rp: String?) async {
    if kind == .subscription {
      let ref = snapshot.config?.subscription?.ref ?? ""
      set { $0.phase = .done(.processing(paymentId: nil, subscription: SubscriptionResult(ref: ref, status: .incomplete))) }
      return
    }
    let result = await settledResult()
    // A decline seen here was decided after Pay: the buyer may try again, with a new payment.
    if case .failed(let error) = result {
      vaultDecided()
      return vaultReady(error)
    }
    set { $0.phase = .done(result) }
  }

  /// Vezmo refused the press (or never answered it): the sheet says why, in Vezmo's words.
  private func vaultRefused(_ error: Error) async {
    guard let e = error as? VezmoAPIError else { return vaultReady(networkError) }
    switch e.reason {
    case "already_paid":
      vaultDecided()
      return close(e)
    case "card_engine_changed":
      // The business's card form changed since the sheet opened: the new one, then the buyer pays again.
      vaultDecided()
      if let config = try? await fetchConfig() { apply(config, payLocal: false) }
      return vaultReady(VezmoError(code: .unknown, message: notCompleted))
    case "payment_in_progress":
      // Still being decided: the same press may be sent again (kept id).
      return vaultReady(e.vezmoError)
    default:
      break
    }
    if e.code == .expired { return close(e) }
    // No answer to trust: the payment may have gone through. Vezmo says; else the same press may be sent again.
    if Self.outcomeUnknown(e) {
      if let paid = await paidAfterNoAnswer() {
        vaultDecided()
        set { $0.phase = .done(paid) }
        return
      }
      return vaultReady(e.code == .network ? networkError : VezmoError(code: .unknown, message: notCompleted))
    }
    vaultDecided()
    // `card_changed` and other refusals: start Pay again.
    vaultReady(e.reason == "card_changed" ? VezmoError(code: .unknown, message: notCompleted) : e.vezmoError)
  }

  private func vaultReady(_ error: VezmoError) {
    set {
      $0.phase = .ready(error: error)
      $0.paidMethod = nil
    }
  }

  // MARK: Closing

  /// The buyer closed the sheet. A UPI or Pix payment started here may still go through in their bank app, so Vezmo is
  /// asked first. Paid: the sheet shows the receipt and stays open (nil). Still waiting on the bank app: `processing`
  /// (the webhook says how it ends). Otherwise `canceled`.
  func closeRequested() async -> CheckoutResult? {
    // A card press Vezmo hasn't decided may still go through: `processing` (the webhook says how it ends), never
    // `canceled`.
    if vaultPress != nil, snapshot.phase.isReady {
      if kind == .subscription {
        let ref = snapshot.config?.subscription?.ref ?? ""
        return .processing(paymentId: nil, subscription: SubscriptionResult(ref: ref, status: .incomplete))
      }
      return .processing(paymentId: snapshot.config?.paymentId, subscription: nil)
    }
    guard qrIntentId != nil, snapshot.phase.isReady || snapshot.phase.isWaiting else { return .canceled }
    // A second tap while Vezmo is asked waits for the first.
    guard !closing else { return nil }
    closing = true
    defer { closing = false }
    let waiting = snapshot.phase.isWaiting
    unwatch()
    if let status = await statusSoon(), let result = resultFromStatus(status) {
      guard result.isPaid else { return .canceled }
      if let qrIntentId { try? await api.confirm(token: token, paymentIntentId: qrIntentId) }
      set { $0.phase = .done(result) }
      return nil
    }
    // No verdict yet: the buyer can still pay in their bank app (or Vezmo couldn't be reached).
    return waiting ? .processing(paymentId: snapshot.config?.paymentId, subscription: nil) : .canceled
  }

  /// The session's status, or nil when it takes more than a few seconds (the buyer is waiting for the sheet to close).
  private func statusSoon() async -> SessionStatus? {
    let api = self.api
    let token = self.token
    return await withTaskGroup(of: SessionStatus?.self) { group in
      group.addTask { try? await api.status(token: token) }
      group.addTask {
        try? await Task.sleep(nanoseconds: 5_000_000_000)
        return nil
      }
      let first = await group.next() ?? nil
      group.cancelAll()
      return first
    }
  }

  private func close(_ error: Error) {
    let err = (error as? VezmoAPIError)?.vezmoError ?? networkError
    set { $0.phase = .closed(.failed(err.code == .expired ? expiredError : err)) }
  }
}
