import Foundation

/// Pure local eligibility policy for the home-panel "Delight Moment" QQ user group nudge.
///
/// Strictly zero telemetry and zero network calls:
/// - Shown only after at least 2 distinct successful cast session starts;
/// - Permanently hidden once dismissed or after interacting with the QQ group sheet from any entry;
/// - Never shown while actively casting or while an update banner occupies the popover.
public enum QQGroupNudgePolicy: Sendable {
    public static let minSuccessfulCasts: Int = 2

    public static func shouldShowHomeNudge(
        castSuccessCount: Int,
        qqGroupNudgeDismissed: Bool,
        isCasting: Bool,
        hasUpdateBanner: Bool
    ) -> Bool {
        guard castSuccessCount >= minSuccessfulCasts else { return false }
        guard !qqGroupNudgeDismissed else { return false }
        guard !isCasting else { return false }
        guard !hasUpdateBanner else { return false }
        return true
    }
}
