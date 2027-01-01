import AppKit
import CozyTingCoreKit
import CozyTingDesignKit
import SwiftUI

/// Native macOS Control Center frosted-glass menu bar control panel (`NSPopover`).
public struct PopoverControlCardView: View {
    private enum InlineSubView {
        case main
        case sourcePicker
        case latencyGuide
    }

    @Bindable public var coordinator: CastCoordinator
    public let onOpenSettings: () -> Void
    public let onOpenUpdateDetail: (UpdateDecision) -> Void
    public let onOpenQQGroup: (() -> Void)?

    @Environment(\.colorScheme) private var systemColorScheme
    @Environment(\.appearsActive) private var appearsActive
    @State private var inlineSubView: InlineSubView = .main

    public init(
        coordinator: CastCoordinator,
        onOpenSettings: @escaping () -> Void,
        onOpenUpdateDetail: @escaping (UpdateDecision) -> Void,
        onOpenQQGroup: (() -> Void)? = nil
    ) {
        self.coordinator = coordinator
        self.onOpenSettings = onOpenSettings
        self.onOpenUpdateDetail = onOpenUpdateDetail
        self.onOpenQQGroup = onOpenQQGroup
    }

    private var lang: AppLanguage { coordinator.appLanguage }

    private func t(_ key: L10nKey) -> String {
        CozyTingL10n.text(key, language: lang)
    }

    private var effectiveScheme: ColorScheme {
        PlatformAdapters.preferredColorScheme(for: coordinator.themeMode) ?? systemColorScheme
    }

    private var palette: DesignTokens.ThemePalette {
        DesignTokens.ThemePalette.palette(for: effectiveScheme)
    }

    private var brandTitle: String {
        BrandStrings.appDisplayName(for: lang)
    }

    private var statusLabel: String {
        let aggregate = coordinator.receiverAggregateState
        let count = max(aggregate.totalCount, coordinator.selectedSpeakerIds.count)
        switch aggregate.status {
        case .idle:
            return t(.statusIdle)
        case .allError:
            return t(.statusError)
        case .paused:
            return CozyTingL10n.format(.statusPausedCount, language: lang, count)
        case .partialError:
            return CozyTingL10n.format(.statusPartialErrorCount, language: lang, aggregate.errorCount, count)
        case .reconnecting:
            return CozyTingL10n.format(.statusReconnectingCount, language: lang, count)
        case .casting:
            return CozyTingL10n.format(.statusCastingCount, language: lang, count)
        }
    }

    private var estimatedDevicesListHeight: CGFloat {
        let estimatedTotal: CGFloat = coordinator.visibleDevices.reduce(0) { sum, dev in
            let rowHeight: CGFloat = (dev.selected && dev.kind != .thisDevice) ? 84 : 48
            return sum + rowHeight + 6
        }
        return min(max(estimatedTotal, 165), 360)
    }

