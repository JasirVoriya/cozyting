import CozyTingCoreKit
import Foundation
import SwiftUI
import Testing
@testable import CozyTingDesignKit

@Suite("M8 Trilingual i18n & Brand Decoupling Tests")
struct LocalizationM8Tests {
    @Test("Every L10nKey has non-empty zh-CN, en, and ja translations")
    func completeTrilingualCoverage() {
        #expect(!L10nKey.allCases.isEmpty)
        for key in L10nKey.allCases {
            let zh = CozyTingL10n.zhCN[key] ?? ""
            let en = CozyTingL10n.en[key] ?? ""
            let ja = CozyTingL10n.ja[key] ?? ""
            #expect(!zh.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, "Missing zh-CN for \(key.rawValue)")
            #expect(!en.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, "Missing en for \(key.rawValue)")
            #expect(!ja.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, "Missing ja for \(key.rawValue)")
        }
    }

    @Test("System locale resolution maps zh / en / ja accurately and decouples brand vs MiPlay")
    func localeResolutionAndBrandDecoupling() {
        #expect(CozyTingL10n.resolve(.zhCN) == .zhCN)
        #expect(CozyTingL10n.resolve(.en) == .en)
        #expect(CozyTingL10n.resolve(.ja) == .ja)
        #expect(CozyTingL10n.resolve(.system, systemLocale: Locale(identifier: "zh-Hans-CN")) == .zhCN)
        #expect(CozyTingL10n.resolve(.system, systemLocale: Locale(identifier: "ja-JP")) == .ja)
        #expect(CozyTingL10n.resolve(.system, systemLocale: Locale(identifier: "en-US")) == .en)
        #expect(CozyTingL10n.resolve(.system, systemLocale: Locale(identifier: "fr-FR")) == .en)

        #expect(CozyTingL10n.text(.aboutTitle, language: .zhCN) == "关于窝爱听")
        #expect(CozyTingL10n.text(.aboutTitle, language: .en) == "About CozyTing")
        #expect(CozyTingL10n.text(.aboutTitle, language: .ja) == "CozyTing について")
        #expect(CozyTingL10n.text(.settingsShowAllSub, language: .zhCN).contains("MiPlay"))
        #expect(CozyTingL10n.text(.settingsShowAllSub, language: .en).contains("MiPlay"))
        #expect(CozyTingL10n.text(.settingsShowAllSub, language: .ja).contains("MiPlay"))
    }

    @Test("Round 1 contract keys format arguments and decouple English/Japanese from Chinese")
    func roundOneContractKeysAndDownloadErrorMapping() {
        #expect(CozyTingL10n.format(.errRejectProtocolUnsupported, language: .en, "DLNA").contains("DLNA"))
        #expect(CozyTingL10n.format(.updateDownloadErrHttp, language: .zhCN, 404).contains("404"))
        #expect(CozyTingL10n.format(.updateDownloadErrHttp, language: .ja, 502).contains("502"))

        let httpMsg = CozyUpdateDetailSheetView.localizedDownloadErrorMessage(
            for: DMGDownloadError.httpStatus(503),
            language: .en
        )
        #expect(httpMsg.contains("503"))
        #expect(!httpMsg.contains("httpStatus"))

        let checksumMsg = CozyUpdateDetailSheetView.localizedDownloadErrorMessage(
            for: DMGDownloadError.checksumMismatch(expected: "a", actual: "b"),
            language: .ja
        )
        #expect(checksumMsg.contains("SHA-256"))

        let secMsg = CozyUpdateDetailSheetView.localizedDownloadErrorMessage(
            for: UpdateTransportError.nonHTTPSURL("http://example.com"),
            language: .zhCN
        )
        #expect(secMsg.contains("HTTPS"))

        let fileMsg = CozyUpdateDetailSheetView.localizedDownloadErrorMessage(
            for: DMGDownloadError.fileWriteFailed("disk full"),
            language: .en
        )
        #expect(!fileMsg.contains("disk full"))
        #expect(!fileMsg.isEmpty)
    }

