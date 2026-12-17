import EvervaultCore
import SwiftUI
import UIKit
import WebKit

// The new card fields (a business on Vezmo's new card stack): the card typed in the sheet, its number and security code
// encrypted on the phone by the card vault's own SDK at Pay, never kept or sent in the clear; Vezmo's server pays it.

// MARK: - The card

/// A card's network, from its first digits (for its mark, its length and its security code's).
enum CardBrand: String {
  case visa, mastercard, amex, discover, other

  init(_ digits: String) {
    func prefix(_ n: Int) -> Int { Int(digits.prefix(n)) ?? -1 }
    if digits.hasPrefix("4") { self = .visa }
    else if (51...55).contains(prefix(2)) || (2221...2720).contains(prefix(4)) { self = .mastercard }
    else if digits.hasPrefix("34") || digits.hasPrefix("37") { self = .amex }
    else if digits.hasPrefix("6011") || digits.hasPrefix("65") || (644...649).contains(prefix(3)) { self = .discover }
    else { self = .other }
  }

  var mark: Mark? { Mark(rawValue: rawValue) }
  var cvcLength: Int { self == .amex ? 4 : 3 }
  var maxDigits: Int { self == .amex ? 15 : 19 }

  func validLength(_ n: Int) -> Bool {
    switch self {
    case .visa: return [13, 16, 19].contains(n)
    case .mastercard: return n == 16
    case .amex: return n == 15
    case .discover: return (16...19).contains(n)
    case .other: return (12...19).contains(n)
    }
  }
}

/// The card checks the web checkout's card fields make, in its words.
enum CardCheck {
  static let numberIncomplete = "Your card number is incomplete."
  static let numberInvalid = "Your card number is invalid."
  static let expiryIncomplete = "Your card’s expiration date is incomplete."
  static let expiryPast = "Your card’s expiration date is in the past."
  static let cvcIncomplete = "Your card’s security code is incomplete."

  static func digits(_ s: String) -> String { s.filter { $0.isASCII && $0.isNumber } }

  static func luhn(_ digits: String) -> Bool {
    var sum = 0
    for (i, ch) in digits.reversed().enumerated() {
      guard var d = ch.wholeNumberValue else { return false }
      if i % 2 == 1 { d *= 2; if d > 9 { d -= 9 } }
      sum += d
    }
    return !digits.isEmpty && sum % 10 == 0
  }

  /// "4242424242424242" → "4242 4242 4242 4242" (American Express: 4 6 5).
  static func formatNumber(_ raw: String) -> String {
    let d = digits(raw)
    let brand = CardBrand(d)
    let groups = brand == .amex ? [4, 6, 5] : [4, 4, 4, 4, 3]
    var out: [String] = []
    var rest = Substring(d.prefix(brand.maxDigits))
    for g in groups where !rest.isEmpty {
      out.append(String(rest.prefix(g)))
      rest = rest.dropFirst(g)
    }
    return out.joined(separator: " ")
  }

  /// "1228" → "12 / 28"; a first digit above 1 is a month on its own ("4" → "04 / ").
  static func formatExpiry(_ raw: String) -> String {
    var d = digits(raw)
    if d.count == 1, let first = d.first?.wholeNumberValue, first > 1 { d = "0" + d }
    d = String(d.prefix(4))
    return d.count > 2 ? "\(d.prefix(2)) / \(d.dropFirst(2))" : d
  }

  /// The month and the four-digit year, or nil while incomplete or not a month.
  static func expiry(_ text: String) -> (month: Int, year: Int)? {
    let d = digits(text)
    guard d.count == 4, let month = Int(d.prefix(2)), let yy = Int(d.suffix(2)), (1...12).contains(month) else { return nil }
    return (month, 2000 + yy)
  }

  static func expired(month: Int, year: Int, now: Date = Date()) -> Bool {
    let c = Calendar(identifier: .gregorian).dateComponents([.year, .month], from: now)
    guard let y = c.year, let m = c.month else { return false }
    return year < y || (year == y && month < m)
  }