    public var body: some View {
        ZStack {
            VisualEffectBackground(
                material: .popover,
                blendingMode: .behindWindow,
                state: .active
            )
            .ignoresSafeArea()

            Group {
                if inlineSubView == .sourcePicker {
                    AudioSourcePickerView(
                        coordinator: coordinator,
                        palette: palette,
                        preferredWidth: 356,
                        embeddedInPopover: true,
                        onClose: { inlineSubView = .main }
                    )
                } else if inlineSubView == .latencyGuide {
                    CozyLatencyGuideSheetView(
                        currentDelayMs: coordinator.delayMs,
                        wifiFrequencyMHz: coordinator.activeWifiFrequencyMHz,
                        language: lang,
                        palette: palette,
                        embeddedInPopover: true,
                        onSelectDelayMs: { ms in
                            Task { await coordinator.setPlaybackDelay(ms) }
                        },
                        onOpenSettings: {
                            inlineSubView = .main
                            onOpenSettings()
                        },
                        onClose: { inlineSubView = .main }
                    )
                    .frame(width: 356)
                } else {
                    mainCardBody
                }
            }

            if let pending = coordinator.pendingVolumeConfirmation {
                Color.black.opacity(0.35)
                    .ignoresSafeArea()
                    .onTapGesture { coordinator.cancelPendingHighVolume() }

                let msg: String = {
                    if let speakerID = pending.speakerID,
                       let device = coordinator.devices.first(where: { $0.id == speakerID }) {
                        return CozyTingL10n.format(
                            .volumeGuardMsgSpeaker,
                            language: lang,
                            DeviceDisplayFormatter.displayTitle(for: device),
                            pending.currentVolume,
                            pending.targetVolume
                        )
                    }
                    return CozyTingL10n.format(
                        .volumeGuardMsgMaster,
                        language: lang,
                        pending.currentVolume,
                        pending.targetVolume
                    )
                }()

                VStack(alignment: .leading, spacing: 12) {
                    Label(
                        CozyTingL10n.format(.volumeGuardTitle, language: lang, pending.safeLimit),
                        systemImage: "exclamationmark.triangle.fill"
                    )
                    .font(.headline)
                    .foregroundStyle(.orange)

                    Text(msg)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: false, vertical: true)

                    HStack(spacing: 8) {
                        Spacer()
                        Button {
                            coordinator.cancelPendingHighVolume()
                        } label: {
                            Text(CozyTingL10n.format(.volumeGuardKeep, language: lang, pending.currentVolume))
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.primary)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(Color.primary.opacity(0.09), in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 8, style: .continuous)
                                        .strokeBorder(Color.primary.opacity(0.14), lineWidth: 0.5)
                                )
                        }
                        .buttonStyle(GlassPressButtonStyle())
                        .focusEffectDisabled()

                        Button {
                            Task { await coordinator.confirmPendingHighVolume() }
                        } label: {
                            Text(CozyTingL10n.format(.volumeGuardConfirm, language: lang, pending.targetVolume))
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(Color.white)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 6)
                                .background(Color.orange, in: RoundedRectangle(cornerRadius: 8, style: .continuous))
                        }
                        .buttonStyle(GlassPressButtonStyle())
                        .focusEffectDisabled()
                    }
                }
                .padding(16)
                .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                .overlay(
                    RoundedRectangle(cornerRadius: 14, style: .continuous)
                        .strokeBorder(Color.primary.opacity(0.12), lineWidth: 0.5)
                )
                .shadow(color: .black.opacity(0.25), radius: 16, y: 6)
                .padding(18)
            }
        }
        .frame(width: 356)
        .frame(maxWidth: 356)
        .preferredColorScheme(PlatformAdapters.preferredColorScheme(for: coordinator.themeMode))
        .onChange(of: coordinator.isPopoverVisible) { _, visible in
            if !visible {
                inlineSubView = .main
                coordinator.clearVolumeDragging()
            }
        }
        .background {
            HStack(spacing: 0) {
                Button("") { Task { await coordinator.stepMasterVolume(by: 5) } }
                    .keyboardShortcut(.upArrow, modifiers: [.command])
                Button("") { Task { await coordinator.stepMasterVolume(by: -5) } }
                    .keyboardShortcut(.downArrow, modifiers: [.command])
                Button("") { Task { await coordinator.stepMasterVolume(by: 5) } }
                    .keyboardShortcut("=", modifiers: [])
                Button("") { Task { await coordinator.stepMasterVolume(by: -5) } }
                    .keyboardShortcut("-", modifiers: [])
                Button("") { onOpenSettings() }
                    .keyboardShortcut(",", modifiers: [.command])
                Button("") { NSApp.terminate(nil) }
                    .keyboardShortcut("q", modifiers: [.command])
            }
            .opacity(0)
            .allowsHitTesting(false)
        }
    }

    private var mainCardBody: some View {
        VStack(spacing: 12) {
            headerBar

            if let bannerDecision = coordinator.availableUpdateBanner {
                CozyUpdateBannerView(
                    latestTag: bannerDecision.latestTag,
                    language: lang,
                    palette: palette,
                    onView: { onOpenUpdateDetail(bannerDecision) },
                    onDismiss: {
                        Task { await coordinator.dismissUpdateBanner() }
                    }
                )
            }

            nowPlayingAndMasterVolumeModule
            audioSourceSection
            outputDevicesSection

            if coordinator.shouldShowQQGroupHomeNudge, let onOpenQQGroup {
                qqGroupHomeNudgeStrip(onOpenQQGroup: onOpenQQGroup)
            }
        }
        .padding(.horizontal, 14)
        .padding(.top, 14)
        .padding(.bottom, 14)
    }

    @ViewBuilder
    private func qqGroupHomeNudgeStrip(onOpenQQGroup: @escaping () -> Void) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(alignment: .top, spacing: 8) {
                ZStack {
                    RoundedRectangle(cornerRadius: 7, style: .continuous)
                        .fill(palette.accentSoftBg)
                        .frame(width: 24, height: 24)
                    CozyTingIconView(.community, size: 12, weight: .semibold)
                        .foregroundStyle(palette.accentBright)
                }

                Text(t(.qqGroupHomeNudgeText))
                    .font(.system(size: 11.5))
                    .foregroundStyle(.primary)
                    .fixedSize(horizontal: false, vertical: true)
                    .frame(maxWidth: .infinity, alignment: .leading)

                Button {
                    coordinator.dismissQQGroupHomeNudge()
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 9.5, weight: .semibold))
                        .foregroundStyle(.secondary)
                        .frame(width: 18, height: 18)
                }
                .buttonStyle(.plain)
                .focusEffectDisabled()
                .accessibilityLabel(t(.qqGroupHomeNudgeDismissCd))
            }

            HStack {
                Spacer()
                Button(action: onOpenQQGroup) {
                    Text(t(.qqGroupHomeNudgeCta))
                        .font(.system(size: 11, weight: .semibold))
                        .foregroundStyle(Color.white)
                        .padding(.horizontal, 10)
                        .padding(.vertical, 4)
                        .background(palette.accent, in: Capsule())
                }
                .buttonStyle(GlassPressButtonStyle())
                .focusEffectDisabled()
            }
        }
        .padding(10)
        .background(.regularMaterial.opacity(0.62), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(Color.primary.opacity(0.10), lineWidth: 0.5)
        )
    }

    private func openSourcePicker() {
        inlineSubView = .sourcePicker
    }

    private func openLatencyGuide() {
        inlineSubView = .latencyGuide
    }

    // MARK: - Section 1: Header Bar

    private var headerBar: some View {
        HStack(spacing: 6) {
            CozyTingIconView(.cozyHouse, size: 15)
                .foregroundStyle(DesignTokens.Brand.coral)

            Text(brandTitle)
                .font(.system(size: 13.5, weight: .semibold))
                .foregroundStyle(.primary)
                .lineLimit(1)
                .fixedSize(horizontal: true, vertical: false)

            // Native Control Center frosted status pill
            HStack(spacing: 5) {
                Circle()
                    .fill(statusDotColor)
                    .frame(width: 6, height: 6)
                Text(statusLabel)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
                    .fixedSize(horizontal: true, vertical: false)
            }
            .padding(.horizontal, 8)
            .padding(.vertical, 4)
            .background(Color.primary.opacity(0.07), in: Capsule())
            .overlay(
                Capsule().strokeBorder(Color.primary.opacity(0.09), lineWidth: 0.5)
            )
            .layoutPriority(1)

            Spacer(minLength: 4)

            CozyLatencyPillMenu(
                delayMs: coordinator.delayMs,
                wifiFrequencyMHz: coordinator.activeWifiFrequencyMHz,
                palette: palette,
                standardLabel: t(.latencyStandard),
                balancedLabel: t(.latencyBalanced),
                lowLabel: t(.latencyLow),
                ultraLabel: t(.latencyUltra),
                customLabel: t(.latencyCustom),
                guideLabel: t(.latencyGuideButton),
                onSelectDelayMs: { ms in
                    Task { await coordinator.setPlaybackDelay(ms) }
                },
                onOpenGuide: openLatencyGuide
            )

            GlassCircleIconButton(size: 26, action: onOpenSettings) {
                ZStack(alignment: .topTrailing) {
                    Image(systemName: "gearshape")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(.secondary)
                    if coordinator.hasUpdateBadge {
                        Circle()
                            .fill(DesignTokens.Brand.coral)
                            .frame(width: 6, height: 6)
                            .offset(x: 2, y: -2)
                    }
                }
            }
            .accessibilityLabel(t(.a11ySettingsButtonLabel))
        }
    }

    private var statusDotColor: Color {
        if !coordinator.isCasting { return .secondary.opacity(0.55) }
        return coordinator.isPaused ? .orange : .green
    }

    // MARK: - Section 2: Unified Style B Now Playing & Volume Module (Aligned with Android §2.2)

    private var nowPlayingAndMasterVolumeModule: some View {
        let np = coordinator.nowPlayingBridge.snapshot
        let sourceRunning = coordinator.isActiveSourceRunning
        let isOutputtingAudio = coordinator.nowPlayingBridge.isActiveSourceOutputtingAudio

        let isMediaPlaying: Bool = {
            if coordinator.isCasting {
                if sourceRunning, let np, np.mode == .scriptablePlayer {
                    return np.isPlaying
                }
                return !coordinator.isPaused
            }
            guard sourceRunning else { return false }
            if let np, np.mode == .scriptablePlayer { return np.isPlaying }
            return isOutputtingAudio
        }()

        let primaryTitle: String = {
            if sourceRunning, let np, np.mode == .scriptablePlayer, !np.title.isEmpty {
                return np.title
            }
            if let source = coordinator.activeSource {
                return coordinator.isCasting
                    ? CozyTingL10n.format(.nowPlayingCastingPrefix, language: lang, source.displayName)
                    : source.displayName
            }
            return t(.nowPlayingSelectSource)
        }()

        let secondarySubtitle: String = {
            if coordinator.isCasting, coordinator.isStandbyWaitingForAudio,
               let name = coordinator.activeSource?.displayName {
                return CozyTingL10n.format(.sourceWaitingAudioHint, language: lang, name)
            }
            if sourceRunning, let np, np.mode == .scriptablePlayer {
                return np.artist.isEmpty ? np.appDisplayName : np.artist
            }
            if coordinator.isCasting {
                return t(coordinator.muteLocalAudio ? .nowPlayingLocalMuted : .nowPlayingLocalKept)
            }
            if coordinator.activeSource != nil && !sourceRunning && coordinator.sourceMode == .app {
                return t(.sourceNotRunningHint)
            }
            if sourceRunning && isOutputtingAudio {
                return t(.nowPlayingPlaying)
            }
            return t(.nowPlayingReadyLan)
        }()

        let subtitleIsWarning = coordinator.activeSource != nil
            && !sourceRunning
            && !coordinator.isCasting
            && coordinator.sourceMode == .app

        let playIconForeground: Color = effectiveScheme == .dark ? palette.bgCanvas : Color.white

        return ZStack(alignment: .topTrailing) {
            VStack(spacing: 10) {
                // Horizontal Left-Artwork + Right-Meta/Controls row (1:1 aligned with Android NowPlayingCardController)
                HStack(alignment: .center, spacing: 14) {
                    Button {
                        if let bid = coordinator.activeSource?.bundleIdentifier, !bid.isEmpty {
                            coordinator.sourceCatalog.launchApplication(bundleIdentifier: bid)
                        } else {
                            openSourcePicker()
                        }
                    } label: {
                        ZStack(alignment: .bottomTrailing) {
                            if let art = coordinator.nowPlayingBridge.artworkImage {
                                Image(nsImage: art)
                                    .resizable()
                                    .aspectRatio(contentMode: .fill)
                                    .frame(width: 78, height: 78)
                                    .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                                            .strokeBorder(Color.primary.opacity(0.14), lineWidth: 0.5)
                                    )
                                    .shadow(color: .black.opacity(0.20), radius: 8, y: 3)
                            } else if let bid = coordinator.activeSource?.bundleIdentifier,
                                      let icon = coordinator.sourceCatalog.icon(for: bid) {
                                Image(nsImage: icon)
                                    .resizable()
                                    .interpolation(.high)
                                    .frame(width: 78, height: 78)
                                    .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                                    .shadow(color: .black.opacity(0.18), radius: 8, y: 3)
                            } else {
                                RoundedRectangle(cornerRadius: 14, style: .continuous)
                                    .fill(Color.primary.opacity(0.10))
                                    .frame(width: 78, height: 78)
                                    .overlay(
                                        Image(systemName: "music.note")
                                            .font(.system(size: 26, weight: .medium))
                                            .foregroundStyle(.secondary)
                                    )
                            }

                            if coordinator.nowPlayingBridge.artworkImage != nil,
                               let bid = coordinator.activeSource?.bundleIdentifier,
                               let badgeIcon = coordinator.sourceCatalog.icon(for: bid) {
                                Image(nsImage: badgeIcon)
                                    .resizable()
                                    .interpolation(.high)
                                    .frame(width: 20, height: 20)
                                    .clipShape(Circle())
                                    .padding(1.5)
                                    .background(
                                        Circle().fill(effectiveScheme == .dark ? Color(red: 0.07, green: 0.09, blue: 0.12).opacity(0.92) : Color.white)
                                    )
                                    .overlay(
                                        Circle().strokeBorder(Color.primary.opacity(0.22), lineWidth: 0.75)
                                    )
                                    .shadow(color: .black.opacity(0.28), radius: 2, y: 1)
                                    .padding(4)
                            }
                        }
                    }
                    .buttonStyle(GlassPressButtonStyle())
                    .focusEffectDisabled()

                    // Right column: vertically centered title, subtitle & transport controls along shared axis
                    VStack(alignment: .center, spacing: 0) {
                        Text(primaryTitle)
                            .font(.system(size: 14.5, weight: .bold))
                            .foregroundStyle(.primary)
                            .lineLimit(1)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, isMediaPlaying ? 14 : 2)

                        HStack(spacing: 4) {
                            if sourceRunning && isOutputtingAudio && !coordinator.isCasting && np?.mode != .scriptablePlayer {
                                Circle()
                                    .fill(.green)
                                    .frame(width: 5.5, height: 5.5)
                            }
                            Text(secondarySubtitle)
                                .font(.system(size: 11.5))
                                .foregroundStyle(subtitleIsWarning ? .orange : .secondary)
                                .lineLimit(1)
                        }
                        .padding(.top, 2.5)

                        HStack(spacing: 16) {
                            NowPlayingTransportButton(size: 32, highContrast: false, palette: palette, iconForeground: .primary.opacity(0.86)) {
                                coordinator.performMediaPrevious()
                            } content: {
                                Image(systemName: "backward.fill")
                                    .font(.system(size: 13, weight: .semibold))
                            }

                            NowPlayingTransportButton(size: 38, highContrast: true, palette: palette, iconForeground: playIconForeground) {
                                coordinator.performMediaPlayPause()
                            } content: {
                                Image(systemName: isMediaPlaying ? "pause.fill" : "play.fill")
                                    .font(.system(size: 15, weight: .semibold))
                                    .offset(x: isMediaPlaying ? 0 : 1)
                            }

                            NowPlayingTransportButton(size: 32, highContrast: false, palette: palette, iconForeground: .primary.opacity(0.86)) {
                                coordinator.performMediaNext()
                            } content: {
                                Image(systemName: "forward.fill")
                                    .font(.system(size: 13, weight: .semibold))
                            }
                        }
                        .padding(.top, 8)
                    }
                    .frame(maxWidth: .infinity, minHeight: 78)
                }

                // Full-width 4pt interactive seek bar (Apple Music / Spotify when seekable)
                if sourceRunning, let np, np.mode == .scriptablePlayer, np.canSeek, np.durationSeconds > 0 {
                    NowPlayingSeekBar(
                        positionSeconds: np.positionSeconds,
                        durationSeconds: np.durationSeconds,
                        palette: palette
                    ) { targetSeconds in
                        coordinator.performMediaSeek(toSeconds: targetSeconds)
                    }
                }

                // Authentic macOS Control Center Glass Capsule Volume Slider with one-tap mute button
                ControlCenterVolumeBar(
                    value: coordinator.masterVolume,
                    safeLimit: coordinator.volumeGuardSafeLimit,
                    guardEnabled: coordinator.volumeGuardEnabled,
                    height: 22,
                    accessibilityLabelText: t(.a11yVolumeSliderLabel),
                    isMuted: coordinator.isMasterMuted,
                    muteAccessibilityLabel: t(coordinator.isMasterMuted ? .a11yVolumeUnmuteLabel : .a11yVolumeMuteLabel),
                    onToggleMute: {
                        Task { await coordinator.toggleMasterMute() }
                    },
                    onDraggingChanged: { dragging in
                        coordinator.setMasterVolumeDragging(dragging)
                    }
                ) { newVol in
                    Task { await coordinator.requestMasterVolume(newVol) }
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 12)

            // Subtle live audio waveform indicator in top-right corner when actively playing
            if isMediaPlaying {
                let shouldAnimateWaveform = coordinator.isCasting
                    && !coordinator.isPaused
                    && !coordinator.isStandbyWaitingForAudio
                    && appearsActive
                Group {
                    if shouldAnimateWaveform {
                        Image(systemName: "waveform")
                            .symbolEffect(.variableColor.iterative, isActive: true)
                    } else {
                        Image(systemName: "waveform")
                    }
                }
                .font(.system(size: 11, weight: .semibold))
                .foregroundStyle(.secondary)
                .padding(.top, 10)
                .padding(.trailing, 10)
            }
        }
        .background(.regularMaterial.opacity(0.62), in: RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(Color.primary.opacity(0.10), lineWidth: 0.5)
        )
    }

    // MARK: - Section 3: Audio Source Strip

    private var audioSourceSection: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Text(t(.sourceSectionTitle))
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)

                if coordinator.lastSourceSwitchWasAuto {
                    Text(t(.sourceAutoBadge))
                        .font(.caption2.weight(.semibold))
                        .foregroundStyle(.primary)
                        .padding(.horizontal, 6)
                        .padding(.vertical, 1.5)
                        .background(Color.primary.opacity(0.12), in: Capsule())
                }

                Spacer()

                Button {
                    openSourcePicker()
                } label: {
                    HStack(spacing: 3) {
                        Text(t(.commonManage))
                            .font(.caption)
                        Image(systemName: "chevron.right")
                            .font(.system(size: 9, weight: .semibold))
                    }
                    .foregroundStyle(.secondary)
                }
                .buttonStyle(.plain)
                .focusEffectDisabled()
            }
            .padding(.horizontal, 2)

            ScrollView(.horizontal, showsIndicators: false) {
                HStack(spacing: 6) {
                    if let active = coordinator.activeSource,
                       !coordinator.favoriteSources.contains(where: {
                           $0.bundleIdentifier.caseInsensitiveCompare(active.bundleIdentifier) == .orderedSame
                       }) {
                        sourceChip(
                            bundleIdentifier: active.bundleIdentifier,
                            name: active.displayName,
                            selected: true
                        )
                    }

                    ForEach(coordinator.favoriteSources, id: \.bundleIdentifier) { fav in
                        let name = coordinator.sourceCatalog.displayName(for: fav.bundleIdentifier)
                        let selected = coordinator.activeSource?.bundleIdentifier
                            .caseInsensitiveCompare(fav.bundleIdentifier) == .orderedSame
                        sourceChip(
                            bundleIdentifier: fav.bundleIdentifier,
                            name: name,
                            selected: selected
                        )
                    }

                    if coordinator.favoriteSources.isEmpty && coordinator.activeSource == nil {
                        GlassPillButton(action: openSourcePicker) {
                            Text(t(.sourceChooseApp))
                                .font(.caption.weight(.medium))
                                .foregroundStyle(.primary)
                        }
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func sourceChip(bundleIdentifier: String, name: String, selected: Bool) -> some View {
        let running = coordinator.sourceCatalog.isRunning(bundleIdentifier: bundleIdentifier)
        SourceGlassChip(
            icon: coordinator.sourceCatalog.icon(for: bundleIdentifier),
            name: name,
            selected: selected,
            running: running
        ) {
            Task {
                await coordinator.selectAudioSource(
                    AudioSourceSelection(bundleIdentifier: bundleIdentifier, displayName: name),
                    manual: true
                )
            }
        }
    }

    // MARK: - Section 4: Native Output Devices List

    private var outputDevicesSection: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 6) {
                Text(t(.outputDevicesTitle))
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(.secondary)

                Spacer()

                if coordinator.canRestoreLastSelection {
                    let count = coordinator.restorableLastSpeakerCount
                    GlassPillButton {
                        Task { await coordinator.restoreLastSelectedSpeakers() }
                    } content: {
                        Text(count > 1 ? CozyTingL10n.format(.restoreLastMulti, language: lang, count) : t(.restoreLast))
                            .font(.caption2.weight(.medium))
                            .foregroundStyle(.primary)
                    }
                }

                GlassCircleIconButton(size: 22) {
                    Task { await coordinator.discoverDevices(manual: true) }
                } content: {
                    Image(systemName: "arrow.clockwise")
                        .font(.system(size: 10.5, weight: .medium))
                        .foregroundStyle(.secondary)
                        .rotationEffect(.degrees(coordinator.isDiscovering ? 360 : 0))
                        .animation(
                            coordinator.isDiscovering ? .linear(duration: 1).repeatForever(autoreverses: false) : .default,
                            value: coordinator.isDiscovering
                        )
                }
                .disabled(coordinator.isDiscovering)
            }
            .padding(.horizontal, 2)

            if let notice = coordinator.errorNotice {
                errorNoticeCard(notice)
            }

            ScrollView {
                LazyVStack(spacing: 6) {
                    ForEach(coordinator.visibleDevices) { device in
                        let stats = coordinator.receiverStatsByIP[device.id]
                        let statusDesc: String? = {
                            guard device.selected, device.kind != .thisDevice, let stats else { return nil }
                            if stats.isExternallyTakenOver {
                                return t(.statusTakenOver)
                            }
                            switch stats.uiState {
                            case .connecting: return t(.statusConnecting)
                            case .reconnecting: return t(.statusReconnecting)
                            case .error: return stats.error ?? t(.statusError)
                            case .streaming: return nil
                            }
                        }()

                        let title = device.kind == .thisDevice
                            ? t(.thisDeviceName)
                            : DeviceDisplayFormatter.displayTitle(for: device)

                        NativeMacDeviceRow(
                            device: device,
                            title: title,
                            subtitle: device.kind == .thisDevice ? t(.commonMacSpeakers) : nil,
                            latencyBadge: DeviceDisplayFormatter.formattedLatency(for: stats),
                            statusText: statusDesc,
                            protocolBadge: device.protocol?.rawValue == "MIPLAY" ? BrandStrings.protocolName : device.protocol?.rawValue,
                            volume: coordinator.speakerVolumes[device.id] ?? coordinator.masterVolume,
                            safeLimit: coordinator.volumeGuardSafeLimit,
                            guardEnabled: coordinator.volumeGuardEnabled,
                            accessibilityVolumeLabel: "\(title) \(t(.a11yVolumeSliderLabel))",
                            onTap: {
                                Task {
                                    if device.kind == .thisDevice {
                                        await coordinator.selectThisDevice()
                                    } else {
                                        await coordinator.toggleSpeaker(id: device.id)
                                    }
                                }
                            },
                            onVolumeDraggingChanged: device.kind == .thisDevice ? nil : { dragging in
                                coordinator.setSpeakerVolumeDragging(speakerID: device.id, isDragging: dragging)
                            },
                            onVolumeCommit: device.kind == .thisDevice ? nil : { vol in
                                Task { await coordinator.requestSpeakerVolume(speakerID: device.id, targetVolume: vol) }
                            }
                        )
                    }
                }
            }
            .frame(
                minHeight: 165,
                idealHeight: estimatedDevicesListHeight,
                maxHeight: 360
            )

            if coordinator.hasCompletedDiscovery
                && !coordinator.isDiscovering
                && !coordinator.hasCastableSpeakers
                && coordinator.errorNotice == nil,
               let onOpenQQGroup {
                HStack(spacing: 6) {
                    Text(t(.qqGroupEmptySpeakersHint))
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    Spacer(minLength: 4)
                    Button(action: onOpenQQGroup) {
                        Text(t(.qqGroupHelpCompatLink))
                            .font(.caption2.weight(.semibold))
                            .foregroundStyle(palette.accentBright)
                    }
                    .buttonStyle(.plain)
                    .focusEffectDisabled()
                }
                .padding(.horizontal, 4)
                .padding(.top, 2)
            }
        }
    }

    @ViewBuilder
    private func errorNoticeCard(_ notice: CastErrorNotice) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(alignment: .top, spacing: 6) {
                Image(systemName: "exclamationmark.circle.fill")
                    .font(.caption)
                    .foregroundStyle(.red)
                    .padding(.top, 1)

                Text(notice.message)
                    .font(.caption)
                    .foregroundStyle(.primary)
                    .fixedSize(horizontal: false, vertical: true)

                Spacer(minLength: 4)

                Button {
                    coordinator.clearError()
                } label: {
                    Image(systemName: "xmark")
                        .font(.system(size: 9, weight: .semibold))
                        .foregroundStyle(.secondary)
                }
                .buttonStyle(.plain)
                .focusEffectDisabled()
            }

            if actionTitle(for: notice.action) != nil || onOpenQQGroup != nil {
                HStack(spacing: 8) {
                    if let buttonTitle = actionTitle(for: notice.action) {
                        GlassPillButton {
                            Task { await coordinator.performErrorAction(notice.action) }
                        } content: {
                            Text(buttonTitle)
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.primary)
                        }
                    }

                    Spacer(minLength: 4)

                    if let onOpenQQGroup {
                        Button(action: onOpenQQGroup) {
                            HStack(spacing: 3) {
                                CozyTingIconView(.community, size: 10.5, weight: .semibold)
                                Text(t(.qqGroupHelpShortLink))
                                    .font(.caption2.weight(.semibold))
                            }
                            .foregroundStyle(palette.accentBright)
                        }
                        .buttonStyle(.plain)
                        .focusEffectDisabled()
                    }
                }
            }
        }
        .padding(10)
        .background(Color.red.opacity(0.11), in: RoundedRectangle(cornerRadius: 10, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 10, style: .continuous)
                .strokeBorder(Color.red.opacity(0.28), lineWidth: 0.75)
        )
    }

    private func actionTitle(for action: CastErrorNotice.Action) -> String? {
        switch action {
        case .none:
            return nil
        case .launchAndCast:
            return t(.errLaunchAndCast)
        case .openAudioPermission:
            return t(.settingsOpenSystemSettings)
        case .openAccessibilitySettings:
            return t(.errOpenAccessibilitySettings)
        case .openFirewallSettings:
            return t(.errOpenFirewallSettings)
        case .openLocalNetworkSettings:
            return t(.errOpenLocalNetworkSettings)
        case .retryDiscovery:
            return t(.errRetry)
        }
    }
}