    @Test("Official QQ user group constants and trilingual copy align across zh-CN, en, and ja")
    func qqGroupCommunityConstantsAndLocalization() {
        #expect(UpdateConfig.qqGroupName == "窝爱听·CozyTing用户群")
        #expect(UpdateConfig.qqGroupId == "1135143212")
        #expect(UpdateConfig.qqGroupJoinURL.absoluteString == "https://qm.qq.com/q/QzzN3p3neC")
        #expect(UpdateConfig.qqGroupVerifyAnswer == "窝爱听")
        #expect(UpdateConfig.isAllowedHTTPSURL(UpdateConfig.qqGroupJoinURL))

        for lang in [AppLanguage.zhCN, .en, .ja] {
            let sub = CozyTingL10n.text(.aboutQqGroupSub, language: lang)
            let aboutSub = CozyTingL10n.text(.aboutQqGroupAboutSub, language: lang)
            let idLine = CozyTingL10n.format(.qqGroupIdLine, language: lang, UpdateConfig.qqGroupId)
            let verifyTip = CozyTingL10n.format(.qqGroupVerifyTip, language: lang, UpdateConfig.qqGroupVerifyAnswer)
            let copyBtn = CozyTingL10n.format(.qqGroupBtnCopyId, language: lang, UpdateConfig.qqGroupId)
            let copiedToast = CozyTingL10n.format(
                .qqGroupCopiedToast,
                language: lang,
                UpdateConfig.qqGroupId,
                UpdateConfig.qqGroupVerifyAnswer
            )
            let fallbackToast = CozyTingL10n.format(.qqGroupJoinFallbackToast, language: lang, UpdateConfig.qqGroupId)
            let feedbackHint = CozyTingL10n.text(.feedbackQqGroupHint, language: lang)
            let receiptNote = CozyTingL10n.text(.feedbackSuccessQqReceiptNote, language: lang)

            #expect(sub.contains(UpdateConfig.qqGroupId))
            #expect(aboutSub.contains(UpdateConfig.qqGroupId))
            #expect(idLine.contains(UpdateConfig.qqGroupId))
            #expect(verifyTip.contains(UpdateConfig.qqGroupVerifyAnswer))
            #expect(copyBtn.contains(UpdateConfig.qqGroupId))
            #expect(copiedToast.contains(UpdateConfig.qqGroupId))
            #expect(copiedToast.contains(UpdateConfig.qqGroupVerifyAnswer))
            #expect(fallbackToast.contains(UpdateConfig.qqGroupId))
            #expect(feedbackHint.contains(UpdateConfig.qqGroupId))
            #expect(receiptNote.contains(UpdateConfig.qqGroupId))
        }

        let planAKeys: [L10nKey] = [
            .qqGroupHomeNudgeText,
            .qqGroupHomeNudgeCta,
            .qqGroupHomeNudgeDismissCd,
            .qqGroupHelpShortLink,
            .qqGroupHelpCompatLink,
            .qqGroupEmptySpeakersHint,
            .feedbackSuccessQqReceiptNote,
            .feedbackSuccessViewIssue,
            .updateDialogQqGroupLink,
        ]
        for key in planAKeys {
            let values = Set([AppLanguage.zhCN, .en, .ja].map { CozyTingL10n.text(key, language: $0) })
            #expect(values.count == 3, "Expected 3 distinct translations for \(key.rawValue)")
        }
    }

    @Test("CozyQQGroupSheetView interaction helper marks preferences dismissed and invokes callback")
    @MainActor
    func qqGroupInteractionMarksNudgeDismissed() {
        let suiteName = "com.cozyting.tests.qqsheet.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName)!
        defaults.removePersistentDomain(forName: suiteName)
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let store = PreferencesStore(userDefaults: defaults)
        #expect(store.qqGroupNudgeDismissed == false)

        var callbackCalled = false
        CozyQQGroupSheetView.markInteracted(preferences: store) {
            callbackCalled = true
        }
        #expect(store.qqGroupNudgeDismissed == true)
        #expect(callbackCalled == true)
    }

    @Test("CozyQQGroupSheetView, CozyAboutView, CozyFeedbackSheetView, and CozyUpdateDetailSheetView initialize cleanly with Plan A hooks")
    @MainActor
    func qqGroupViewsInitializeCleanly() {
        let palette = DesignTokens.ThemePalette.palette(for: .dark)
        _ = CozyQQGroupSheetView(
            language: .zhCN,
            palette: palette,
            qrImage: nil,
            onOpenJoinURL: { true },
            onSaveQR: {},
            onUserInteraction: {},
            onClose: {}
        )
        _ = CozyAboutView(
            appVersion: "0.9.14",
            language: .en,
            palette: palette,
            updateStatusText: "Up to date",
            hasUpdateAvailable: false,
            isCheckingUpdates: false,
            betaChannelEnabled: false,
            sponsorEntryEnabled: true,
            qqGroupQRImage: nil,
            onCheckUpdates: {},
            onToggleBetaChannel: { _ in },
            onOpenReleases: {},
            onOpenQQGroupJoinURL: { true },
            onSaveQQGroupQR: {},
            onQQGroupInteraction: {},
            onClose: {}
        )
        _ = CozyFeedbackSheetView(
            language: .ja,
            palette: palette,
            appVersion: "0.9.14",
            logManager: nil,
            initialReceipt: CozyFeedbackSheetView.SubmittedReceipt(
                issueNumber: 142,
                issueURL: URL(string: "https://github.com/JasirVoriya/cozyting/issues/142")
            ),
            onClose: {},
            onOpenIssueURL: nil,
            onOpenQQGroup: {}
        )
        let decisionJSON = """
        {
          "status": "update_available",
          "current_version": "0.9.13",
          "latest_tag": "v0.9.14",
          "latest_version": "0.9.14",
          "is_prerelease": false,
          "published_at": "2026-12-25T00:00:00Z",
          "release_notes": "### Added\\n- QQ group guidance",
          "notes_is_fallback": false,
          "changelog_entries": [],
          "versions_behind": 1,
          "changelog_truncated": false,
          "release_url": "https://github.com/JasirVoriya/cozyting/releases/tag/v0.9.14",
          "asset_name": "CozyTing-v0.9.14.dmg",
          "download_url": "https://github.com/JasirVoriya/cozyting/releases/download/v0.9.14/CozyTing-v0.9.14.dmg",
          "asset_size_bytes": 5000000,
          "sha256": "",
          "sha256sums_url": "",
          "installable": true,
          "error": "",
          "error_code": "",
          "error_detail": ""
        }
        """
        let decision = try! JSONDecoder().decode(UpdateDecision.self, from: Data(decisionJSON.utf8))
        _ = CozyUpdateDetailSheetView(
            decision: decision,
            language: .zhCN,
            palette: palette,
            onOpenReleasePage: { _ in },
            onOpenDownloadedDMG: { _ in },
            onSkipVersion: {},
            onDismiss: {},
            onOpenQQGroup: {}
        )
    }
}