  /// What is wrong with the card, or nil.
  static func problem(number: String, expiry: String, cvc: String, now: Date = Date()) -> String? {
    let d = digits(number)
    let brand = CardBrand(d)
    if !brand.validLength(d.count) { return d.count < (brand == .amex ? 15 : 13) ? numberIncomplete : (luhn(d) ? numberIncomplete : numberInvalid) }
    if !luhn(d) { return numberInvalid }
    guard let e = self.expiry(expiry) else { return expiryIncomplete }
    if expired(month: e.month, year: e.year, now: now) { return expiryPast }
    if digits(cvc).count != brand.cvcLength { return cvcIncomplete }
    return nil
  }
}

/// The card and who pays, for one press of Pay. Its number and security code are dropped once encrypted (`wipe`);
/// never printed.
final class VaultEntry: CustomStringConvertible, CustomDebugStringConvertible {
  private(set) var number: String
  let expMonth: Int
  let expYear: Int
  private(set) var cvc: String
  let billing: VaultBilling
  let last4: String
  let brand: Mark?

  init(number: String, expMonth: Int, expYear: Int, cvc: String, billing: VaultBilling) {
    self.number = number
    self.expMonth = expMonth
    self.expYear = expYear
    self.cvc = cvc
    self.billing = billing
    last4 = String(number.suffix(4))
    brand = CardBrand(number).mark
  }

  /// The card in the clear is no longer needed (encrypted, or not sent).
  func wipe() {
    number = ""
    cvc = ""
  }

  var description: String { "VaultEntry(•••• \(last4))" }
  var debugDescription: String { description }
}

// MARK: - Encryption

/// Encrypts one card value for the card vault (a protocol so the session's tests can answer it).
@MainActor
protocol CardEncrypter {
  func encrypt(_ value: String, ids: CardFieldIds) async throws -> String
}

struct NotEncrypted: Error {}

/// The card vault's own SDK, one instance per app id (the merchant's own use of the vault's shared instance untouched).
@MainActor
final class VaultEncrypter: CardEncrypter {
  private var instances: [String: Evervault] = [:]

  func encrypt(_ value: String, ids: CardFieldIds) async throws -> String {
    let key = "\(ids.teamId):\(ids.appId)"
    let vault = instances[key] ?? Evervault(teamId: ids.teamId, appId: ids.appId)
    instances[key] = vault
    guard let out = try await vault.encrypt(value) as? String, out.hasPrefix("ev:") else { throw NotEncrypted() }
    return out
  }
}

/// The dev stand-in for the card vault, mirroring the web checkout's `fakeCardEngineOn` (vezmo-user
/// `components/gateways/cardEngine.ts`). While the dev API's fakes are open it hands out the fakes' card fields
/// (`teamId` "team_fake"), and its fake vault takes only the shared test cards (API `fakes/test-cards.ts`), each as
/// `ev:test:<token>`; the vault's own SDK can't encrypt for those ids. Only against a dev API host. Anywhere else, and for
/// any other card number, it refuses, so nothing is sent. Never a card number or security code in the clear.
struct DevStandIn: CardEncrypter {
  static let teamId = "team_fake"
  /// The API host the session talks to.
  let host: String?

  static func isDevHost(_ host: String?) -> Bool {
    guard let host = host?.lowercased() else { return false }
    return ["localhost", "127.0.0.1", "10.0.2.2"].contains(host) || host.hasSuffix(".dev.vezmo.com")
  }

  func encrypt(_ value: String, ids: CardFieldIds) async throws -> String {
    guard ids.teamId == Self.teamId, Self.isDevHost(host) else { throw NotEncrypted() }
    if let token = devTestCards[value] { return "ev:test:\(token)" }
    // A security code (3 or 4 digits): the fakes take any `ev:test:` one, so its digits never leave the phone.
    if (3...4).contains(value.count), value.allSatisfy({ ("0"..."9").contains($0) }) { return "ev:test:cvc" }
    throw NotEncrypted()
  }
}