// MARK: - Frosted-Glass Source Chip & Output Device Row

private struct SourceGlassChip: View {
    let icon: NSImage?
    let name: String
    let selected: Bool
    let running: Bool
    let action: () -> Void

    @State private var isHovered: Bool = false

    var body: some View {
        Button(action: action) {
            HStack(spacing: 5) {
                if let icon {
                    Image(nsImage: icon)
                        .resizable()
                        .interpolation(.high)
                        .frame(width: 15, height: 15)
                        .clipShape(RoundedRectangle(cornerRadius: 3.5, style: .continuous))
                } else {
                    Image(systemName: "music.note")
                        .font(.system(size: 11))
                }
                Text(name)
                    .font(.caption.weight(selected ? .semibold : .regular))
                    .lineLimit(1)
                if running {
                    Circle()
                        .fill(.green)
                        .frame(width: 5, height: 5)
                }
            }
            .foregroundStyle(selected ? Color.primary : Color.primary.opacity(0.78))
            .padding(.horizontal, 10)
            .padding(.vertical, 5)
            .background(
                Capsule().fill(
                    selected
                        ? Color.primary.opacity(0.17)
                        : Color.primary.opacity(isHovered ? 0.11 : 0.06)
                )
            )
            .overlay(
                Capsule().strokeBorder(
                    selected
                        ? Color.primary.opacity(0.28)
                        : Color.primary.opacity(isHovered ? 0.14 : 0.08),
                    lineWidth: selected ? 0.75 : 0.5
                )
            )
            .contentShape(Capsule())
        }
        .buttonStyle(GlassPressButtonStyle())
        .focusEffectDisabled()
        .onHover { hovering in
            withAnimation(.easeOut(duration: 0.12)) {
                isHovered = hovering
            }
        }
    }
}

