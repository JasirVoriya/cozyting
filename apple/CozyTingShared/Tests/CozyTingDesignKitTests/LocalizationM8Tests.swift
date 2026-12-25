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

            #expect(sub.contains(UpdateConfig.qqGroupId))
            #expect(aboutSub.contains(UpdateConfig.qqGroupId))
            #expect(idLine.contains(UpdateConfig.qqGroupId))
            #expect(verifyTip.contains(UpdateConfig.qqGroupVerifyAnswer))
            #expect(copyBtn.contains(UpdateConfig.qqGroupId))
            #expect(copiedToast.contains(UpdateConfig.qqGroupId))
            #expect(copiedToast.contains(UpdateConfig.qqGroupVerifyAnswer))
            #expect(fallbackToast.contains(UpdateConfig.qqGroupId))
            #expect(feedbackHint.contains(UpdateConfig.qqGroupId))
        }
    }

    @Test("CozyQQGroupSheetView, CozyAboutView, and CozyFeedbackSheetView initialize cleanly with QQ group hooks")
    @MainActor
    func qqGroupViewsInitializeCleanly() {
        let palette = DesignTokens.ThemePalette.palette(for: .dark)
        _ = CozyQQGroupSheetView(
            language: .zhCN,
            palette: palette,
            qrImage: nil,
            onOpenJoinURL: { true },
            onSaveQR: {},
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
            onClose: {}
        )
        _ = CozyFeedbackSheetView(
            language: .ja,
            palette: palette,
            appVersion: "0.9.14",
            logManager: nil,
            onClose: {},
            onOpenIssueURL: nil,
            onOpenQQGroup: {}
        )
    }
}
