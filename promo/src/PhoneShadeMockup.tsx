import React from "react";
import { Img, staticFile } from "remotion";
import { C, FONT_EN, FONT_MONO, fontForLocale, uiImg, lerp, type PromoLocale } from "./theme";
import { getCopy } from "./i18n";

/** Minimal crisp monochrome cozy-house glyph matching Android ic_stat_miplay.xml */
export const HouseGlyph: React.FC<{ size?: number; color?: string }> = ({ size = 24, color = "#FFFFFF" }) => (
  <svg width={size} height={size} viewBox="0 0 24 24" fill="none">
    <path d="M4.2 11.2L12 5.2L19.8 11.2" stroke={color} strokeWidth={2.2} strokeLinecap="round" strokeLinejoin="round" />
    <path
      d="M6.4 10.6V17.8C6.4 19 7.3 19.8 8.5 19.8H15.5C16.7 19.8 17.6 19 17.6 17.8V10.6"
      stroke={color}
      strokeWidth={2}
      strokeLinecap="round"
      strokeLinejoin="round"
    />
    <circle cx={12} cy={14.5} r={2.2} fill={color} />
    <path d="M16.2 4.8V7.4" stroke={color} strokeWidth={2} strokeLinecap="round" />
  </svg>
);

/** Small crisp system icons for authentic Android Control Center (HyperOS / HarmonyOS / ColorOS style) */
const SysIcon: React.FC<{ kind: string; size?: number; color?: string }> = ({ kind, size = 20, color = "#E2E8F0" }) => {
  switch (kind) {
    case "wifi":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2.2} strokeLinecap="round">
          <path d="M2.5 9.2a14 14 0 0 1 19 0" />
          <path d="M6 12.8a9 9 0 0 1 12 0" />
          <path d="M9.6 16.4a4 4 0 0 1 4.8 0" />
          <circle cx={12} cy={19.5} r={1.3} fill={color} stroke="none" />
        </svg>
      );
    case "signal":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2.2} strokeLinecap="round">
          <path d="M5 19v-3" />
          <path d="M9.5 19v-6" />
          <path d="M14 19v-9.5" />
          <path d="M18.5 19V6" />
        </svg>
      );
    case "bt":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <path d="M7 7l10 10-5 4V3l5 4L7 17" />
        </svg>
      );
    case "torch":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <path d="M8 3h8v4l-2 3v11h-4V10L8 7V3z" />
          <path d="M12 13v2" />
        </svg>
      );
    case "mute":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <path d="M18 8a6 6 0 0 0-10-4.4" />
          <path d="M6 10v4l-2 2h12" />
          <path d="M3 3l18 18" />
        </svg>
      );
    case "rotate":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <path d="M20 12a8 8 0 1 1-2.4-5.7" />
          <path d="M20 4v5h-5" />
        </svg>
      );
    case "shot":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <circle cx={6.5} cy={7.5} r={2.5} />
          <circle cx={6.5} cy={16.5} r={2.5} />
          <path d="M8.8 9L19 17" />
          <path d="M8.8 15L19 7" />
        </svg>
      );
    case "loc":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <path d="M12 21s6-5.4 6-11a6 6 0 1 0-12 0c0 5.6 6 11 6 11z" />
          <circle cx={12} cy={10} r={2.2} />
        </svg>
      );
    case "eye":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <path d="M2 12s3.8-6 10-6 10 6 10 6-3.8 6-10 6-10-6-10-6z" />
          <circle cx={12} cy={12} r={2.8} />
        </svg>
      );
    case "bat":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <rect x={3} y={7} width={16} height={10} rx={2.5} />
          <path d="M21 10v4" />
          <path d="M10.5 9.5l-2 3h3l-1.5 2.5" />
        </svg>
      );
    case "dnd":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <path d="M19 14.5A7.5 7.5 0 0 1 9.5 5a7.5 7.5 0 1 0 9.5 9.5z" />
        </svg>
      );
    case "plane":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <path d="M12 3v18M4 13l8-3 8 3M8 20l4-2 4 2" />
        </svg>
      );
    case "sun":
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round">
          <circle cx={12} cy={12} r={4} />
          <path d="M12 3v2M12 19v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M3 12h2M19 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4" />
        </svg>
      );
    default:
      return (
        <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke={color} strokeWidth={2} strokeLinecap="round" strokeLinejoin="round">
          <path d="M11 5L6 9H3v6h3l5 4V5z" />
          <path d="M15.5 8.5a5 5 0 0 1 0 7" />
        </svg>
      );
  }
};