private struct NativeMacDeviceRow: View {
    let device: Device
    let title: String
    let subtitle: String?
    let latencyBadge: String?
    let statusText: String?
    let protocolBadge: String?
    let volume: Int
    let safeLimit: Int
    let guardEnabled: Bool
    let accessibilityVolumeLabel: String
    let onTap: () -> Void
    let onVolumeDraggingChanged: ((Bool) -> Void)?
    let onVolumeCommit: ((Int) -> Void)?

    @State private var isHovered: Bool = false

    private var isSelected: Bool { device.selected }

    private var symbolName: String {
        switch device.kind {
        case .thisDevice: return "laptopcomputer"
        case .tv: return "tv"
        case .speaker: return "hifispeaker.fill"
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Button(action: onTap) {
                HStack(spacing: 10) {
                    ZStack {
                        Circle()
                            .fill(isSelected ? Color.accentColor : Color.primary.opacity(0.10))
                            .frame(width: 28, height: 28)
                        Image(systemName: symbolName)
                            .font(.system(size: 12, weight: .semibold))
                            .foregroundStyle(isSelected ? .white : .secondary)
                    }

                    VStack(alignment: .leading, spacing: 1.5) {
                        Text(title)
                            .font(.subheadline.weight(isSelected ? .semibold : .regular))
                            .foregroundStyle(device.castable || device.kind == .thisDevice ? .primary : .tertiary)
                            .lineLimit(1)

                        if let statusText, !statusText.isEmpty {
                            Text(statusText)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        } else if let subtitle, !subtitle.isEmpty {
                            Text(subtitle)
                                .font(.caption2)
                                .foregroundStyle(.secondary)
                                .lineLimit(1)
                        }
                    }

                    Spacer(minLength: 4)

                    if let latencyBadge, !latencyBadge.isEmpty {
                        Text(latencyBadge)
                            .font(.caption2.monospacedDigit())
                            .foregroundStyle(.secondary)
                    }

                    if let protocolBadge, !protocolBadge.isEmpty {
                        Text(protocolBadge)
                            .font(.caption2.weight(.medium))
                            .foregroundStyle(isSelected ? .primary : .secondary)
                            .padding(.horizontal, 6.5)
                            .padding(.vertical, 2)
                            .background(
                                isSelected ? Color.primary.opacity(0.14) : Color.primary.opacity(0.06),
                                in: Capsule()
                            )
                    }

                    Image(systemName: isSelected ? "checkmark.circle.fill" : "circle")
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(isSelected ? Color.accentColor : .secondary.opacity(0.45))
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .focusEffectDisabled()

            if isSelected, device.kind != .thisDevice, let onVolumeCommit {
                ControlCenterVolumeBar(
                    value: volume,
                    safeLimit: safeLimit,
                    guardEnabled: guardEnabled,
                    height: 18,
                    accessibilityLabelText: accessibilityVolumeLabel,
                    onDraggingChanged: onVolumeDraggingChanged,
                    onCommit: onVolumeCommit
                )
                .padding(.leading, 38)
            }
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8.5)
        .background(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .fill(
                    isSelected
                        ? Color.primary.opacity(0.12)
                        : Color.primary.opacity(isHovered ? 0.085 : 0.05)
                )
        )
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(
                    isSelected
                        ? Color.primary.opacity(0.22)
                        : Color.primary.opacity(isHovered ? 0.12 : 0.07),
                    lineWidth: isSelected ? 0.75 : 0.5
                )
        )
        .opacity(device.castable || device.kind == .thisDevice ? 1.0 : 0.6)
        .onHover { hovering in
            withAnimation(.easeOut(duration: 0.12)) {
                isHovered = hovering
            }
        }
    }
}

/// Style B circular media transport button aligned with Android `NowPlayingCardController`:
/// soft circular surface for prev/next, high-contrast solid circular primary button for play/pause.
private struct NowPlayingTransportButton<Content: View>: View {
    let size: CGFloat
    let highContrast: Bool
    let palette: DesignTokens.ThemePalette
    let iconForeground: Color
    let action: () -> Void
    @ViewBuilder let content: () -> Content

