import XCTest

@MainActor
final class PresetUITests: XCTestCase {
    private lazy var app = XCUIApplication()
    private let alternateToken = "remote.jp.suica.text.png"
    private var open: XCUIElement { app.buttons["qa.open"] }
    private var field: XCUIElement { app.textFields["card-face.search"] }
    private var clear: XCUIElement { app.buttons["card-face.search.clear"] }
    private var keyboard: XCUIElement { app.keyboards.firstMatch }
    private var color: XCUIElement { app.buttons["card-face.color"] }
    private var suica: XCUIElement { app.buttons["card-face.preset.remote.jp.suica.default.png"] }
    private var alternate: XCUIElement { app.buttons["card-face.preset.\(alternateToken)"] }
    private var empty: XCUIElement {
        app.descendants(matching: .any).matching(identifier: "card-face.search.empty").firstMatch
    }

    private func capture(_ name: String) {
        let shot = XCTAttachment(data: app.screenshot().pngRepresentation, uniformTypeIdentifier: "public.png")
        shot.name = "presetQA-\(name).png"
        shot.lifetime = .keepAlways
        add(shot)
    }

    private func tab(_ name: String) {
        let id = app.buttons["card-face.tab.\(name.lowercased())"]
        // UISegmentedControl can expose only the translated segment label.
        let segment = id.exists ? id : app.segmentedControls.buttons[name]
        XCTAssertTrue(segment.waitForExistence(timeout: 5))
        segment.tap()
    }

    private func showPresets() {
        XCTAssertTrue(open.waitForExistence(timeout: 15))
        open.tap()
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        XCTAssertTrue(color.waitForExistence(timeout: 5))
        XCTAssertTrue(suica.waitForExistence(timeout: 5))
        XCTAssertTrue(alternate.waitForExistence(timeout: 5))
        XCTAssertFalse(keyboard.exists, "Opening the sheet must not focus search")
        XCTAssertFalse(clear.exists)
        XCTAssertFalse(empty.exists)
    }

    private func checkSuicaResults() {
        XCTAssertTrue(clear.waitForExistence(timeout: 5))
        XCTAssertEqual((field.value as? String)?.lowercased(), "suica")
        XCTAssertTrue(suica.waitForExistence(timeout: 5))
        XCTAssertTrue(alternate.waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["card-face.preset.remote.jp.pasmo.default.png"].exists)
        XCTAssertFalse(app.buttons["card-face.preset.ezl"].exists)
        XCTAssertFalse(empty.exists)
    }

    private func filterByName() {
        continueAfterFailure = false
        app.launchArguments = ["-AppleLanguages", "(en)", "-AppleLocale", "en_US"]
        app.launch()
        addTeardownBlock { [weak self] in
            await MainActor.run {
                if let self, (self.testRun?.failureCount ?? 0) > 0, self.app.state == .runningForeground {
                    self.capture("99-failure")
                }
            }
        }
        showPresets()
        capture("01-open")
        field.tap()
        XCTAssertTrue(keyboard.waitForExistence(timeout: 10))
        field.typeText("suica")
        checkSuicaResults()
        capture("02-filtered")
    }

    func testTablet() {
        filterByName()
    }

    func testCompact() {
        filterByName()
        tab("Gallery")
        XCTAssertTrue(field.waitForNonExistence(timeout: 5))
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5))
        XCTAssertTrue(app.buttons["card-face.import"].waitForExistence(timeout: 5))
        capture("03-gallery")
        tab("Presets")
        XCTAssertTrue(field.waitForExistence(timeout: 5))
        checkSuicaResults()
        capture("04-retained")

        field.tap()
        XCTAssertTrue(keyboard.waitForExistence(timeout: 10))
        clear.tap()
        XCTAssertTrue(clear.waitForNonExistence(timeout: 5))
        XCTAssertTrue(color.waitForExistence(timeout: 5))
        XCTAssertTrue(suica.waitForExistence(timeout: 5))
        XCTAssertFalse(empty.exists)
        capture("05-cleared")

        if !keyboard.exists { field.tap() }
        field.typeText("zzzz")
        XCTAssertTrue(empty.waitForExistence(timeout: 5))
        XCTAssertFalse(suica.exists)
        XCTAssertFalse(alternate.exists)
        capture("06-empty")
        clear.tap()
        XCTAssertTrue(empty.waitForNonExistence(timeout: 5))
        XCTAssertTrue(color.waitForExistence(timeout: 5))

        if !keyboard.exists { field.tap() }
        field.typeText("text")
        XCTAssertTrue(suica.waitForNonExistence(timeout: 5))
        XCTAssertTrue(alternate.waitForExistence(timeout: 5))
        alternate.tap()
        XCTAssertTrue(alternate.isSelected)
        capture("07-selected")
        app.buttons["card-face.done"].tap()
        XCTAssertTrue(field.waitForNonExistence(timeout: 5))
        XCTAssertTrue(open.waitForExistence(timeout: 5))
        XCTAssertEqual(open.value as? String, alternateToken, "The wallet must store the chosen alternate")
        showPresets()
        XCTAssertTrue(alternate.isSelected)
        XCTAssertFalse(suica.isSelected)
        capture("08-reopened")
    }

    func testAdultDesignTitles() {
        continueAfterFailure = false
        app.launchArguments = ["-AppleLanguages", "(en)", "-AppleLocale", "en_US"]
        app.launch()
        showPresets()
        let standard = app.buttons["card-face.preset.remote.hk.octopus.default.png"]
        let lettered = app.buttons["card-face.preset.remote.hk.octopus.text.png"]
        for _ in 0..<2 {
            if standard.exists && standard.isHittable { break }
            app.scrollViews.firstMatch.swipeUp()
        }
        XCTAssertTrue(standard.waitForExistence(timeout: 5))
        XCTAssertEqual(standard.label, "Hong Kong")
        field.tap()
        XCTAssertTrue(keyboard.waitForExistence(timeout: 10))
        field.typeText("octopus adult\n")
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5))
        XCTAssertEqual(field.value as? String, "octopus adult")
        XCTAssertTrue(standard.waitForExistence(timeout: 5))
        XCTAssertTrue(lettered.waitForExistence(timeout: 5))
        XCTAssertTrue(standard.isHittable && lettered.isHittable)
        XCTAssertEqual(standard.label, "Standard Adult")
        XCTAssertEqual(lettered.label, "With text: Standard Adult")
        XCTAssertFalse(suica.exists)
        capture("09-octopus")
    }

    func testNarrowJapanesePicker() {
        continueAfterFailure = false
        app.launchArguments = ["-AppleLanguages", "(ja)", "-AppleLocale", "ja_JP"]
        app.launchEnvironment["QA_NARROW_JA"] = "1"
        app.launch()
        XCTAssertTrue(open.waitForExistence(timeout: 15))
        open.tap()
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        XCTAssertTrue(color.waitForExistence(timeout: 5))
        XCTAssertEqual(field.label, "プリセットを検索")
        XCTAssertLessThanOrEqual(field.frame.width, 320 - 32)  // Exclude outer horizontal padding.
        XCTAssertFalse(keyboard.exists)
        capture("10-japanese")
    }
}