/// The shared test cards (API `fakes/test-cards.ts`, as the web's stand-in): number → token. Dev only.
private let devTestCards: [String: String] = [
  "4242424242424242": "visa_ok", "4000000000000002": "visa_generic", "4000000000009995": "visa_funds",
  "4000000000009987": "visa_lost", "4000000000009979": "visa_stolen", "4000000000000069": "visa_expired",
  "4000000000000127": "visa_cvc", "4000000000000119": "visa_processing", "4100000000000019": "visa_risk",
  "4000002760003184": "visa_3ds", "4000008400001629": "visa_3ds_then_lost", "4000000000003220": "visa_auth_required",
  "4000000000000077": "visa_timeout", "4000000000000085": "visa_inflight", "4000000000000093": "visa_late",
  "4000000000000150": "visa_late_while_live", "4000000000000101": "visa_5xx", "4000000000000135": "relay_proxy_error",
  "4000000000000168": "relay_proxy_error_charged", "4000000000000143": "relay_timeout",
  "4000000000000176": "whop_key_mismatch", "4000000000000184": "whop_non_redirect_action",
  "4000002500003155": "whop_3ds_full_page", "4000000000003063": "sim_3ds_reject", "4000000000000192": "sim_late_fees",
  "4000000000000200": "whop_3ds_not_enrolled", "5555555555554444": "mc_ok", "378282246310005": "amex_ok",
]

// MARK: - The bank's step

enum BankStepOutcome {
  /// The bank's page sent the buyer back (Vezmo is asked how it went).
  case done
  /// The buyer closed it.
  case closed
}

/// Opens the bank's page (3D Secure) in the sheet's web view.
@MainActor
protocol BankStepPort: AnyObject {
  func openBankStep(_ url: URL, again: Bool) async -> BankStepOutcome
  func closeBankStep()
}

/// Where a bank step ends: Vezmo's return page (`…/pay/return`).
func isBankStepReturn(_ url: URL?) -> Bool {
  guard let url, url.scheme?.lowercased() == "https" else { return false }
  let path = url.path.hasSuffix("/") ? String(url.path.dropLast()) : url.path
  return path.hasSuffix("/pay/return")
}

/// The bank's page, full screen over the sheet: our bar (what it is, and Close), the page below. Ends on Vezmo's return
/// page or Close.
@MainActor
final class BankStepController: UIViewController, WKNavigationDelegate, WKUIDelegate {
  private let url: URL
  private let again: Bool
  private let look: Look
  private var onEnd: ((BankStepOutcome) -> Void)?
  private let web = WKWebView(frame: .zero, configuration: {
    let c = WKWebViewConfiguration()
    // Nothing kept between bank steps.
    c.websiteDataStore = .nonPersistent()
    return c
  }())
  private let spinner = UIActivityIndicatorView(style: .medium)
  private var urlWatch: NSKeyValueObservation?

  init(url: URL, again: Bool, look: Look, onEnd: @escaping (BankStepOutcome) -> Void) {
    self.url = url
    self.again = again
    self.look = look
    self.onEnd = onEnd
    super.init(nibName: nil, bundle: nil)
    modalPresentationStyle = .fullScreen
    isModalInPresentation = true
  }

  @available(*, unavailable)
  required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