    @State private var isHovered: Bool = false

    var body: some View {
        Button(action: action) {
            content()
                .foregroundStyle(iconForeground)
                .frame(width: size, height: size)
                .background(
                    Circle().fill(
                        highContrast
                            ? palette.textPrimary.opacity(isHovered ? 0.88 : 1.0)
                            : Color.primary.opacity(isHovered ? 0.15 : 0.08)
                    )
                )
                .overlay(
                    Circle().strokeBorder(
                        highContrast
                            ? Color.clear
                            : Color.primary.opacity(isHovered ? 0.18 : 0.09),
                        lineWidth: 0.5
                    )
                )
                .shadow(
                    color: highContrast ? .black.opacity(0.16) : .clear,
                    radius: highContrast ? 4 : 0,
                    y: highContrast ? 1.5 : 0
                )
                .contentShape(Circle())
        }
        .buttonStyle(GlassPressButtonStyle())
        .focusEffectDisabled()
        .onHover { hovering in
            withAnimation(.easeOut(duration: 0.12)) {
                isHovered = hovering
            }
        }
    }
}

/// Interactive 4pt slim capsule seek bar with live drag preview, matching Android `NowPlayingCardController`.
private struct NowPlayingSeekBar: View {
    let positionSeconds: Double
    let durationSeconds: Double
    let palette: DesignTokens.ThemePalette
    let onSeek: (Double) -> Void

