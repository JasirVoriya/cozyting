import CozyTingCoreKit
import PhotosUI
import SwiftUI
#if os(macOS)
import AppKit
import Darwin
#elseif os(iOS)
import UIKit
#endif

/// Style B 反馈弹窗：精致设备信息卡 + 类型胶囊 + 描述 + 可选截图/日志提交。
public struct CozyFeedbackSheetView: View {
    public enum Category: String, CaseIterable, Identifiable {
        case bug
        case compatibility
        case feature
        case other

        public var id: String { rawValue }

        fileprivate var titleKey: L10nKey {
            switch self {
            case .bug: return .feedbackCatBug
            case .compatibility: return .feedbackCatCompat
            case .feature: return .feedbackCatFeature
            case .other: return .feedbackCatOther
            }
        }
    }

    public struct SubmittedReceipt: Sendable, Equatable {
        public let issueNumber: Int?
        public let issueURL: URL?

        public init(issueNumber: Int? = nil, issueURL: URL? = nil) {
            self.issueNumber = issueNumber
            self.issueURL = issueURL
        }
    }

    public let language: AppLanguage
    public let palette: DesignTokens.ThemePalette
    public let appVersion: String
    public let logManager: CozyTingLogManager?
    public let onClose: () -> Void
    public let onOpenIssueURL: ((URL) -> Void)?
    public let onOpenQQGroup: (() -> Void)?

    @State private var selected: Category = .bug
    @State private var descriptionText: String = ""
    @State private var includeLogs: Bool = true
    @State private var statusText: String?
    @State private var statusIsError: Bool = false
    @State private var submitting: Bool = false
    @State private var pickerItems: [PhotosPickerItem] = []
    @State private var shots: [SelectedShot] = []
    @State private var submittedReceipt: SubmittedReceipt?

    private let env = DeviceEnvSnapshot.capture()

    private struct SelectedShot: Identifiable {
        let id: UUID
        let preview: Data
        let media: FeedbackClient.MediaItem
    }

    public init(
        language: AppLanguage,
        palette: DesignTokens.ThemePalette,
        appVersion: String,
        logManager: CozyTingLogManager? = nil,
        initialReceipt: SubmittedReceipt? = nil,
        onClose: @escaping () -> Void,
        onOpenIssueURL: ((URL) -> Void)? = nil,
        onOpenQQGroup: (() -> Void)? = nil
    ) {
        self.language = language
        self.palette = palette
        self.appVersion = appVersion
        self.logManager = logManager
        self._submittedReceipt = State(initialValue: initialReceipt)
        self.onClose = onClose
        self.onOpenIssueURL = onOpenIssueURL
        self.onOpenQQGroup = onOpenQQGroup
    }

    private func t(_ key: L10nKey) -> String {
        CozyTingL10n.text(key, language: language)
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: DesignTokens.Spacing.md) {
            HStack {
                Text(t(.feedbackDialogTitle))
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

            if let receipt = submittedReceipt {
                successReceiptView(receipt)
            } else {
                feedbackFormContent
            }
        }
        .padding(20)
        .frame(width: 440)
        .background(palette.panelBg)
        .onChange(of: pickerItems) { newItems in
            Task { await ingestPickerItems(newItems) }
        }
    }

