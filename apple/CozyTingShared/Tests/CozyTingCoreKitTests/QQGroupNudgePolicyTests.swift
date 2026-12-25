import Foundation
import Testing
@testable import CozyTingCoreKit

@Suite("QQGroupNudgePolicy & PreferencesStore Parity Tests")
struct QQGroupNudgePolicyTests {
    private func makeIsolatedStore() -> (PreferencesStore, UserDefaults, String) {
        let suiteName = "com.cozyting.tests.qqnudge.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defaults.removePersistentDomain(forName: suiteName)
        return (PreferencesStore(userDefaults: defaults), defaults, suiteName)
    }

    @Test("Home QQ group nudge obeys threshold, idle, update-banner exclusion, and dismissal")
    func policyEligibilityMatrix() {
        // Count < 2 -> hidden
        #expect(
            !QQGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount: 0,
                qqGroupNudgeDismissed: false,
                isCasting: false,
                hasUpdateBanner: false
            )
        )
        #expect(
            !QQGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount: 1,
                qqGroupNudgeDismissed: false,
                isCasting: false,
                hasUpdateBanner: false
            )
        )

        // Count >= 2, idle, no update banner, not dismissed -> shown
        #expect(
            QQGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount: 2,
                qqGroupNudgeDismissed: false,
                isCasting: false,
                hasUpdateBanner: false
            )
        )

        // Actively casting -> hidden
        #expect(
            !QQGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount: 4,
                qqGroupNudgeDismissed: false,
                isCasting: true,
                hasUpdateBanner: false
            )
        )

        // Update banner present -> hidden (no stacked banners)
        #expect(
            !QQGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount: 4,
                qqGroupNudgeDismissed: false,
                isCasting: false,
                hasUpdateBanner: true
            )
        )

        // Dismissed -> permanently hidden
        #expect(
            !QQGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount: 10,
                qqGroupNudgeDismissed: true,
                isCasting: false,
                hasUpdateBanner: false
            )
        )
    }

    @Test("PreferencesStore persists castSuccessCount and qqGroupNudgeDismissed cleanly")
    func preferencesStoreNudgeStateParity() {
        let (store, defaults, suite) = makeIsolatedStore()
        defer { defaults.removePersistentDomain(forName: suite) }

        #expect(store.castSuccessCount == 0)
        #expect(store.qqGroupNudgeDismissed == false)

        #expect(store.incrementCastSuccessCount() == 1)
        #expect(
            !QQGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount: store.castSuccessCount,
                qqGroupNudgeDismissed: store.qqGroupNudgeDismissed,
                isCasting: false,
                hasUpdateBanner: false
            )
        )

        #expect(store.incrementCastSuccessCount() == 2)
        #expect(store.castSuccessCount == 2)
        #expect(
            QQGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount: store.castSuccessCount,
                qqGroupNudgeDismissed: store.qqGroupNudgeDismissed,
                isCasting: false,
                hasUpdateBanner: false
            )
        )

        store.markQQGroupNudgeDismissed()
        #expect(store.qqGroupNudgeDismissed == true)
        #expect(
            !QQGroupNudgePolicy.shouldShowHomeNudge(
                castSuccessCount: store.castSuccessCount,
                qqGroupNudgeDismissed: store.qqGroupNudgeDismissed,
                isCasting: false,
                hasUpdateBanner: false
            )
        )

        // Clamp negative / huge values cleanly
        store.castSuccessCount = -5
        #expect(store.castSuccessCount == 0)
        store.castSuccessCount = PreferencesStore.maxCastSuccessCount + 99
        #expect(store.castSuccessCount == PreferencesStore.maxCastSuccessCount)
    }
}