    @State private var dragRatio: Double?
    @State private var isHovered: Bool = false

    private var activeRatio: Double {
        if let dragRatio { return dragRatio }
        guard durationSeconds > 0 else { return 0 }
        return min(max(positionSeconds / durationSeconds, 0), 1)
    }

    private var displayPosition: Double {
        if let dragRatio {
            return dragRatio * durationSeconds
        }
        return positionSeconds
    }

    var body: some View {
        VStack(spacing: 3) {
            GeometryReader { geo in
                let width = max(geo.size.width, 1)
                let thumbSize: CGFloat = (dragRatio != nil || isHovered) ? 12 : 10
                let fillWidth = max(width * activeRatio, 4)
                let thumbX = min(max(width * activeRatio, thumbSize / 2), width - thumbSize / 2)

                ZStack(alignment: .leading) {
                    Capsule()
                        .fill(Color.primary.opacity(0.14))
                        .frame(height: 4)

                    Capsule()
                        .fill(palette.textPrimary.opacity(0.88))
                        .frame(width: fillWidth, height: 4)

                    Circle()
                        .fill(palette.textPrimary)
                        .frame(width: thumbSize, height: thumbSize)
                        .overlay(
                            Circle().strokeBorder(Color.primary.opacity(0.18), lineWidth: 0.75)
                        )
                        .shadow(color: .black.opacity(0.22), radius: 2, y: 1)
                        .position(x: thumbX, y: geo.size.height / 2)
                }
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { value in
                            let ratio = min(max(Double(value.location.x / width), 0), 1)
                            dragRatio = ratio
                        }
                        .onEnded { value in
                            let ratio = min(max(Double(value.location.x / width), 0), 1)
                            dragRatio = nil
                            onSeek(ratio * durationSeconds)
                        }
                )
            }
            .frame(height: 16)
            .onHover { hovering in
                withAnimation(.easeOut(duration: 0.12)) {
                    isHovered = hovering
                }
            }
            .accessibilityRepresentation {
                Slider(
                    value: Binding(
                        get: { displayPosition },
                        set: { newPos in
                            onSeek(min(max(newPos, 0), durationSeconds))
                        }
                    ),
                    in: 0...max(durationSeconds, 1)
                )
            }

            HStack {
                Text(NowPlayingParser.formatTime(displayPosition))
                Spacer()
                Text(NowPlayingParser.formatTime(durationSeconds))
            }
            .font(.system(size: 10.5).monospacedDigit())
            .foregroundStyle(.secondary)
        }
        .padding(.horizontal, 2)
    }
}
