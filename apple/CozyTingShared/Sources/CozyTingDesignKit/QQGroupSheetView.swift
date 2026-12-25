import CozyTingCoreKit
import SwiftUI

/// Cross-platform Style B Official QQ User Group sheet (`design/UI_SPEC.md` §3.4).
///
/// Strictly zero automatic network calls and zero telemetry:
/// displays static local group metadata, crisp QR code inside a white quiet-zone card,
/// auto-join verification hint, one-click join link (with clipboard fallback), and copy action.
public struct CozyQQGroupSheetView: View {
    public let language: AppLanguage
    public let palette: DesignTokens.ThemePalette
    public let qrImage: Image?
    public let onOpenJoinURL: (() -> Bool)?
    public let onSaveQR: (() -> Void)?
    public let onUserInteraction: (() -> Void)?
    public let preferences: PreferencesStore?
    public let onClose: () -> Void

    @State private var feedbackMessage: String?

    public init(
        language: AppLanguage,
        palette: DesignTokens.ThemePalette,
        qrImage: Image? = nil,
        onOpenJoinURL: (() -> Bool)? = nil,
        onSaveQR: (() -> Void)? = nil,
        onUserInteraction: (() -> Void)? = nil,
        preferences: PreferencesStore? = nil,
        onClose: @escaping () -> Void
    ) {
        self.language = language
        self.palette = palette
        self.qrImage = qrImage
        self.onOpenJoinURL = onOpenJoinURL
        self.onSaveQR = onSaveQR
        self.onUserInteraction = onUserInteraction
        self.preferences = preferences
        self.onClose = onClose
    }

    private func recordInteraction() {
        Self.markInteracted(preferences: preferences, onUserInteraction: onUserInteraction)
    }

    /// Marks the home QQ group nudge permanently dismissed after any Join / Copy / Save QR action.
    public static func markInteracted(
        preferences: PreferencesStore? = nil,
        onUserInteraction: (() -> Void)? = nil
    ) {
        preferences?.markQQGroupNudgeDismissed()
        onUserInteraction?()
    }

    private func t(_ key: L10nKey) -> String {
        CozyTingL10n.text(key, language: language)
    }