  override func viewDidLoad() {
    super.viewDidLoad()
    view.backgroundColor = look.p.surface
    let bar = UIHostingController(rootView: BankStepBar(again: again, look: look) { [weak self] in self?.end(.closed) })
    bar.view.backgroundColor = look.p.surface
    addChild(bar)
    [bar.view, web, spinner].forEach {
      $0.translatesAutoresizingMaskIntoConstraints = false
      view.addSubview($0)
    }
    bar.didMove(toParent: self)
    web.navigationDelegate = self
    web.uiDelegate = self
    web.accessibilityIdentifier = "vezmo-bank-step"
    spinner.color = look.p.ink3
    spinner.startAnimating()
    NSLayoutConstraint.activate([
      bar.view.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor),
      bar.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
      bar.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
      web.topAnchor.constraint(equalTo: bar.view.bottomAnchor),
      web.leadingAnchor.constraint(equalTo: view.leadingAnchor),
      web.trailingAnchor.constraint(equalTo: view.trailingAnchor),
      web.bottomAnchor.constraint(equalTo: view.bottomAnchor),
      spinner.centerXAnchor.constraint(equalTo: web.centerXAnchor),
      spinner.centerYAnchor.constraint(equalTo: web.centerYAnchor),
    ])
    // A page that moves on by script (history, a frame) still lands here.
    urlWatch = web.observe(\.url, options: [.new]) { [weak self] web, _ in
      let url = web.url
      Task { @MainActor in self?.check(url) }
    }
    web.load(URLRequest(url: url))
  }

  /// Ends once (the page's return, Close, or the sheet deciding first).
  func end(_ outcome: BankStepOutcome) {
    guard let onEnd else { return }
    self.onEnd = nil
    urlWatch = nil
    web.stopLoading()
    web.navigationDelegate = nil
    // Never left waiting: a page that isn't showing (it couldn't be presented, or is already gone) ends at once.
    guard presentingViewController != nil else { return onEnd(outcome) }
    dismiss(animated: true) { onEnd(outcome) }
  }

  /// The page reached Vezmo's return page (a link, a form or a redirect): the step is over.
  private func check(_ url: URL?) {
    if isBankStepReturn(url) { end(.done) }
  }

  func webView(_ webView: WKWebView, didStartProvisionalNavigation navigation: WKNavigation!) { check(webView.url) }
  func webView(_ webView: WKWebView, didReceiveServerRedirectForProvisionalNavigation navigation: WKNavigation!) { check(webView.url) }
  func webView(_ webView: WKWebView, didCommit navigation: WKNavigation!) { check(webView.url) }
  func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) { spinner.stopAnimating() }
  func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) { spinner.stopAnimating() }
  func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) { spinner.stopAnimating() }

  /// A page that opens a new window opens it here.
  func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
    if action.targetFrame == nil { webView.load(action.request) }
    return nil
  }
}

/// The bank step's bar: what it is and Close (the web checkout's words).
private struct BankStepBar: View {
  let again: Bool
  let look: Look
  let close: () -> Void

  var body: some View {
    let p = look.p
    HStack(alignment: .top, spacing: 12) {
      VStack(alignment: .leading, spacing: 2) {
        Text("Confirm with your bank").font(look.font(17, .semibold)).foregroundColor(look.c(p.ink))
          .accessibilityAddTraits(.isHeader)
        Text(again ? "Your bank asked to confirm this payment once more." : "Your bank wants to confirm this payment. Follow the steps below.")
          .font(look.font(13)).foregroundColor(look.c(p.ink3))
          .fixedSize(horizontal: false, vertical: true)
      }
      Spacer(minLength: 0)
      Button(action: close) {
        Cross(color: look.c(p.ink2), size: 11)
          .frame(width: 30, height: 30)
          .background(Circle().fill(look.c(p.fill)))
      }
      .buttonStyle(.plain)
      .accessibilityLabel("Close")
      .accessibilityIdentifier("vezmo-bank-step-close")
    }
    .padding(.horizontal, 20)
    .padding(.vertical, 12)
    .overlay(alignment: .bottom) { Rectangle().fill(look.c(p.line)).frame(height: look.hairline) }
  }
}

// MARK: - The form

/// The card and who pays, as the buyer types them. Name, email, country and postal code are asked only when the
/// session doesn't have them; the session's own are sent otherwise (a subscription's pay takes no fallback).
@MainActor
final class VaultFormModel: ObservableObject {
  @Published var number = ""
  @Published var expiry = ""
  @Published var cvc = ""
  @Published var name = ""
  @Published var email = ""
  @Published var country = ""
  @Published var postalCode = ""
  /// The buyer pressed Pay once: problems show from now on.
  @Published var tried = false
  private(set) var askName = false
  private(set) var askEmail = false
  private(set) var askAddress = false
  /// What the session already says about who pays.
  private var known = VaultBilling()
  private var seeded = false