    @ViewBuilder
    private func successReceiptView(_ receipt: SubmittedReceipt) -> some View {
        let headline: String = {
            if let number = receipt.issueNumber {
                return CozyTingL10n.format(.feedbackSuccessNumbered, language: language, number)
            }
            return t(.feedbackSuccess)
        }()

        VStack(alignment: .leading, spacing: DesignTokens.Spacing.md) {
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 10) {
                    Image(systemName: "checkmark.circle.fill")
                        .font(.system(size: 20, weight: .semibold))
                        .foregroundStyle(palette.statusSuccess)
                    Text(headline)
                        .font(.system(size: 14.5, weight: .bold))
                        .foregroundStyle(palette.textPrimary)
                        .fixedSize(horizontal: false, vertical: true)
                }

                Text(t(.feedbackSuccessQqReceiptNote))
                    .font(.system(size: DesignTokens.Typography.caption))
                    .foregroundStyle(palette.textSecondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .padding(14)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(palette.controlSurface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .stroke(palette.panelBorder, lineWidth: 1)
            )

            if let onOpenQQGroup {
                Button(action: onOpenQQGroup) {
                    Text(t(.qqGroupHomeNudgeCta))
                        .font(.system(size: 13, weight: .semibold))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 4)
                }
                .buttonStyle(.borderedProminent)
                .tint(palette.accent)
                .cozyFocusEffectDisabled()
            }

            HStack(spacing: DesignTokens.Spacing.sm) {
                if let url = receipt.issueURL,
                   UpdateConfig.isAllowedHTTPSURL(url),
                   let onOpenIssueURL {
                    Button {
                        onOpenIssueURL(url)
                    } label: {
                        Text(t(.feedbackSuccessViewIssue))
                            .font(.system(size: DesignTokens.Typography.caption, weight: .medium))
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 4)
                    }
                    .buttonStyle(.bordered)
                    .cozyFocusEffectDisabled()
                }

                Button(action: onClose) {
                    Text(t(.commonDone))
                        .font(.system(size: DesignTokens.Typography.caption, weight: .medium))
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 4)
                }
                .buttonStyle(.bordered)
                .cozyFocusEffectDisabled()
            }
        }
    }

    @ViewBuilder
    private var feedbackFormContent: some View {
            Text(t(.feedbackDialogDesc))
                .font(.system(size: DesignTokens.Typography.micro))
                .foregroundStyle(palette.textSecondary)
                .fixedSize(horizontal: false, vertical: true)

            envCard

            Text(t(.feedbackCategoryLabel))
                .font(.system(size: DesignTokens.Typography.micro, weight: .semibold))
                .foregroundStyle(palette.textPrimary)

            HStack(spacing: 6) {
                ForEach(Category.allCases) { cat in
                    let on = cat == selected
                    Button {
                        selected = cat
                    } label: {
                        Text(t(cat.titleKey))
                            .font(.system(size: 11.5, weight: .medium))
                            .padding(.horizontal, 10)
                            .padding(.vertical, 6)
                            .background(on ? palette.accent : palette.controlSurface, in: Capsule())
                            .foregroundStyle(on ? Color.white : palette.textSecondary)
                    }
                    .buttonStyle(.plain)
                    .cozyFocusEffectDisabled()
                }
            }

            Text(t(.feedbackDescLabel))
                .font(.system(size: DesignTokens.Typography.micro, weight: .semibold))
                .foregroundStyle(palette.textPrimary)

            TextEditor(text: $descriptionText)
                .font(.system(size: 13))
                .frame(minHeight: 110)
                .padding(6)
                .scrollContentBackground(.hidden)
                .background(palette.controlSurface, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                        .stroke(palette.panelBorder, lineWidth: 1)
                )

            Text(CozyTingL10n.format(.feedbackScreenshotsLabel, language: language, FeedbackMediaCodec.maxItems))
                .font(.system(size: DesignTokens.Typography.micro, weight: .semibold))
                .foregroundStyle(palette.textPrimary)

            Text(t(.feedbackScreenshotsHint))
                .font(.system(size: 11.5))
                .foregroundStyle(palette.textTertiary)
                .fixedSize(horizontal: false, vertical: true)

            screenshotStrip

            Toggle(isOn: $includeLogs) {
                Text(t(.feedbackIncludeLogs))
                    .font(.system(size: DesignTokens.Typography.micro))
                    .foregroundStyle(palette.textSecondary)
            }
            #if os(macOS)
            .toggleStyle(.checkbox)
            #endif

            if let statusText {
                Text(statusText)
                    .font(.system(size: 12))
                    .foregroundStyle(statusIsError ? palette.statusWarning : palette.statusSuccess)
            }

            Button {
                Task { await submit() }
            } label: {
                Text(submitting ? t(.feedbackSubmitting) : t(.feedbackSubmit))
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .tint(palette.accent)
            .disabled(submitting)

            if let onOpenQQGroup {
                Button(action: onOpenQQGroup) {
                    HStack(spacing: 8) {
                        CozyTingIconView(.community, size: 13, weight: .semibold)
                            .foregroundStyle(palette.accent)
                        Text(t(.feedbackQqGroupHint))
                            .font(.system(size: 11.5))
                            .foregroundStyle(palette.textSecondary)
                            .lineLimit(2)
                            .multilineTextAlignment(.leading)
                        Spacer(minLength: 4)
                        CozyTingIconView(.chevronRight, size: 10, weight: .semibold)
                            .foregroundStyle(palette.textTertiary)
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 8)
                    .background(palette.controlSurface, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .stroke(palette.panelBorder, lineWidth: 1)
                    )
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .cozyFocusEffectDisabled()
            }
    }

    private var screenshotStrip: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(shots) { shot in
                    ZStack(alignment: .topTrailing) {
                        if let img = platformImage(from: shot.preview) {
                            img
                                .resizable()
                                .scaledToFill()
                                .frame(width: 64, height: 64)
                                .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 10, style: .continuous)
                                        .stroke(palette.panelBorder, lineWidth: 1)
                                )
                        }
                        Button {
                            shots.removeAll { $0.id == shot.id }
                        } label: {
                            Image(systemName: "xmark")
                                .font(.system(size: 9, weight: .bold))
                                .foregroundStyle(.white)
                                .frame(width: 18, height: 18)
                                .background(Color.black.opacity(0.7), in: Circle())
                        }
                        .buttonStyle(.plain)
                        .padding(4)
                        .accessibilityLabel(t(.feedbackScreenshotsRemove))
                    }
                }

                if shots.count < FeedbackMediaCodec.maxItems {
                    PhotosPicker(
                        selection: $pickerItems,
                        maxSelectionCount: FeedbackMediaCodec.maxItems - shots.count,
                        matching: .images
                    ) {
                        Text("+")
                            .font(.system(size: 22, weight: .medium))
                            .foregroundStyle(palette.accent)
                            .frame(width: 64, height: 64)
                            .background(palette.controlSurface, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                            .overlay(
                                RoundedRectangle(cornerRadius: 10, style: .continuous)
                                    .stroke(palette.panelBorder, lineWidth: 1)
                            )
                    }
                    .buttonStyle(.plain)
                    .cozyFocusEffectDisabled()
                    .accessibilityLabel(t(.feedbackScreenshotsAdd))
                }
            }
        }
    }

    @MainActor
    private func ingestPickerItems(_ items: [PhotosPickerItem]) async {
        guard !items.isEmpty else { return }
        defer { pickerItems = [] }
        let room = FeedbackMediaCodec.maxItems - shots.count
        guard room > 0 else { return }
        var appended: [SelectedShot] = []
        for item in items.prefix(room) {
            guard let data = try? await item.loadTransferable(type: Data.self),
                  let media = FeedbackMediaCodec.encodeImageData(data) else {
                continue
            }
            appended.append(SelectedShot(id: UUID(), preview: data, media: media))
        }
        shots.append(contentsOf: appended)
    }

    private func platformImage(from data: Data) -> Image? {
        #if os(macOS)
        guard let ns = NSImage(data: data) else { return nil }
        return Image(nsImage: ns)
        #elseif os(iOS)
        guard let ui = UIImage(data: data) else { return nil }
        return Image(uiImage: ui)
        #else
        return nil
        #endif
    }

    private var envCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(t(.feedbackEnvCardTitle))
                .font(.system(size: 11, weight: .bold))
                .foregroundStyle(palette.textTertiary)

            HStack(spacing: 10) {
                ZStack {
                    Circle()
                        .fill(palette.accent.opacity(0.16))
                        .frame(width: 40, height: 40)
                    Image(systemName: "laptopcomputer")
                        .font(.system(size: 16, weight: .semibold))
                        .foregroundStyle(palette.accent)
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text(env.displayName)
                        .font(.system(size: 15, weight: .bold))
                        .foregroundStyle(palette.textPrimary)
                    if !env.modelLine.isEmpty,
                       env.modelLine.caseInsensitiveCompare(env.displayName) != .orderedSame {
                        Text(env.modelLine)
                            .font(.system(size: 11.5))
                            .foregroundStyle(palette.textSecondary)
                    }
                }
                Spacer(minLength: 0)
            }

            Divider().opacity(0.35)

            envRow(t(.feedbackEnvLabelRom), env.oemRomLabel)
            envRow(t(.feedbackEnvLabelOs), env.osLabel)
            envRow(t(.feedbackEnvLabelApp), appVersion)
        }
        .padding(12)
        .background(palette.controlSurface, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 14, style: .continuous)
                .stroke(palette.panelBorder, lineWidth: 1)
        )
    }

    private func envRow(_ label: String, _ value: String) -> some View {
        HStack(alignment: .top, spacing: 8) {
            Text(label)
                .font(.system(size: 11.5))
                .foregroundStyle(palette.textTertiary)
                .frame(width: 72, alignment: .leading)
            Text(value)
                .font(.system(size: 12.5))
                .foregroundStyle(palette.textPrimary)
                .frame(maxWidth: .infinity, alignment: .leading)
        }
        .padding(.vertical, 2)
    }

    @MainActor
    private func submit() async {
        let trimmed = descriptionText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count >= 8 else {
            statusIsError = true
            statusText = t(.feedbackDescTooShort)
            return
        }
        submitting = true
        statusIsError = false
        statusText = t(.feedbackSubmitting)
        defer { submitting = false }

        let logs: String? = {
            guard includeLogs, let logManager else { return nil }
            return logManager.buildExportText(header: env.diagHeader(appVersion: appVersion))
        }()

        let media = shots.map(\.media)
        let result = await FeedbackClient.submit(
            category: selected.rawValue,
            description: trimmed,
            platform: env.platform,
            deviceName: env.displayName,
            model: env.modelIdentifier,
            oemRom: env.oemRomLabel,
            osRelease: env.osLabel,
            appVersion: appVersion,
            logs: logs,
            media: media
        )
        switch result {
        case .ok(let number, let url, _, _, _):
            statusIsError = false
            statusText = nil
            submittedReceipt = SubmittedReceipt(issueNumber: number, issueURL: url)
        case .err(let message):
            statusIsError = true
            statusText = CozyTingL10n.format(.feedbackFailed, language: language, message)
        }
    }
}