    public var body: some View {
        VStack(spacing: DesignTokens.Spacing.md) {
            HStack {
                Text(t(.qqGroupDialogTitle))
                    .font(.system(size: DesignTokens.Typography.cardTitle, weight: .bold))
                    .foregroundStyle(palette.textPrimary)
                Spacer()
                Button(action: onClose) {
                    CozyTingIconView(.close, size: 13, weight: .semibold)
                        .foregroundStyle(palette.textSecondary)
                        .frame(width: 26, height: 26)
                        .background(palette.controlSurface, in: Circle())
                }
                .buttonStyle(.plain)
                .cozyFocusEffectDisabled()
            }

            Text(t(.qqGroupDialogDesc))
                .font(.system(size: DesignTokens.Typography.caption))
                .foregroundStyle(palette.textSecondary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .fixedSize(horizontal: false, vertical: true)

            // QR Card with pure-white quiet-zone container for crisp scanning in light & dark modes
            VStack(spacing: 8) {
                if let qrImage {
                    qrImage
                        .resizable()
                        .interpolation(.high)
                        .aspectRatio(contentMode: .fit)
                        .frame(width: 160, height: 160)
                        .padding(10)
                        .background(Color.white, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                } else {
                    RoundedRectangle(cornerRadius: 12, style: .continuous)
                        .fill(Color.white)
                        .frame(width: 180, height: 180)
                        .overlay(
                            VStack(spacing: 6) {
                                CozyTingIconView(.community, size: 28, weight: .semibold)
                                    .foregroundStyle(DesignTokens.Brand.coral)
                                Text(UpdateConfig.qqGroupId)
                                    .font(.system(size: 13, weight: .bold, design: .monospaced))
                                    .foregroundStyle(DesignTokens.Brand.catInk)
                            }
                        )
                }

                Text(UpdateConfig.qqGroupName)
                    .font(.system(size: 14, weight: .bold))
                    .foregroundStyle(palette.textPrimary)

                Text(CozyTingL10n.format(.qqGroupIdLine, language: language, UpdateConfig.qqGroupId))
                    .font(.system(size: DesignTokens.Typography.caption, design: .monospaced))
                    .foregroundStyle(palette.textSecondary)

                if let onSaveQR {
                    Button {
                        recordInteraction()
                        onSaveQR()
                        feedbackMessage = t(.qqGroupSavedToast)
                    } label: {
                        Text(t(.qqGroupBtnSaveQr))
                            .font(.system(size: 11, weight: .medium))
                            .foregroundStyle(palette.accentBright)
                            .padding(.horizontal, 12)
                            .padding(.vertical, 4)
                            .background(palette.accentSoftBg, in: Capsule())
                    }
                    .buttonStyle(.plain)
                    .cozyFocusEffectDisabled()
                    .padding(.top, 2)
                }
            }
            .padding(14)
            .frame(maxWidth: .infinity)
            .background(
                palette.rowIdleBg.opacity(0.75),
                in: RoundedRectangle(cornerRadius: DesignTokens.Radii.card, style: .continuous)
            )
            .overlay(
                RoundedRectangle(cornerRadius: DesignTokens.Radii.card, style: .continuous)
                    .strokeBorder(palette.rowIdleBorder, lineWidth: 1)
            )

            // Auto-approve verification tip banner
            Text(CozyTingL10n.format(.qqGroupVerifyTip, language: language, UpdateConfig.qqGroupVerifyAnswer))
                .font(.system(size: DesignTokens.Typography.micro))
                .foregroundStyle(palette.textPrimary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 12)
                .padding(.vertical, 9)
                .background(
                    palette.accentSoftBg,
                    in: RoundedRectangle(cornerRadius: DesignTokens.Radii.control, style: .continuous)
                )
                .overlay(
                    RoundedRectangle(cornerRadius: DesignTokens.Radii.control, style: .continuous)
                        .strokeBorder(palette.panelBorder, lineWidth: 1)
                )

            // Primary & secondary actions
            VStack(spacing: 8) {
                Button {
                    recordInteraction()
                    let opened = onOpenJoinURL?() ?? false
                    if !opened {
                        PlatformAdapters.copyToPasteboard(UpdateConfig.qqGroupId)
                        feedbackMessage = CozyTingL10n.format(
                            .qqGroupJoinFallbackToast,
                            language: language,
                            UpdateConfig.qqGroupId
                        )
                    }
                } label: {
                    Text(t(.qqGroupBtnJoin))
                        .font(.system(size: 13, weight: .semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 4)
                }
                .buttonStyle(.borderedProminent)
                .tint(palette.accent)
                .cozyFocusEffectDisabled()

                Button {
                    recordInteraction()
                    PlatformAdapters.copyToPasteboard(UpdateConfig.qqGroupId)
                    feedbackMessage = CozyTingL10n.format(
                        .qqGroupCopiedToast,
                        language: language,
                        UpdateConfig.qqGroupId,
                        UpdateConfig.qqGroupVerifyAnswer
                    )
                } label: {
                    Text(CozyTingL10n.format(.qqGroupBtnCopyId, language: language, UpdateConfig.qqGroupId))
                        .font(.system(size: 13, weight: .medium))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 4)
                }
                .buttonStyle(.bordered)
                .cozyFocusEffectDisabled()
            }

            if let feedbackMessage {
                Text(feedbackMessage)
                    .font(.system(size: DesignTokens.Typography.micro, weight: .medium))
                    .foregroundStyle(palette.statusSuccess)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(DesignTokens.Spacing.lg)
        .frame(width: 400)
        .background(PlatformFrostedBackground(style: .sheet))
    }
}