  func seed(_ config: CheckoutConfig, region: String? = Locale.current.regionCode) {
    guard !seeded else { return }
    seeded = true
    let subscription = config.subscription != nil
    askName = (config.customerName ?? "").trimmed.isEmpty
    askEmail = (config.customerEmail ?? "").trimmed.isEmpty
    let address = config.customerAddress
    askAddress = subscription || (address?.country ?? "").trimmed.isEmpty || (address?.postalCode ?? "").trimmed.isEmpty
    country = (address?.country ?? "").trimmed.uppercased().nonEmpty ?? (region ?? "US").uppercased()
    postalCode = (address?.postalCode ?? "").trimmed
    known = VaultBilling(
      name: (config.customerName ?? "").trimmed.nonEmpty,
      email: (config.customerEmail ?? "").trimmed.nonEmpty,
      postalCode: postalCode.nonEmpty,
      country: country.nonEmpty
    )
  }

  var brand: CardBrand { CardBrand(CardCheck.digits(number)) }

  func problem(now: Date = Date()) -> String? {
    if let card = CardCheck.problem(number: number, expiry: expiry, cvc: cvc, now: now) { return card }
    if askName && name.trimmed.isEmpty { return "Enter your name." }
    if askEmail && !isEmail(email.trimmed) { return "Enter your email to pay." }
    if askAddress && (country.count != 2 || postalCode.trimmed.isEmpty) {
      return "Enter the card, the name on it, your country and postal code."
    }
    return nil
  }

  /// The card to pay with, or nil (the problem shown) when something is missing.
  func entry(now: Date = Date()) -> VaultEntry? {
    tried = true
    guard problem(now: now) == nil, let e = CardCheck.expiry(expiry) else { return nil }
    return VaultEntry(
      number: CardCheck.digits(number),
      expMonth: e.month,
      expYear: e.year,
      cvc: CardCheck.digits(cvc),
      // As long as Vezmo takes them.
      billing: VaultBilling(
        name: askName ? String(name.trimmed.prefix(200)) : known.name,
        email: askEmail ? String(email.trimmed.prefix(254)) : known.email,
        postalCode: askAddress ? String(postalCode.trimmed.prefix(20)) : known.postalCode,
        country: askAddress ? country : known.country
      )
    )
  }
}

private extension String {
  var trimmed: String { trimmingCharacters(in: .whitespacesAndNewlines) }
  var nonEmpty: String? { isEmpty ? nil : self }
}

/// A card input over UIKit's text field: every change (typed, pasted, autofilled) goes through `format` here, the field
/// shows exactly what the form holds and the cursor stays after it. SwiftUI's TextField with a formatting binding didn't:
/// under fast input it showed "1230" for "12 / 30" (G10 e2e; CardInputTests), the same class as Android's cursor bug.
struct CardTextField: UIViewRepresentable {
  @Binding var text: String
  let placeholder: String
  let label: String
  let id: String
  let contentType: UITextContentType?
  let look: Look
  let format: (String) -> String