// Logical phone screen size (matches modern flagship 19.5:9 ratio)
const LOG_W = 390;
const LOG_H = 844;
// Exact floating card crop inside 678x1510 09-dark.png (measured via pixel scan: x=43..634, y=336..1173)
const CARD_X = 43;
const CARD_Y = 336;
const CARD_W = 592;
const CARD_H = 838;
const IMG_W = 678;
const IMG_H = 1510;

/** Standalone frosted floating QuickCastPanel cutout (without a second phone bezel — ideal for cover pop-outs). */
export const FloatingCardCutout: React.FC<{
  locale: PromoLocale;
  width: number;
  borderGlow?: string;
}> = ({ locale, width, borderGlow = "rgba(255,255,255,0.28)" }) => {
  const s = width / CARD_W;
  const height = CARD_H * s;
  return (
    <div
      style={{
        position: "relative",
        width,
        height,
        borderRadius: Math.round(36 * s),
        overflow: "hidden",
        boxShadow: `0 38px 90px rgba(0,0,0,0.72), 0 0 0 2px ${borderGlow}, 0 0 46px rgba(76,141,255,0.22)`,
        background: "#131A29",
      }}
    >
      <Img
        src={staticFile(uiImg(locale, "09-dark.png"))}
        style={{
          position: "absolute",
          left: -CARD_X * s,
          top: -CARD_Y * s,
          width: IMG_W * s,
          height: IMG_H * s,
          maxWidth: "none",
        }}
      />
    </div>
  );
};

export interface PhoneShadeMockupProps {
  locale: PromoLocale;
  mode: "control-center" | "notification";
  /** Display width of the entire phone mockup in px (internal logical screen is 390x844). */
  width: number;
  /** 0 = browsing underlying app, 1 = Control Center / Notification shade fully pulled down */
  shadeOpen: number;
  /** 0 = idle, 0..1 = animated swipe-down finger indicator progress */
  swipeFinger?: number;
  /** 0 = not tapped, 0..1 = animated tap ripple & press on 1x1 CozyTing tile / notification */
  tapProgress?: number;
  /** 0 = hidden, 1 = real CozyTing frosted floating control panel popped up over the underlying app */
  panelPop: number;
  /** Optional hardware volume key highlight press (0..1) + live readout */
  volPress?: number;
  volPct?: number;
  showVolBadge?: boolean;
}

/**
 * Single high-fidelity interactive Android phone frame simulating:
 *   1. Underlying app (browsing short video feed — clearly NOT inside CozyTing)
 *   2. Pull-down gesture -> Authentic Control Center (with 1x1 circular CozyTing tile) OR Notification Shade
 *   3. Tap on 1x1 CozyTing tile / notification -> Shade dismisses -> Real frosted QuickCastPanelActivity card pops up!
 */