/// macOS / 未来 iOS 共用的设备环境摘要（不含序列号 / 局域网 IP）。
public struct DeviceEnvSnapshot: Sendable {
    public let platform: String
    public let displayName: String
    public let modelLine: String
    public let oemRomLabel: String
    public let osLabel: String
    public let modelIdentifier: String

    public static func capture() -> DeviceEnvSnapshot {
        #if os(macOS)
        let model = Host.current().localizedName?.trimmingCharacters(in: .whitespacesAndNewlines)
        let hw = hwModelIdentifier()
        let ver = ProcessInfo.processInfo.operatingSystemVersion
        let os = "macOS \(ver.majorVersion).\(ver.minorVersion).\(ver.patchVersion)"
        let name = (model?.isEmpty == false ? model! : "Mac")
        return DeviceEnvSnapshot(
            platform: "macos",
            displayName: name,
            modelLine: hw,
            oemRomLabel: "macOS",
            osLabel: os,
            modelIdentifier: hw
        )
        #else
        let ver = ProcessInfo.processInfo.operatingSystemVersion
        let os = "iOS \(ver.majorVersion).\(ver.minorVersion).\(ver.patchVersion)"
        return DeviceEnvSnapshot(
            platform: "ios",
            displayName: "iPhone",
            modelLine: "",
            oemRomLabel: "iOS",
            osLabel: os,
            modelIdentifier: ""
        )
        #endif
    }

    public func diagHeader(appVersion: String) -> String {
        """
        === CozyTing Feedback Attachment ===
        app_version: \(appVersion)
        platform: \(platform)
        device_name: \(displayName)
        model: \(modelIdentifier)
        oem_rom: \(oemRomLabel)
        os: \(osLabel)
        """
    }

    #if os(macOS)
    private static func hwModelIdentifier() -> String {
        var size = 0
        sysctlbyname("hw.model", nil, &size, nil, 0)
        var machine = [CChar](repeating: 0, count: max(size, 1))
        sysctlbyname("hw.model", &machine, &size, nil, 0)
        return String(cString: machine)
    }
    #endif
}
