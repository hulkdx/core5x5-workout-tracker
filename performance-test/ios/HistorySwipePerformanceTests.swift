import XCTest

/// Native UI benchmark for the installed, optimized app, not the snapshot host.
@MainActor
final class HistorySwipePerformanceTests: XCTestCase {
    private let app = XCUIApplication(bundleIdentifier: "com.hulkdx.core5x5.performance")
    private let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
    private let settleSeconds = 0.75

    override func setUpWithError() throws {
        continueAfterFailure = false
        app.launchArguments = ["-AppleLanguages", "(en)", "-AppleLocale", "en_US"]
        app.launch()
        let allow = springboard.alerts.buttons["Allow"]
        if allow.waitForExistence(timeout: 3) { allow.tap() }
    }

    func testRevealDeleteAnimation() {
        let row = prepareHistory()
        let rowID = row.identifier
        let delete = tagged(rowID.replacingOccurrences(of: "history-workout:", with: "history-swipe-delete:"))
        let options = XCTMeasureOptions()
        options.iterationCount = 10
        options.invocationOptions = [.manuallyStart, .manuallyStop]

        measure(metrics: [XCTHitchMetric(application: app)], options: options) {
            let card = self.tagged(rowID)
            if delete.exists && delete.isEnabled {
                card.tap()
                Thread.sleep(forTimeInterval: self.settleSeconds)
            }
            XCTAssertFalse(delete.exists && delete.isEnabled, "Delete must be closed before measurement")
            let closedRight = card.frame.maxX
            XCTAssertGreaterThan(card.frame.width / 2, 70)
            let start = card.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            let end = start.withOffset(CGVector(dx: -70, dy: 0))

            self.startMeasuring()
            // 70 pt is shorter than the 88 pt action width. Measure the reveal and settling.
            start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .fast, thenHoldForDuration: 0)
            Thread.sleep(forTimeInterval: self.settleSeconds)
            self.stopMeasuring()

            XCTAssertTrue(delete.waitForExistence(timeout: 5) && delete.isEnabled, self.app.debugDescription)
            XCTAssertGreaterThanOrEqual(closedRight - card.frame.maxX, 80, "Card did not settle open")
        }
    }

    private func prepareHistory() -> XCUIElement {
        tap("tab:HISTORY", label: "History")
        let empty = app.staticTexts["No completed workouts yet. Finish a workout to see it here."]
        if empty.waitForExistence(timeout: 3) {
            tap("tab:TODAY", label: "Today")
            let resume = tagged("resume-workout")
            if resume.waitForExistence(timeout: 2) {
                resume.tap()
            } else {
                tap("start-workout", label: "Start Workout")
            }
            scrollTo(tagged("finish-workout"), fallback: app.buttons["Finish Workout"]).tap()
            scrollTo(tagged("back-to-today"), fallback: app.buttons["Back to Today"]).tap()
            tap("tab:HISTORY", label: "History")
        }
        let row = app.descendants(matching: .any)
            .matching(NSPredicate(format: "identifier BEGINSWITH %@", "history-workout:"))
            .firstMatch
        return scrollTo(row)
    }

    private func tagged(_ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func tap(_ identifier: String, label: String) {
        let element = tagged(identifier)
        if element.waitForExistence(timeout: 5) {
            element.tap()
        } else {
            let fallback = app.descendants(matching: .any).matching(NSPredicate(format: "label ==[c] %@", label)).firstMatch
            XCTAssertTrue(fallback.waitForExistence(timeout: 5), app.debugDescription)
            fallback.tap()
        }
    }

    private func scrollTo(_ element: XCUIElement, fallback: XCUIElement? = nil) -> XCUIElement {
        for _ in 0..<8 {
            if element.waitForExistence(timeout: 1), element.isHittable { return element }
            if let fallback, fallback.exists && fallback.isHittable { return fallback }
            app.swipeUp()
        }
        XCTFail("Could not locate benchmark element: \(element.debugDescription)\n\(app.debugDescription)")
        return element
    }
}
