import CoreLocation
import XCTest

/// Drives the real app on a device or simulator: compose a located post and find it on the timeline.
final class MosimoUITests: XCTestCase {
    override func setUp() { continueAfterFailure = false }

    private func launch() -> XCUIApplication {
        let app = XCUIApplication()
        // Keeps test posts off public relays on a fresh install (DEBUG-only hook). A lab run passes its own `-mosimo.test.*`
        // arguments instead in MOSIMO_LAB_ARGS (TEST_RUNNER_MOSIMO_LAB_ARGS for xcodebuild), e.g. a local stand-in relay.
        app.launchArguments += ProcessInfo.processInfo.environment["MOSIMO_LAB_ARGS"]?.split(separator: " ").map(String.init)
            ?? ["-mosimo.test.relays", "wss://pds.oriom.dev"]
        app.launch()
        // System prompts (Bluetooth, location, local network) on first run.
        addUIInterruptionMonitor(withDescription: "permissions") { alert in
            for label in ["許可", "Allow", "Appを使用中は許可", "Allow While Using App", "OK"] where alert.buttons[label].exists {
                alert.buttons[label].tap(); return true
            }
            return false
        }
        return app
    }

    private func shot(_ app: XCUIApplication, _ name: String) {
        let a = XCTAttachment(screenshot: app.screenshot()); a.name = name; a.lifetime = .keepAlways; add(a)
    }

    func testTabsRender() {
        let app = launch()
        XCTAssertTrue(app.tabBars.buttons["状況マップ"].waitForExistence(timeout: 10))
        shot(app, "map")
        app.tabBars.buttons["タイムライン"].tap(); shot(app, "timeline")
        app.tabBars.buttons["設定"].tap(); shot(app, "settings")
    }

    func testRelayAndClockLiveInAdvanced() {
        let app = launch()
        XCTAssertTrue(app.tabBars.buttons["設定"].waitForExistence(timeout: 10))
        app.tabBars.buttons["設定"].tap(); shot(app, "settings")
        XCTAssertFalse(app.switches["settings.relay"].exists)
        XCTAssertFalse(app.switches["端末時計を信頼"].exists)
        app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "詳細設定")).firstMatch.tap()
        XCTAssertTrue(app.switches["settings.relay"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.switches["端末時計を信頼"].exists)
        shot(app, "advanced")
    }

    func testComposeAndPublishShowsOnTimeline() {
        let app = launch()
        XCTAssertTrue(app.tabBars.buttons["状況マップ"].waitForExistence(timeout: 10))
        app.tap() // lets the interruption monitor answer pending permission alerts
        let open = app.buttons["compose.open"]
        XCTAssertTrue(open.waitForExistence(timeout: 10))
        open.tap()
        // First post on this install: agree to the terms once.
        if app.buttons["terms.agree"].waitForExistence(timeout: 3) { app.buttons["terms.agree"].tap() }
        app.buttons["category.危険"].tap()
        let detail = app.textViews["compose.detail"].exists ? app.textViews["compose.detail"] : app.textFields["compose.detail"]
        detail.tap()
        let text = "UIテスト \(Int(Date().timeIntervalSince1970) % 100000)"
        detail.typeText(text)
        shot(app, "composer")
        let send = app.buttons["compose.send"]
        if !send.isEnabled {
            // No GPS fix (e.g. simulator): pick the map centre as the post location.
            app.buttons["地図で指定"].tap()
            app.buttons["この位置にする"].tap()
        }
        XCTAssertTrue(send.waitForExistence(timeout: 5))
        send.tap()
        app.tabBars.buttons["タイムライン"].tap()
        XCTAssertTrue(app.staticTexts[text].waitForExistence(timeout: 15))
        shot(app, "timeline-after-post")
    }

    /// 「現在地を付ける」 is off by default: an endorsement sent with it off carries no origin, one sent with it on does.
    /// The posts stand at a simulated fix (Tokyo station), never the device's real position. Deleting the two targets
    /// gives each endorsement its own card, whose detail offers 「マップで見る」 only when it carries a position.
    /// The two endorsements are left behind, like the post of the test above. It posts, so it skips while a public (wss://)
    /// relay is configured: pass a local stand-in, e.g. MOSIMO_LAB_ARGS="-mosimo.test.relays ws://127.0.0.1:7447".
    func testAnnotationLocationIsOptIn() throws {
        XCUIDevice.shared.location = XCUILocation(location: CLLocation(latitude: 35.681236, longitude: 139.767125))
        let app = launch()
        XCTAssertTrue(app.tabBars.buttons["設定"].waitForExistence(timeout: 10))
        app.tabBars.buttons["設定"].tap()
        app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "詳細設定")).firstMatch.tap()
        XCTAssertTrue(app.staticTexts["オンライン搬出先リレー"].waitForExistence(timeout: 5))
        try XCTSkipIf(app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@", "wss://")).firstMatch.exists, "public relay configured; nothing is sent")
        let tag = "UIテスト \(Int(Date().timeIntervalSince1970) % 100000)"
        print("annotation test tag: \(tag)")
        for suffix in ["a", "b"] { compose(app, "\(tag)\(suffix)") }
        app.tabBars.buttons["タイムライン"].tap()
        let toggle = app.descendants(matching: .any)["annotation.location"] // a toggle, not a button, to accessibility
        for (suffix, on) in [("a", false), ("b", true)] {
            open(app, "\(tag)\(suffix)")
            XCTAssertEqual(toggle.value as? String, "オフ")
            if on { toggle.tap(); XCTAssertEqual(toggle.value as? String, "オン") }
            app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "確認した")).firstMatch.tap()
            if on { toggle.tap() } // leave the remembered switch off
            shot(app, "endorsed-\(suffix)")
            app.navigationBars.buttons.firstMatch.tap()
        }
        for suffix in ["a", "b"] {
            open(app, "\(tag)\(suffix)")
            app.buttons["削除を依頼"].tap()
            app.alerts.buttons["削除を依頼"].tap()
        }
        for (suffix, located) in [("a", false), ("b", true)] {
            open(app, "確認しました：\(tag)\(suffix)")
            XCTAssertEqual(app.buttons["マップで見る"].exists, located, suffix)
            shot(app, "endorsement-\(suffix)")
            app.navigationBars.buttons.firstMatch.tap()
        }
    }

    /// Composes a ［安全］ post at the current (simulated) fix; stops before sending unless the fix is the simulated one.
    private func compose(_ app: XCUIApplication, _ text: String) {
        app.tabBars.buttons["状況マップ"].tap()
        XCTAssertTrue(app.buttons["compose.open"].waitForExistence(timeout: 10))
        app.buttons["compose.open"].tap()
        if app.buttons["terms.agree"].waitForExistence(timeout: 3) { app.buttons["terms.agree"].tap() }
        let simulated = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@ OR label CONTAINS %@", "丸の内", "35.681")).firstMatch
        XCTAssertTrue(simulated.waitForExistence(timeout: 20), "not at the simulated fix; nothing is sent")
        app.buttons["category.安全"].tap()
        let detail = app.textViews["compose.detail"].exists ? app.textViews["compose.detail"] : app.textFields["compose.detail"]
        detail.tap()
        detail.typeText(text)
        app.buttons["compose.send"].tap()
        XCTAssertTrue(app.buttons["compose.open"].waitForExistence(timeout: 15))
    }

    /// Opens the detail of the timeline card titled [title].
    private func open(_ app: XCUIApplication, _ title: String) {
        let card = app.staticTexts[title].firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 15), title)
        card.tap()
        XCTAssertTrue(app.navigationBars["投稿"].waitForExistence(timeout: 5))
    }
}
