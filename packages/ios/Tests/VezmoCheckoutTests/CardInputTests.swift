import SwiftUI
import UIKit
import XCTest
@testable import VezmoCheckout

/// G10 e2e: under XCUITest's fast typing the iOS expiry field SHOWED "1230", not "12 / 30" (Android's fields had put
/// digits out of order the same way). What a card field shows, the text field under the sheet's form, input as UIKit
/// feeds it: typed key by key without a run-loop turn between keys, typed slowly, pasted, and autofilled.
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

  /// Types `keys` as UIKit's keyboard does: the field's delegate is asked first, and the key goes in only if it agrees.
  private func type(_ keys: String, into f: UITextField, settling: TimeInterval? = nil) {
    for key in keys {
      let at = f.offset(from: f.beginningOfDocument, to: f.selectedTextRange?.start ?? f.endOfDocument)
      if f.delegate?.textField?(f, shouldChangeCharactersIn: NSRange(location: at, length: 0), replacementString: String(key)) ?? true {
        f.insertText(String(key))
      }
      if let settling { settle(settling) }
    }
  }

  /// What UIKit does after it changed the text itself: the field's editingChanged actions run. (A unit test has no app
  /// to send them through, so they are called here: what is registered for editingChanged, on its target.)
  private func editingChanged(_ f: UITextField) {
    for target in f.allTargets {
      for action in f.actions(forTarget: target, forControlEvent: .editingChanged) ?? [] {
        _ = (target as AnyObject).perform(Selector(action), with: f)
      }
    }
  }

  /// A paste over the whole field: the delegate is asked about the replacement, as UIKit does.
  private func paste(_ text: String, into f: UITextField) {
    let all = NSRange(location: 0, length: (f.text ?? "").utf16.count)
    if f.delegate?.textField?(f, shouldChangeCharactersIn: all, replacementString: text) ?? true {
      f.text = text
      editingChanged(f)
    }
  }

  func testTheExpiryShowsWhatTheFormMakesOfItTypedFast() throws {
    let f = try field("MM / YY")
    type("1230", into: f)
    settle()
    XCTAssertEqual(f.text, "12 / 30")
    XCTAssertEqual(model.expiry, "12 / 30")
  }

  func testTheExpiryShowsWhatTheFormMakesOfItTypedSlowly() throws {
    let f = try field("MM / YY")
    type("1230", into: f, settling: 0.05)
    XCTAssertEqual(f.text, "12 / 30")
    XCTAssertEqual(model.expiry, "12 / 30")
  }

  func testTheExpiryShowsWhatTheFormMakesOfItPasted() throws {
    let f = try field("MM / YY")
    paste("1230", into: f)
    settle()
    XCTAssertEqual(f.text, "12 / 30")
    XCTAssertEqual(model.expiry, "12 / 30")
  }

  func testTheExpiryShowsWhatTheFormMakesOfItAutofilled() throws {
    // Autofill sets the text without asking the delegate; the field still formats it.
    let f = try field("MM / YY")
    f.text = "1230"
    editingChanged(f)
    settle()
    XCTAssertEqual(f.text, "12 / 30")
    XCTAssertEqual(model.expiry, "12 / 30")
  }

  func testTheNumberShowsWhatTheFormMakesOfItTypedFast() throws {
    let f = try field("1234 1234 1234 1234")
    type("4242424242424242", into: f)
    settle()
    XCTAssertEqual(f.text, "4242 4242 4242 4242")
    XCTAssertEqual(model.number, "4242 4242 4242 4242")
  }
}
