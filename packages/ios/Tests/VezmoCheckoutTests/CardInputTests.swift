import SwiftUI
import UIKit
import XCTest
@testable import VezmoCheckout

/// G10 e2e: under XCUITest's fast typing the iOS expiry field SHOWED "1230", not "12 / 30" (Android's fields had put
/// digits out of order the same way). What a card field shows, the text field under the sheet's form: typed key by key
/// without a run-loop turn between keys, typed slowly, and replaced in one go (paste, autofill).
@MainActor
final class CardInputTests: XCTestCase {
  private var window: UIWindow!
  private var model: VaultFormModel!

  override func setUp() async throws {
    model = VaultFormModel()
    let look = Look(p: .light, radius: 12, fontFamily: nil, dark: false, hairline: 0.5)
    window = UIWindow(frame: CGRect(x: 0, y: 0, width: 390, height: 844))
    window.rootViewController = UIHostingController(rootView: VaultCardForm(model: model, busy: false, error: nil, look: look))
    window.makeKeyAndVisible()
    settle()
  }

  override func tearDown() async throws {
    window.isHidden = true
    window = nil
  }

  private func settle(_ seconds: TimeInterval = 0.3) {
    RunLoop.main.run(until: Date().addingTimeInterval(seconds))
  }

  /// The text field whose placeholder is `placeholder`.
  private func field(_ placeholder: String) throws -> UITextField {
    func find(_ view: UIView) -> UITextField? {
      if let f = view as? UITextField, (f.attributedPlaceholder?.string ?? f.placeholder) == placeholder { return f }
      for sub in view.subviews { if let f = find(sub) { return f } }
      return nil
    }
    let f = try XCTUnwrap(find(window), "no field \(placeholder)")
    XCTAssertTrue(f.becomeFirstResponder())
    return f
  }

  func testTheExpiryShowsWhatTheFormMakesOfItTypedFast() throws {
    let f = try field("MM / YY")
    for key in "1230" { f.insertText(String(key)) }
    settle()
    XCTAssertEqual(f.text, "12 / 30")
    XCTAssertEqual(model.expiry, "12 / 30")
  }

  func testTheExpiryShowsWhatTheFormMakesOfItTypedSlowly() throws {
    let f = try field("MM / YY")
    for key in "1230" {
      f.insertText(String(key))
      settle(0.05)
    }
    XCTAssertEqual(f.text, "12 / 30")
  }

  func testTheExpiryShowsWhatTheFormMakesOfItPastedOrAutofilled() throws {
    let f = try field("MM / YY")
    let all = try XCTUnwrap(f.textRange(from: f.beginningOfDocument, to: f.endOfDocument))
    f.replace(all, withText: "1230")
    settle()
    XCTAssertEqual(f.text, "12 / 30")
    XCTAssertEqual(model.expiry, "12 / 30")
  }

  func testTheNumberShowsWhatTheFormMakesOfItTypedFast() throws {
    let f = try field("1234 1234 1234 1234")
    for key in "4242424242424242" { f.insertText(String(key)) }
    settle()
    XCTAssertEqual(f.text, "4242 4242 4242 4242")
  }
}
