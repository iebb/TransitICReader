import UIKit
import XCTest

@MainActor
final class RouteUITests: XCTestCase {
    private lazy var app = XCUIApplication()

    private func launch(_ arguments: String...) {
        continueAfterFailure = false
        app.launchArguments = ["-AppleLanguages", "(en)", "-AppleLocale", "en_US"] + arguments
        app.launch()
        let title = arguments.contains("-payments") ? "Transactions" : "Transit Activity"
        XCTAssertTrue(app.navigationBars[title].waitForExistence(timeout: 15))
    }

    private func capture(_ name: String, through lastRow: XCUIElement? = nil) throws {
        let shot = app.screenshot()
        let png: Data
        if let lastRow {
            // Keep the native summary, but exclude the report and raw record sections.
            let image = try XCTUnwrap(shot.image.cgImage)
            let scale = CGFloat(image.width) / app.frame.width
            let bounds = CGRect(x: 0, y: 0, width: CGFloat(image.width), height: lastRow.frame.maxY * scale)
            let summary = try XCTUnwrap(image.cropping(to: bounds.integral))
            png = try XCTUnwrap(UIImage(cgImage: summary).pngData())
        } else {
            png = shot.pngRepresentation
        }
        let attachment = XCTAttachment(data: png, uniformTypeIdentifier: "public.png")
        attachment.name = "routeQA-\(name).png"
        attachment.lifetime = .keepAlways
        add(attachment)
    }

    // Match within one production row. City and Route can wrap independently,
    // in which case the separator is intentionally omitted.
    private func row(_ city: String, _ route: String, fare: String) -> XCUIElement {
        let match = NSPredicate(format: "label CONTAINS %@ AND label CONTAINS %@ AND label CONTAINS %@",
                                city, "Route", route)
        let button = app.buttons.matching(match).firstMatch
        XCTAssertTrue(button.waitForExistence(timeout: 8))
        XCTAssertTrue(button.isHittable)
        XCTAssertTrue(app.frame.contains(button.frame))
        let text = button.label + " " + (button.value as? String ?? "")
        XCTAssertTrue(text.contains(fare))
        XCTAssertTrue(text.contains("¥") || text.contains("CNY"))
        XCTAssertFalse(button.label.contains("Station "))
        return button
    }

    private func checkShanghai() {
        let one = row("上海市", "国际旅游度假区1", fare: "2.50")
        let two = row("上海市", "国际旅游度假区2", fare: "2.00")
        XCTAssertLessThanOrEqual(one.frame.maxY, two.frame.minY)
        XCTAssertFalse(one.label.contains("度假区2"))
        XCTAssertFalse(two.label.contains("度假区1"))
    }

    private func detailField(_ title: String, containing expected: String) -> XCUIElement {
        let key = NSPredicate(format: "label BEGINSWITH %@", title)
        let cell = app.cells.containing(key).firstMatch
        XCTAssertTrue(cell.waitForExistence(timeout: 6))
        XCTAssertTrue(app.frame.contains(cell.frame))
        // LabeledContent may expose a single AX label/value pair or two texts.
        let parts = [cell] + cell.descendants(matching: .any).allElementsBoundByIndex
        XCTAssertTrue(parts.contains { element in
            element.label.contains(expected) || (element.value as? String)?.contains(expected) == true
        }, "Missing \(title) value: \(expected)")
        return cell
    }

    private func openDetail(_ button: XCUIElement, city: String, route: String, fare: String, name: String) throws {
        button.tap()
        let bar = app.navigationBars["Transaction Detail"]
        XCTAssertTrue(bar.waitForExistence(timeout: 8))
        // The native detail sheet can start at its medium detent.
        if bar.frame.minY > app.frame.height / 4 {
            let start = bar.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            let top = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.08))
            start.press(forDuration: 0.1, thenDragTo: top)
        }
        _ = detailField("Amount", containing: fare)
        let cityField = detailField("City", containing: city)
        let routeField = detailField("Route", containing: route)
        XCTAssertLessThanOrEqual(cityField.frame.maxY, routeField.frame.minY)
        XCTAssertFalse(app.descendants(matching: .any)["transaction.summary.terminal-city"].exists)
        try capture(name, through: routeField)
    }

    func testTransitHistory() throws {
        launch()
        checkShanghai()
        let taiyuan = row("太原市", "13", fare: "1.50")
        try capture("01-history")
        try openDetail(taiyuan, city: "太原市", route: "13", fare: "1.50", name: "03-trip")
    }

    func testCompactLargeText() throws {
        launch("-compact")
        let list = app.collectionViews.firstMatch.exists ? app.collectionViews.firstMatch : app.tables.firstMatch
        XCTAssertEqual(list.frame.width, 320, accuracy: 1)
        checkShanghai()
        let navigationBottom = app.navigationBars.firstMatch.frame.maxY
        try app.performAccessibilityAudit(for: .textClipped) { issue in
            // Limit the clipping check to the list, not system navigation chrome.
            guard let frame = issue.element?.frame else { return false }
            return frame.maxY <= navigationBottom
        }
        try capture("02-compact")
        // The shorter route may follow the two long ones below the fold.
        app.swipeUp()
        _ = row("太原市", "13", fare: "1.50")
    }

    func testLinkedPayment() throws {
        launch("-payments")
        let payment = row("上海市", "国际旅游度假区1", fare: "2.50")
        XCTAssertFalse(app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "度假区2")).firstMatch.exists)
        try capture("04-payment")
        try openDetail(payment, city: "上海市", route: "国际旅游度假区1", fare: "2.50", name: "05-linked")
    }
}