export const PhoneShadeMockup: React.FC<PhoneShadeMockupProps> = ({
  locale,
  mode,
  width,
  shadeOpen,
  swipeFinger = 0,
  tapProgress = 0,
  panelPop,
  volPress = 0,
  volPct = 58,
  showVolBadge = false,
}) => {
  const fontMain = fontForLocale(locale);
  const qp = getCopy(locale).quickPanel;
  const s = getCopy(locale).quickPanelVideo.shade;

  const scale = width / (LOG_W + 24);
  const outerW = (LOG_W + 24) * scale;
  const outerH = (LOG_H + 24) * scale;

  const shadeVis = Math.max(0, Math.min(1, shadeOpen * (1 - panelPop * 1.15)));
  const shadeTranslateY = lerp(-LOG_H * 0.96, 0, shadeVis);

  const backdropBlur = Math.max(shadeVis * 18, panelPop * 14);
  const backdropDim = Math.max(shadeVis * 0.56, panelPop * 0.42);
  const tapDip = tapProgress > 0 && tapProgress < 0.7 ? Math.sin((tapProgress / 0.7) * Math.PI) : 0;

  const cardDispW = 344;
  const cardScale = cardDispW / CARD_W;
  const cardDispH = CARD_H * cardScale;

  // Center coordinates of tap target inside logical 390x844 screen:
  // Control Center: 1x1 circular CozyTing tile sits in Row 4, Column 2 -> exact center (150, 396)
  // Notification Shade: CozyTing casting notification card -> exact center (195, 342)
  const tapTargetX = mode === "control-center" ? 150 : 195;
  const tapTargetY = mode === "control-center" ? 396 : 342;

  return (
    <div style={{ position: "relative", width: outerW, height: outerH }}>
      <div
        style={{
          width: LOG_W + 24,
          height: LOG_H + 24,
          transform: `scale(${scale})`,
          transformOrigin: "top left",
          borderRadius: 56,
          padding: 12,
          background: "linear-gradient(155deg, #32394A 0%, #171B24 48%, #0E1118 100%)",
          boxShadow: "0 44px 100px rgba(0,0,0,0.68), inset 0 0 0 1.5px rgba(255,255,255,0.16)",
          position: "relative",
        }}
      >
        {/* Right-edge hardware buttons (Volume rocker + Power button) */}
        <div
          style={{
            position: "absolute",
            right: -6,
            top: 196,
            width: 7,
            height: 98,
            borderRadius: "0 5px 5px 0",
            background: volPress > 0.08 ? C.emerald : "#3B4354",
            boxShadow: volPress > 0.08 ? "0 0 22px rgba(52,211,153,0.95)" : "none",
            transform: `translateX(${volPress * -2}px)`,
          }}
        />
        <div
          style={{
            position: "absolute",
            right: -5,
            top: 326,
            width: 6,
            height: 58,
            borderRadius: "0 4px 4px 0",
            background: "#2C3240",
          }}
        />

        {/* Floating Hardware Volume Badge beside volume rocker */}
        {showVolBadge && (
          <div
            style={{
              position: "absolute",
              right: -148,
              top: 214,
              padding: "9px 16px",
              borderRadius: 14,
              background: "rgba(15,23,42,0.95)",
              border: "2px solid rgba(52,211,153,0.92)",
              boxShadow: "0 14px 34px rgba(0,0,0,0.58)",
              display: "flex",
              alignItems: "center",
              gap: 8,
              transform: `scale(${1 + volPress * 0.08})`,
              whiteSpace: "nowrap",
              zIndex: 50,
            }}
          >
            <span style={{ fontFamily: FONT_MONO, fontSize: 16, fontWeight: 800, color: "#6EE7B7" }}>VOL +</span>
            <span style={{ fontFamily: FONT_MONO, fontSize: 18, fontWeight: 800, color: "#FFFFFF" }}>{volPct}%</span>
          </div>
        )}

        {/* Inner clipped phone screen (390x844) */}
        <div
          style={{
            width: LOG_W,
            height: LOG_H,
            borderRadius: 45,
            overflow: "hidden",
            position: "relative",
            background: "#0B1020",
          }}
        >
          {/* LAYER 1: Underlying App (Short Video Feed) */}
          <div
            style={{
              position: "absolute",
              inset: 0,
              background: "linear-gradient(165deg, #1E3254 0%, #3A2449 48%, #161826 100%)",
              filter: backdropBlur > 0.2 ? `blur(${backdropBlur.toFixed(1)}px)` : "none",
              transform: `scale(${1 + backdropBlur * 0.0025})`,
            }}
          >
            <div
              style={{
                position: "absolute",
                inset: 0,
                background:
                  "radial-gradient(circle at 68% 30%, rgba(251,146,60,0.42) 0%, rgba(251,146,60,0) 42%), radial-gradient(circle at 26% 62%, rgba(56,189,248,0.28) 0%, rgba(56,189,248,0) 46%)",
              }}
            />
            <svg width={LOG_W} height={LOG_H} viewBox="0 0 390 844" style={{ position: "absolute", inset: 0, opacity: 0.72 }}>
              <path d="M0 540 L120 390 L235 510 L320 420 L390 500 L390 844 L0 844 Z" fill="rgba(15,23,42,0.55)" />
              <path d="M0 610 L160 475 L290 580 L390 515 L390 844 L0 844 Z" fill="rgba(11,15,28,0.82)" />
              <circle cx={268} cy={248} r={42} fill="rgba(255,214,130,0.34)" />
              <circle cx={268} cy={248} r={22} fill="rgba(255,230,170,0.62)" />
            </svg>

            <div
              style={{
                position: "absolute",
                top: 56,
                left: 0,
                right: 0,
                display: "flex",
                justifyContent: "center",
                fontFamily: fontMain,
                fontSize: 16,
                fontWeight: 600,
                color: "rgba(255,255,255,0.65)",
              }}
            >
              <span>{s.appFeedTag}</span>
            </div>

            <div
              style={{
                position: "absolute",
                right: 16,
                bottom: 138,
                display: "flex",
                flexDirection: "column",
                alignItems: "center",
                gap: 20,
              }}
            >
              {[
                { label: "12.8w", color: "#FB7185" },
                { label: "1.4k", color: "#E2E8F0" },
                { label: "3.9k", color: "#FBBF24" },
              ].map((btn, i) => (
                <div key={i} style={{ display: "flex", flexDirection: "column", alignItems: "center", gap: 4 }}>
                  <div
                    style={{
                      width: 42,
                      height: 42,
                      borderRadius: 999,
                      background: "rgba(15,23,42,0.48)",
                      border: "1px solid rgba(255,255,255,0.18)",
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "center",
                    }}
                  >
                    <div style={{ width: 16, height: 16, borderRadius: 999, background: btn.color }} />
                  </div>
                  <span style={{ fontFamily: FONT_EN, fontSize: 11, fontWeight: 600, color: "#E2E8F0" }}>{btn.label}</span>
                </div>
              ))}
            </div>

            <div style={{ position: "absolute", left: 18, right: 82, bottom: 92 }}>
              <div style={{ fontFamily: fontMain, fontSize: 16, fontWeight: 700, color: "#FFFFFF" }}>{s.appFeedTitle}</div>
              <div style={{ marginTop: 6, width: 210, height: 8, borderRadius: 4, background: "rgba(255,255,255,0.28)" }} />
            </div>
            <div
              style={{
                position: "absolute",
                left: 0,
                right: 0,
                bottom: 0,
                height: 68,
                background: "rgba(8,11,18,0.86)",
                borderTop: "1px solid rgba(255,255,255,0.08)",
                display: "flex",
                alignItems: "center",
                justifyContent: "space-around",
                paddingBottom: 10,
              }}
            >
              {[0, 1, 2, 3, 4].map((k) => (
                <div
                  key={k}
                  style={{
                    width: k === 2 ? 36 : 20,
                    height: k === 2 ? 24 : 20,
                    borderRadius: k === 2 ? 8 : 6,
                    background: k === 2 ? "rgba(255,255,255,0.85)" : "rgba(255,255,255,0.22)",
                  }}
                />
              ))}
            </div>
          </div>

          <div
            style={{
              position: "absolute",
              inset: 0,
              background: `rgba(8, 12, 22, ${backdropDim.toFixed(3)})`,
              pointerEvents: "none",
            }}
          />

          {/* LAYER 2: Top System Status Bar */}
          <div
            style={{
              position: "absolute",
              top: 0,
              left: 0,
              right: 0,
              height: 44,
              padding: "12px 24px 0",
              display: "flex",
              alignItems: "center",
              justifyContent: "space-between",
              zIndex: 35,
            }}
          >
            <div style={{ display: "flex", alignItems: "center", gap: 6 }}>
              <span style={{ fontFamily: FONT_EN, fontSize: 15, fontWeight: 700, color: "#FFFFFF" }}>21:30</span>
              <HouseGlyph size={14} color="rgba(255,255,255,0.9)" />
            </div>
            <div
              style={{
                width: 14,
                height: 14,
                borderRadius: 999,
                background: "#05070C",
                border: "1px solid rgba(255,255,255,0.08)",
              }}
            />
            <div style={{ display: "flex", alignItems: "center", gap: 7 }}>
              <span style={{ fontFamily: FONT_EN, fontSize: 12, fontWeight: 700, color: "#FFFFFF" }}>5G</span>
              <SysIcon kind="wifi" size={14} color="#FFFFFF" />
              <div
                style={{
                  width: 24,
                  height: 12,
                  borderRadius: 3.5,
                  border: "1.4px solid rgba(255,255,255,0.85)",
                  padding: 1.5,
                  display: "flex",
                  alignItems: "center",
                }}
              >
                <div style={{ width: "84%", height: "100%", borderRadius: 1.5, background: "#34D399" }} />
              </div>
            </div>
          </div>

          {/* LAYER 3A: Authentic Android Control Center with standard 1x1 circular CozyTing Quick Settings Tile */}
          {mode === "control-center" && shadeVis > 0.005 && (
            <div
              style={{
                position: "absolute",
                inset: 0,
                transform: `translateY(${shadeTranslateY}px)`,
                opacity: Math.min(1, shadeVis * 1.4),
                background: "linear-gradient(180deg, rgba(16,22,36,0.92) 0%, rgba(13,18,30,0.88) 78%, rgba(10,14,24,0.82) 100%)",
                padding: "56px 18px 26px",
                display: "flex",
                flexDirection: "column",
                gap: 14,
                zIndex: 25,
              }}
            >
              {/* Header: Big clock + date */}
              <div style={{ display: "flex", alignItems: "baseline", justifyContent: "space-between", padding: "0 4px" }}>
                <div>
                  <div style={{ fontFamily: FONT_EN, fontSize: 32, fontWeight: 700, color: "#FFFFFF", lineHeight: 1 }}>21:30</div>
                  <div style={{ fontFamily: fontMain, fontSize: 12, fontWeight: 500, color: "#94A3B8", marginTop: 4 }}>
                    {s.dateLabel}
                  </div>
                </div>
                <div style={{ display: "flex", gap: 8 }}>
                  <div style={{ width: 32, height: 32, borderRadius: 999, background: "rgba(255,255,255,0.10)" }} />
                  <div style={{ width: 32, height: 32, borderRadius: 999, background: "rgba(255,255,255,0.10)" }} />
                </div>
              </div>

              {/* Row 1: WLAN + 5G Mobile Data */}
              <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr", gap: 12 }}>
                <div
                  style={{
                    height: 66,
                    borderRadius: 22,
                    background: "linear-gradient(135deg, #2563EB 0%, #3B82F6 100%)",
                    padding: "0 14px",
                    display: "flex",
                    alignItems: "center",
                    gap: 11,
                  }}
                >
                  <div
                    style={{
                      width: 36,
                      height: 36,
                      borderRadius: 999,
                      background: "rgba(255,255,255,0.22)",
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "center",
                      flexShrink: 0,
                    }}
                  >
                    <SysIcon kind="wifi" size={19} color="#FFFFFF" />
                  </div>
                  <div>
                    <div style={{ fontFamily: fontMain, fontSize: 14, fontWeight: 700, color: "#FFFFFF" }}>{s.wifiTitle}</div>
                    <div style={{ fontFamily: FONT_EN, fontSize: 11, color: "rgba(255,255,255,0.85)", marginTop: 2 }}>{s.wifiSub}</div>
                  </div>
                </div>

                <div
                  style={{
                    height: 66,
                    borderRadius: 22,
                    background: "linear-gradient(135deg, #10B981 0%, #059669 100%)",
                    padding: "0 14px",
                    display: "flex",
                    alignItems: "center",
                    gap: 11,
                  }}
                >
                  <div
                    style={{
                      width: 36,
                      height: 36,
                      borderRadius: 999,
                      background: "rgba(255,255,255,0.22)",
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "center",
                      flexShrink: 0,
                    }}
                  >
                    <SysIcon kind="signal" size={19} color="#FFFFFF" />
                  </div>
                  <div>
                    <div style={{ fontFamily: fontMain, fontSize: 14, fontWeight: 700, color: "#FFFFFF" }}>{s.mobileTitle}</div>
                    <div style={{ fontFamily: fontMain, fontSize: 11, color: "rgba(255,255,255,0.85)", marginTop: 2 }}>{s.mobileSub}</div>
                  </div>
                </div>
              </div>

              {/* Row 2: Brightness & System Volume capsule sliders */}
              <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr", gap: 12 }}>
                {[
                  { kind: "sun", pct: 74 },
                  { kind: "vol", pct: 58 },
                ].map((bar, idx) => (
                  <div
                    key={idx}
                    style={{
                      height: 46,
                      borderRadius: 18,
                      background: "rgba(255,255,255,0.11)",
                      position: "relative",
                      overflow: "hidden",
                      display: "flex",
                      alignItems: "center",
                      paddingLeft: 14,
                    }}
                  >
                    <div
                      style={{
                        position: "absolute",
                        left: 0,
                        top: 0,
                        bottom: 0,
                        width: `${bar.pct}%`,
                        background: "rgba(255,255,255,0.88)",
                        borderRadius: 18,
                      }}
                    />
                    <div style={{ position: "relative", zIndex: 2 }}>
                      <SysIcon kind={bar.kind} size={18} color="#111827" />
                    </div>
                  </div>
                ))}
              </div>

              {/* Row 3: 4 standard 1x1 circular tiles */}
              <div style={{ display: "grid", gridTemplateColumns: "repeat(4, 1fr)", gap: 10, marginTop: 4 }}>
                {[
                  { kind: "bt", label: s.tileBluetooth, on: true },
                  { kind: "torch", label: s.tileFlashlight, on: false },
                  { kind: "mute", label: s.tileMute, on: false },
                  { kind: "rotate", label: s.tileRotate, on: false },
                ].map((t, i) => (
                  <div key={i} style={{ display: "flex", flexDirection: "column", alignItems: "center", gap: 6 }}>
                    <div
                      style={{
                        width: 60,
                        height: 60,
                        borderRadius: 999,
                        background: t.on ? "#3B82F6" : "rgba(255,255,255,0.12)",
                        display: "flex",
                        alignItems: "center",
                        justifyContent: "center",
                      }}
                    >
                      <SysIcon kind={t.kind} size={22} color="#FFFFFF" />
                    </div>
                    <span style={{ fontFamily: fontMain, fontSize: 11, color: "#CBD5E1", whiteSpace: "nowrap" }}>{t.label}</span>
                  </div>
                ))}
              </div>

              {/* Row 4: Standard 1x1 Grid — Column 2 is the authentic 1x1 circular CozyTing Quick Settings Tile! */}
              <div style={{ display: "grid", gridTemplateColumns: "repeat(4, 1fr)", gap: 10, marginTop: 6 }}>
                {/* Col 1: Screenshot */}
                <div style={{ display: "flex", flexDirection: "column", alignItems: "center", gap: 6 }}>
                  <div
                    style={{
                      width: 60,
                      height: 60,
                      borderRadius: 999,
                      background: "rgba(255,255,255,0.12)",
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "center",
                    }}
                  >
                    <SysIcon kind="shot" size={22} color="#FFFFFF" />
                  </div>
                  <span style={{ fontFamily: fontMain, fontSize: 11, color: "#CBD5E1", whiteSpace: "nowrap" }}>{s.tileScreenshot}</span>
                </div>

                {/* Col 2: HERO 1x1 Circular CozyTing Quick Settings Tile */}
                <div style={{ display: "flex", flexDirection: "column", alignItems: "center", gap: 6 }}>
                  <div
                    style={{
                      width: 62,
                      height: 62,
                      borderRadius: 999,
                      background: "linear-gradient(135deg, #E56D48 0%, #D95938 100%)",
                      border: "2.5px solid rgba(255,226,200,0.92)",
                      boxShadow: `0 10px 26px rgba(229,109,72,${0.55 + tapDip * 0.35}), 0 0 ${22 + tapDip * 24}px rgba(229,109,72,0.62)`,
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "center",
                      transform: `scale(${1 - tapDip * 0.1})`,
                    }}
                  >
                    <HouseGlyph size={28} color="#FFFFFF" />
                  </div>
                  <span style={{ fontFamily: fontMain, fontSize: 12, fontWeight: 800, color: "#FFE6C7", whiteSpace: "nowrap" }}>
                    {qp.tileTitle}
                  </span>
                </div>

                {/* Col 3: Location */}
                <div style={{ display: "flex", flexDirection: "column", alignItems: "center", gap: 6 }}>
                  <div
                    style={{
                      width: 60,
                      height: 60,
                      borderRadius: 999,
                      background: "#3B82F6",
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "center",
                    }}
                  >
                    <SysIcon kind="loc" size={22} color="#FFFFFF" />
                  </div>
                  <span style={{ fontFamily: fontMain, fontSize: 11, color: "#CBD5E1", whiteSpace: "nowrap" }}>{s.tileLocation}</span>
                </div>

                {/* Col 4: Eye Care */}
                <div style={{ display: "flex", flexDirection: "column", alignItems: "center", gap: 6 }}>
                  <div
                    style={{
                      width: 60,
                      height: 60,
                      borderRadius: 999,
                      background: "rgba(255,255,255,0.12)",
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "center",
                    }}
                  >
                    <SysIcon kind="eye" size={22} color="#FFFFFF" />
                  </div>
                  <span style={{ fontFamily: fontMain, fontSize: 11, color: "#CBD5E1", whiteSpace: "nowrap" }}>{s.tileEyeCare}</span>
                </div>
              </div>

              {/* Row 5: Bottom standard 1x1 system tiles (distinct icons) */}
              <div style={{ display: "grid", gridTemplateColumns: "repeat(4, 1fr)", gap: 10, marginTop: 6, opacity: 0.72 }}>
                {[
                  { kind: "bat", label: s.tileBattery },
                  { kind: "dnd", label: "DND" },
                  { kind: "plane", label: "Flight" },
                  { kind: "vol", label: "Audio" },
                ].map((t, i) => (
                  <div key={i} style={{ display: "flex", flexDirection: "column", alignItems: "center", gap: 6 }}>
                    <div
                      style={{
                        width: 56,
                        height: 56,
                        borderRadius: 999,
                        background: "rgba(255,255,255,0.10)",
                        display: "flex",
                        alignItems: "center",
                        justifyContent: "center",
                      }}
                    >
                      <SysIcon kind={t.kind} size={20} color="#CBD5E1" />
                    </div>
                  </div>
                ))}
              </div>

              {/* Bottom pull handle */}
              <div style={{ marginTop: "auto", display: "flex", justifyContent: "center", paddingBottom: 4 }}>
                <div style={{ width: 46, height: 5, borderRadius: 99, background: "rgba(255,255,255,0.34)" }} />
              </div>
            </div>
          )}

          {/* LAYER 3B: Authentic Android Notification Shade */}
          {mode === "notification" && shadeVis > 0.005 && (
            <div
              style={{
                position: "absolute",
                inset: 0,
                transform: `translateY(${shadeTranslateY}px)`,
                opacity: Math.min(1, shadeVis * 1.4),
                background: "linear-gradient(180deg, rgba(15,21,35,0.92) 0%, rgba(11,16,28,0.86) 80%, rgba(10,14,24,0.78) 100%)",
                padding: "62px 16px 26px",
                display: "flex",
                flexDirection: "column",
                gap: 14,
                zIndex: 25,
              }}
            >
              <div style={{ padding: "0 8px 6px" }}>
                <div style={{ fontFamily: FONT_EN, fontSize: 44, fontWeight: 700, color: "#FFFFFF", lineHeight: 1 }}>21:30</div>
                <div style={{ fontFamily: fontMain, fontSize: 14, fontWeight: 500, color: "#94A3B8", marginTop: 6 }}>
                  {s.dateLabel}
                </div>
              </div>

              <div
                style={{
                  borderRadius: 22,
                  background: "rgba(255,255,255,0.09)",
                  border: "1px solid rgba(255,255,255,0.10)",
                  padding: "13px 15px",
                  opacity: 0.78,
                }}
              >
                <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", marginBottom: 6 }}>
                  <div style={{ display: "flex", alignItems: "center", gap: 7 }}>
                    <div style={{ width: 18, height: 18, borderRadius: 6, background: "#22C55E" }} />
                    <span style={{ fontFamily: fontMain, fontSize: 12, fontWeight: 600, color: "#CBD5E1" }}>{s.otherNotifApp}</span>
                  </div>
                  <span style={{ fontFamily: fontMain, fontSize: 11, color: "#94A3B8" }}>{s.otherNotifTime}</span>
                </div>
                <div style={{ fontFamily: fontMain, fontSize: 14, fontWeight: 700, color: "#F1F5F9" }}>{s.otherNotifTitle}</div>
                <div style={{ fontFamily: fontMain, fontSize: 12.5, color: "#CBD5E1", marginTop: 3 }}>{s.otherNotifBody}</div>
              </div>

              <div
                style={{
                  borderRadius: 24,
                  background: "linear-gradient(145deg, rgba(30,45,78,0.96) 0%, rgba(20,30,52,0.96) 100%)",
                  border: "2px solid rgba(96,165,250,0.88)",
                  boxShadow: `0 16px 38px rgba(0,0,0,0.52), 0 0 ${22 + tapDip * 22}px rgba(76,141,255,0.42)`,
                  padding: "15px 16px",
                  transform: `scale(${1 - tapDip * 0.04})`,
                }}
              >
                <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", marginBottom: 8 }}>
                  <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
                    <div
                      style={{
                        width: 22,
                        height: 22,
                        borderRadius: 7,
                        background: C.coral,
                        display: "flex",
                        alignItems: "center",
                        justifyContent: "center",
                      }}
                    >
                      <HouseGlyph size={14} color="#FFFFFF" />
                    </div>
                    <span style={{ fontFamily: fontMain, fontSize: 12.5, fontWeight: 700, color: "#93C5FD" }}>{qp.tileTitle}</span>
                  </div>
                  <span style={{ fontFamily: fontMain, fontSize: 11.5, color: "#94A3B8" }}>{s.castNotifNow}</span>
                </div>

                <div style={{ fontFamily: fontMain, fontSize: 16, fontWeight: 800, color: "#FFFFFF" }}>{qp.notifTitle}</div>
                <div style={{ fontFamily: fontMain, fontSize: 13, fontWeight: 500, color: "#CBD5E1", marginTop: 4 }}>{qp.notifSub}</div>

                <div style={{ display: "flex", alignItems: "center", gap: 8, marginTop: 14 }}>
                  <div
                    style={{
                      padding: "7px 13px",
                      borderRadius: 999,
                      background: "rgba(76,141,255,0.34)",
                      border: "1.5px solid rgba(147,197,253,0.82)",
                      fontFamily: fontMain,
                      fontSize: 12.5,
                      fontWeight: 700,
                      color: "#FFFFFF",
                      whiteSpace: "nowrap",
                    }}
                  >
                    {qp.notifAction}
                  </div>
                  <div
                    style={{
                      padding: "7px 12px",
                      borderRadius: 999,
                      background: "rgba(255,255,255,0.10)",
                      fontFamily: fontMain,
                      fontSize: 12.5,
                      fontWeight: 600,
                      color: "#CBD5E1",
                      whiteSpace: "nowrap",
                    }}
                  >
                    {s.castNotifPause}
                  </div>
                  <div
                    style={{
                      padding: "7px 12px",
                      borderRadius: 999,
                      background: "rgba(255,255,255,0.10)",
                      fontFamily: fontMain,
                      fontSize: 12.5,
                      fontWeight: 600,
                      color: "#CBD5E1",
                      whiteSpace: "nowrap",
                    }}
                  >
                    {s.castNotifStop}
                  </div>
                </div>
              </div>

              <div style={{ marginTop: "auto", display: "flex", justifyContent: "center", paddingBottom: 4 }}>
                <div style={{ width: 46, height: 5, borderRadius: 99, background: "rgba(255,255,255,0.34)" }} />
              </div>
            </div>
          )}

          {/* LAYER 4: Animated Swipe-Down Finger Gesture Trail */}
          {swipeFinger > 0.01 && swipeFinger < 0.99 && (
            <div style={{ position: "absolute", inset: 0, pointerEvents: "none", zIndex: 40 }}>
              <div
                style={{
                  position: "absolute",
                  left: mode === "control-center" ? LOG_W * 0.74 - 4 : LOG_W * 0.26 - 4,
                  top: 32,
                  width: 8,
                  height: lerp(18, 220, swipeFinger),
                  borderRadius: 99,
                  background: "linear-gradient(180deg, rgba(255,255,255,0) 0%, rgba(255,255,255,0.75) 100%)",
                  opacity: Math.sin(swipeFinger * Math.PI),
                }}
              />
              <div
                style={{
                  position: "absolute",
                  left: mode === "control-center" ? LOG_W * 0.74 - 20 : LOG_W * 0.26 - 20,
                  top: lerp(38, 240, swipeFinger),
                  width: 40,
                  height: 40,
                  borderRadius: 999,
                  background: "rgba(255,255,255,0.28)",
                  border: "2.5px solid #FFFFFF",
                  boxShadow: "0 0 24px rgba(255,255,255,0.8)",
                  opacity: Math.sin(swipeFinger * Math.PI),
                }}
              />
            </div>
          )}

          {/* LAYER 5: Animated Tap Finger Ripple on 1x1 CozyTing Tile / Notification */}
          {tapProgress > 0.01 && tapProgress < 0.99 && shadeVis > 0.2 && (
            <div style={{ position: "absolute", inset: 0, pointerEvents: "none", zIndex: 42 }}>
              <div
                style={{
                  position: "absolute",
                  left: tapTargetX - 42 * tapProgress,
                  top: tapTargetY - 42 * tapProgress,
                  width: 84 * tapProgress,
                  height: 84 * tapProgress,
                  borderRadius: 999,
                  border: "3px solid #FFFFFF",
                  opacity: 1 - tapProgress,
                }}
              />
              <div
                style={{
                  position: "absolute",
                  left: tapTargetX - 18,
                  top: tapTargetY - 18,
                  width: 36,
                  height: 36,
                  borderRadius: 999,
                  background: "rgba(255,255,255,0.34)",
                  border: "2.5px solid #FFFFFF",
                  boxShadow: "0 0 20px rgba(255,255,255,0.85)",
                  opacity: tapProgress < 0.65 ? 1 : (1 - tapProgress) / 0.35,
                  transform: `scale(${1 - tapDip * 0.16})`,
                }}
              />
            </div>
          )}

          {/* LAYER 6: REAL CozyTing Frosted Floating Control Panel Card popping over the blurred current app! */}
          {panelPop > 0.005 && (
            <div
              style={{
                position: "absolute",
                left: (LOG_W - cardDispW) / 2,
                top: (LOG_H - cardDispH) / 2 + 8,
                width: cardDispW,
                height: cardDispH,
                borderRadius: 23,
                overflow: "hidden",
                opacity: Math.min(1, panelPop * 1.25),
                transform: `translateY(${(1 - panelPop) * 28}px) scale(${0.88 + panelPop * 0.12})`,
                boxShadow: "0 28px 66px rgba(0,0,0,0.68), 0 0 0 1.5px rgba(255,255,255,0.22)",
                zIndex: 30,
              }}
            >
              <Img
                src={staticFile(uiImg(locale, "09-dark.png"))}
                style={{
                  position: "absolute",
                  left: -CARD_X * cardScale,
                  top: -CARD_Y * cardScale,
                  width: IMG_W * cardScale,
                  height: IMG_H * cardScale,
                  maxWidth: "none",
                }}
              />
            </div>
          )}

          <div
            style={{
              position: "absolute",
              left: (LOG_W - 126) / 2,
              bottom: 10,
              width: 126,
              height: 5,
              borderRadius: 99,
              background: "rgba(255,255,255,0.48)",
              zIndex: 38,
            }}
          />
        </div>
      </div>
    </div>
  );
};