  func makeUIView(context: Context) -> UITextField {
    let field = UITextField()
    field.keyboardType = .numberPad
    field.autocorrectionType = .no
    field.spellCheckingType = .no
    field.delegate = context.coordinator
    // Autofill and anything else that sets the text without asking the delegate.
    field.addTarget(context.coordinator, action: #selector(Coordinator.changed(_:)), for: .editingChanged)
    field.setContentHuggingPriority(.defaultLow, for: .horizontal)
    field.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
    return field
  }

  func updateUIView(_ field: UITextField, context: Context) {
    context.coordinator.parent = self
    field.isEnabled = context.environment.isEnabled
    if field.text != text { field.text = text }
    let size = 16 * look.textScale
    let font = look.fontFamily.flatMap { UIFont(name: $0, size: size) } ?? .monospacedDigitSystemFont(ofSize: size, weight: .regular)
    field.font = font
    field.textColor = look.p.ink
    field.tintColor = look.p.accent
    field.attributedPlaceholder = NSAttributedString(string: placeholder, attributes: [.foregroundColor: look.p.onDisabled, .font: font])
    field.textContentType = contentType
    field.accessibilityLabel = label
    field.accessibilityIdentifier = id
  }

  func makeCoordinator() -> Coordinator { Coordinator(self) }

  final class Coordinator: NSObject, UITextFieldDelegate {
    var parent: CardTextField
    init(_ parent: CardTextField) { self.parent = parent }

    func textField(_ field: UITextField, shouldChangeCharactersIn range: NSRange, replacementString string: String) -> Bool {
      let current = field.text ?? ""
      guard let swiftRange = Range(range, in: current) else { return false }
      apply(current.replacingCharacters(in: swiftRange, with: string), to: field)
      return false
    }

    @objc func changed(_ field: UITextField) { apply(field.text ?? "", to: field) }

    private func apply(_ raw: String, to field: UITextField) {
      let formatted = parent.format(raw)
      // Set here, not left to SwiftUI: the field shows what the form holds at once (no editingChanged follows).
      if field.text != formatted { field.text = formatted }
      // ponytail: the cursor goes after the text, as Android's; an edit in the middle ends there too.
      let end = field.endOfDocument
      field.selectedTextRange = field.textRange(from: end, to: end)
      if parent.text != formatted { parent.text = formatted }
    }
  }
}

/// An email address as Vezmo takes one (so the buyer never sees the server's own check).
func isEmail(_ s: String) -> Bool {
  s.range(of: #"^[A-Za-z0-9._%+'-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}$"#, options: .regularExpression) != nil
}

/// The card fields in the sheet: number, expiry and security code in one field group (as the web checkout), then what
/// the session lacks of who pays.
struct VaultCardForm: View {
  @ObservedObject var model: VaultFormModel
  let busy: Bool
  /// The last try's problem.
  let error: String?
  let look: Look

  private static let countries: [(code: String, name: String)] = Locale.isoRegionCodes
    .compactMap { code in Locale.current.localizedString(forRegionCode: code).map { (code, $0) } }
    .sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }

  var body: some View {
    let p = look.p
    let shown = (model.tried ? model.problem() : nil) ?? error
    let shape = RoundedRectangle(cornerRadius: look.radius)
    VStack(alignment: .leading, spacing: 14) {
      VStack(alignment: .leading, spacing: 8) {
        HStack(spacing: 12) {
          Text("Card").label(look)
          Spacer(minLength: 0)
          HStack(spacing: 4) {
            BrandTile(mark: .visa, look: look)
            BrandTile(mark: .mastercard, look: look)
            BrandTile(mark: .amex, look: look)
            BrandTile(mark: .discover, look: look)
          }
          .accessibilityElement(children: .ignore)
          .accessibilityLabel("Visa, Mastercard, American Express and Discover accepted")
        }
        VStack(spacing: 0) {
          HStack(spacing: 10) {
            input("Card number", "1234 1234 1234 1234", $model.number, type: .creditCardNumber, id: "vezmo-card-number",
                  format: CardCheck.formatNumber)
            if let mark = model.brand.mark { BrandTile(mark: mark, look: look) }
          }
          .padding(.horizontal, 14)
          Rectangle().fill(look.c(p.fieldLine)).frame(height: look.hairline)
          HStack(spacing: 0) {
            input("Expiry date", "MM / YY", $model.expiry, type: nil, id: "vezmo-card-expiry", format: CardCheck.formatExpiry)
              .padding(.horizontal, 14)
            Rectangle().fill(look.c(p.fieldLine)).frame(width: look.hairline)
            input("Security code", "CVC", $model.cvc, type: nil, id: "vezmo-card-cvc") { String(CardCheck.digits($0).prefix(4)) }
              .padding(.horizontal, 14)
          }
        }
        .background(shape.fill(look.c(p.field)))
        .overlay(shape.strokeBorder(look.c(p.fieldLine), lineWidth: 1))
        .clipShape(shape)
      }
      if model.askName || model.askEmail || model.askAddress {
        VStack(alignment: .leading, spacing: 14) {
          Text("Billing details").label(look)
          if model.askName { field("Full name", "First and last name", $model.name, type: .name) }
          if model.askEmail { field("Email", "you@example.com", $model.email, type: .emailAddress, keyboard: .emailAddress) }
          if model.askAddress {
            HStack(alignment: .top, spacing: 10) {
              countryPicker
              field("Postal code", "Postal code", $model.postalCode, type: .postalCode)
            }
          }
        }
      }
      if let shown { Banner(text: shown, look: look) }
    }
    .disabled(busy)
  }

  /// One card input: digits only, formatted as typed (never logged or kept outside the field).
  private func input(
    _ label: String,
    _ placeholder: String,
    _ text: Binding<String>,
    type: UITextContentType?,
    id: String,
    format: @escaping (String) -> String
  ) -> some View {
    CardTextField(
      text: text,
      placeholder: placeholder,
      label: label,
      id: id,
      contentType: type,
      look: look,
      format: format
    )
    .frame(minHeight: 50)
  }

  private func field(
    _ label: String,
    _ placeholder: String,
    _ text: Binding<String>,
    type: UITextContentType?,
    keyboard: UIKeyboardType = .default
  ) -> some View {
    let p = look.p
    let shape = RoundedRectangle(cornerRadius: look.radius)
    return VStack(alignment: .leading, spacing: 6) {
      Text(label).label(look)
      TextField("", text: text, prompt: Text(placeholder).foregroundColor(look.c(p.onDisabled)))
        .font(look.font(16))
        .foregroundColor(look.c(p.ink))
        .textContentType(type)
        .keyboardType(keyboard)
        .autocapitalization(keyboard == .emailAddress ? .none : .words)
        .disableAutocorrection(true)
        .padding(.horizontal, 14)
        .frame(minHeight: 50)
        .background(shape.fill(look.c(p.field)))
        .overlay(shape.strokeBorder(look.c(p.fieldLine), lineWidth: 1))
        .accessibilityLabel(label)
    }
    .frame(maxWidth: .infinity, alignment: .leading)
  }

  private var countryPicker: some View {
    let p = look.p
    let shape = RoundedRectangle(cornerRadius: look.radius)
    let name = Locale.current.localizedString(forRegionCode: model.country) ?? model.country
    return VStack(alignment: .leading, spacing: 6) {
      Text("Country").label(look)
      Menu {
        Picker("Country", selection: $model.country) {
          ForEach(Self.countries, id: \.code) { Text($0.name).tag($0.code) }
        }
      } label: {
        HStack {
          Text(name).font(look.font(16)).foregroundColor(look.c(p.ink)).lineLimit(1)
          Spacer(minLength: 0)
          Chevron(color: look.c(p.ink3))
        }
        .padding(.horizontal, 14)
        .frame(minHeight: 50)
        .background(shape.fill(look.c(p.field)))
        .overlay(shape.strokeBorder(look.c(p.fieldLine), lineWidth: 1))
      }
      .accessibilityLabel("Country, \(name)")
    }
    .frame(maxWidth: .infinity, alignment: .leading)
  }
}

/// A small down chevron (drawn, so the app bundles nothing).
private struct Chevron: View {
  let color: Color

  var body: some View {
    Path { path in
      path.move(to: CGPoint(x: 1, y: 1))
      path.addLine(to: CGPoint(x: 5, y: 5))
      path.addLine(to: CGPoint(x: 9, y: 1))
    }
    .stroke(color, style: StrokeStyle(lineWidth: 1.6, lineCap: .round, lineJoin: .round))
    .frame(width: 10, height: 6)
    .accessibilityHidden(true)
  }
}
