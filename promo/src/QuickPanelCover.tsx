import React from "react";
import { AbsoluteFill } from "remotion";
import { C, FONT_EN, fontForLocale, type PromoLocale } from "./theme";
import { LogoMark } from "./components";
import { PhoneShadeMockup } from "./PhoneShadeMockup";
import { getCopy } from "./i18n";
import type { CoverAspect } from "./Cover";

export interface QuickPanelCoverProps {
  locale?: PromoLocale;
  aspect?: CoverAspect;
}

/**
 * Dedicated Quick Panel feature video cover/thumbnail in 3 platform ratios:
 * - 16:9 (1920x1080) landscape
 * - 4:3  (1600x1200) classic feed
 * - 3:4  (1200x1600) vertical portrait
 *
 * Static before -> after two-screenshot layout:
 * Left phone shows the authentic pulled-down Control Center (with 1x1 circular CozyTing tile + tap ring);
 * Right phone shows the popped-up frosted floating control card over the current app + glowing side volume key.
 */
export const QuickPanelCover: React.FC<QuickPanelCoverProps> = ({ locale = "zh", aspect = "16x9" }) => {
  const intro = getCopy(locale).intro;
  const copy = getCopy(locale).quickPanelVideo;
  const fontMain = fontForLocale(locale);
  const pillColors = [C.coral, C.blue, C.emerald] as const;

  if (aspect === "3x4") {
    const width = 1200;
    const height = 1600;
    const logoSize = 104;
    const headlineSize = locale === "en" ? 64 : locale === "ja" ? 60 : 76;

    return (
      <AbsoluteFill style={{ background: C.bg, overflow: "hidden", width, height }}>
        <AbsoluteFill
          style={{
            background:
              "radial-gradient(circle at 50% 18%, rgba(229,109,72,0.18) 0%, rgba(255,209,102,0.11) 20%, rgba(229,109,72,0) 46%), radial-gradient(circle at 50% 72%, rgba(76,141,255,0.20) 0%, rgba(52,211,153,0.08) 32%, rgba(46,108,246,0) 58%)",
          }}
        />

        <svg width={width} height={height} style={{ position: "absolute", inset: 0, pointerEvents: "none" }}>
          <circle cx={width / 2} cy={200} r={240} fill="none" stroke="rgba(255,209,102,0.08)" strokeWidth={1.5} />
          <circle cx={width / 2} cy={200} r={390} fill="none" stroke="rgba(229,109,72,0.08)" strokeWidth={1.4} />
        </svg>

        {/* Top Centered Brand + New Badge + Big 2-Line Headline + 3 Capability Pills */}
        <div
          style={{
            position: "absolute",
            left: 56,
            right: 56,
            top: 66,
            display: "flex",
            flexDirection: "column",
            alignItems: "center",
            textAlign: "center",
          }}
        >
          <div style={{ display: "flex", alignItems: "center", gap: 18 }}>
            <LogoMark size={logoSize} rings={1} core={1} play={1} arc={1} pulse={0.3} />
            <div style={{ display: "flex", flexDirection: "column", alignItems: "flex-start", gap: 7 }}>
              <div
                style={{
                  padding: "5px 16px",
                  borderRadius: 999,
                  background: "rgba(229,109,72,0.20)",
                  border: "1.5px solid rgba(229,109,72,0.70)",
                  fontFamily: fontMain,
                  fontSize: 19,
                  fontWeight: 700,
                  color: "#FFA687",
                }}
              >
                {copy.coverBadge}
              </div>
              <div style={{ display: "flex", alignItems: "baseline", gap: 12 }}>
                <span
                  style={{
                    fontFamily: intro.brandSecondary ? fontMain : FONT_EN,
                    fontSize: 50,
                    fontWeight: 800,
                    color: "#FFFFFF",
                    lineHeight: 1.05,
                  }}
                >
                  {intro.brandPrimary}
                </span>
                {intro.brandSecondary ? (
                  <span style={{ fontFamily: FONT_EN, fontSize: 28, fontWeight: 600, color: C.ink2 }}>
                    {intro.brandSecondary}
                  </span>
                ) : null}
              </div>
            </div>
          </div>

          <div
            style={{
              marginTop: 30,
              fontFamily: fontMain,
              fontSize: headlineSize,
              fontWeight: 800,
              color: "#FFFFFF",
              lineHeight: 1.16,
              letterSpacing: locale === "en" ? -1 : 1.5,
            }}
          >
            <div>{copy.coverHeadline3x4[0]}</div>
            <div style={{ color: "#FFE6C7" }}>{copy.coverHeadline3x4[1]}</div>
          </div>

          <div style={{ marginTop: 26, display: "flex", justifyContent: "center", flexWrap: "wrap", gap: 12 }}>
            {copy.coverPills.map((label, i) => (
              <div
                key={i}
                style={{
                  padding: "9px 20px",
                  borderRadius: 999,
                  background: "rgba(21,26,36,0.92)",
                  border: "1px solid rgba(255,255,255,0.16)",
                  fontFamily: fontMain,
                  fontSize: 19,
                  fontWeight: 600,
                  color: C.ink,
                  display: "flex",
                  alignItems: "center",
                  gap: 9,
                }}
              >
                <span style={{ width: 9, height: 9, borderRadius: 999, background: pillColors[i] }} />
                {label}
              </div>
            ))}
          </div>
        </div>

        {/* Bottom Two-Screenshot Before -> After Phones: Control Center (1x1 Tile) -> Popped Floating Card */}
        <div
          style={{
            position: "absolute",
            left: 74,
            top: 562,
            transform: "rotate(-3deg)",
            zIndex: 12,
          }}
        >
          <PhoneShadeMockup
            locale={locale}
            mode="control-center"
            width={480}
            shadeOpen={1}
            tapProgress={0.42}
            panelPop={0}
          />
        </div>

        {/* Clean coral arrow in the gap between left & right phone screenshots */}
        <svg width={112} height={74} viewBox="0 0 112 74" style={{ position: "absolute", left: 536, top: 892, zIndex: 28 }}>
          <path d="M12 44 C38 20, 68 20, 94 40" fill="none" stroke={C.coral} strokeWidth={7} strokeLinecap="round" />
          <path d="M76 24 L98 41 L74 49" fill="none" stroke={C.coral} strokeWidth={7} strokeLinecap="round" strokeLinejoin="round" />
        </svg>

        <div
          style={{
            position: "absolute",
            right: 70,
            top: 598,
            transform: "rotate(2.5deg)",
            zIndex: 18,
          }}
        >
          <PhoneShadeMockup
            locale={locale}
            mode="control-center"
            width={480}
            shadeOpen={0}
            panelPop={1}
            volPress={0.85}
          />
        </div>

        <AbsoluteFill
          style={{
            pointerEvents: "none",
            background: "radial-gradient(ellipse 84% 80% at 50% 48%, rgba(0,0,0,0) 58%, rgba(0,0,0,0.46) 100%)",
          }}
        />
      </AbsoluteFill>
    );
  }

  // 16:9 (1920x1080) & 4:3 (1600x1200)
  const is4x3 = aspect === "4x3";
  const width = is4x3 ? 1600 : 1920;
  const height = is4x3 ? 1200 : 1080;

  const logoSize = is4x3 ? 112 : 122;
  const leftX = is4x3 ? 72 : 96;
  const leftTop = is4x3 ? 210 : 172;
  const leftMaxW = is4x3 ? 650 : 810;
  const headlineSize = is4x3
    ? locale === "en"
      ? 56
      : locale === "ja"
        ? 54
        : 68
    : locale === "en"
      ? 68
      : locale === "ja"
        ? 64
        : 80;

  const phoneW = is4x3 ? 386 : 416;

  return (
    <AbsoluteFill style={{ background: C.bg, overflow: "hidden", width, height }}>
      <AbsoluteFill
        style={{
          background:
            "radial-gradient(circle at 20% 34%, rgba(229,109,72,0.18) 0%, rgba(255,209,102,0.11) 18%, rgba(229,109,72,0) 44%), radial-gradient(circle at 74% 54%, rgba(76,141,255,0.20) 0%, rgba(52,211,153,0.08) 28%, rgba(46,108,246,0) 52%)",
        }}
      />

      <svg width={width} height={height} style={{ position: "absolute", inset: 0, pointerEvents: "none" }}>
        <circle cx={leftX + logoSize * 0.5} cy={leftTop + logoSize * 0.5} r={220} fill="none" stroke="rgba(255,209,102,0.08)" strokeWidth={1.5} />
        <circle cx={leftX + logoSize * 0.5} cy={leftTop + logoSize * 0.5} r={370} fill="none" stroke="rgba(229,109,72,0.08)" strokeWidth={1.4} />
      </svg>

      {/* Left Column */}
      <div style={{ position: "absolute", left: leftX, top: leftTop, maxWidth: leftMaxW }}>
        <div style={{ display: "flex", alignItems: "center", gap: 20 }}>
          <LogoMark size={logoSize} rings={1} core={1} play={1} arc={1} pulse={0.35} />
          <div style={{ display: "flex", flexDirection: "column", gap: 9 }}>
            <div
              style={{
                alignSelf: "flex-start",
                padding: "6px 18px",
                borderRadius: 999,
                background: "rgba(229,109,72,0.20)",
                border: "1.5px solid rgba(229,109,72,0.72)",
                fontFamily: fontMain,
                fontSize: is4x3 ? 19 : 21,
                fontWeight: 700,
                color: "#FFA687",
              }}
            >
              {copy.coverBadge}
            </div>
            <div style={{ display: "flex", alignItems: "baseline", gap: 14 }}>
              <span
                style={{
                  fontFamily: intro.brandSecondary ? fontMain : FONT_EN,
                  fontSize: is4x3 ? 52 : 60,
                  fontWeight: 800,
                  color: "#FFFFFF",
                  lineHeight: 1.05,
                }}
              >
                {intro.brandPrimary}
              </span>
              {intro.brandSecondary ? (
                <span style={{ fontFamily: FONT_EN, fontSize: is4x3 ? 28 : 32, fontWeight: 600, color: C.ink2 }}>
                  {intro.brandSecondary}
                </span>
              ) : null}
            </div>
          </div>
        </div>

        <div
          style={{
            marginTop: is4x3 ? 46 : 42,
            fontFamily: fontMain,
            fontSize: headlineSize,
            fontWeight: 800,
            color: "#FFFFFF",
            lineHeight: 1.15,
            letterSpacing: locale === "en" ? -1.2 : 1.5,
          }}
        >
          <div>{copy.coverHeadline3x4[0]}</div>
          <div style={{ color: "#FFE6C7" }}>{copy.coverHeadline3x4[1]}</div>
        </div>

        <div
          style={{
            marginTop: is4x3 ? 22 : 20,
            fontFamily: fontMain,
            fontSize: is4x3 ? 20 : 24,
            fontWeight: 450,
            color: "#B8C3D4",
            lineHeight: 1.48,
            maxWidth: leftMaxW,
          }}
        >
          {copy.coverSubtitle}
        </div>

        <div style={{ marginTop: is4x3 ? 46 : 42, display: "flex", flexWrap: "wrap", gap: 14 }}>
          {copy.coverPills.map((label, i) => (
            <div
              key={i}
              style={{
                padding: "11px 22px",
                borderRadius: 999,
                background: "rgba(21,26,36,0.92)",
                border: "1px solid rgba(255,255,255,0.16)",
                fontFamily: fontMain,
                fontSize: 20,
                fontWeight: 600,
                color: C.ink,
                display: "flex",
                alignItems: "center",
                gap: 10,
                whiteSpace: "nowrap",
              }}
            >
              <span
                style={{
                  width: 10,
                  height: 10,
                  borderRadius: 999,
                  background: pillColors[i],
                  boxShadow: `0 0 10px ${pillColors[i]}`,
                }}
              />
              {label}
            </div>
          ))}
        </div>
      </div>

      {/* Right Stage: Two Before -> After Phone Screenshots (1x1 CozyTing Tile -> Popped Floating Card) */}
      <div
        style={{
          position: "absolute",
          left: is4x3 ? 758 : 950,
          top: is4x3 ? 132 : 84,
          transform: "rotate(-3.5deg)",
          zIndex: 12,
        }}
      >
        <PhoneShadeMockup
          locale={locale}
          mode="control-center"
          width={phoneW}
          shadeOpen={1}
          tapProgress={0.42}
          panelPop={0}
        />
      </div>

      {/* Crisp coral arrow in the gap between the two phone screenshots */}
      <svg
        width={102}
        height={66}
        viewBox="0 0 102 66"
        style={{
          position: "absolute",
          left: is4x3 ? 1118 : 1344,
          top: is4x3 ? 488 : 456,
          zIndex: 28,
        }}
      >
        <path d="M12 40 C36 18, 64 18, 86 36" fill="none" stroke={C.coral} strokeWidth={6.5} strokeLinecap="round" />
        <path d="M68 20 L89 37 L66 44" fill="none" stroke={C.coral} strokeWidth={6.5} strokeLinecap="round" strokeLinejoin="round" />
      </svg>

      <div
        style={{
          position: "absolute",
          left: is4x3 ? 1166 : 1418,
          top: is4x3 ? 176 : 124,
          transform: "rotate(2.5deg)",
          zIndex: 18,
        }}
      >
        <PhoneShadeMockup
          locale={locale}
          mode="control-center"
          width={phoneW}
          shadeOpen={0}
          panelPop={1}
          volPress={0.85}
        />
      </div>

      <AbsoluteFill
        style={{
          pointerEvents: "none",
          background: "radial-gradient(ellipse 80% 78% at 50% 48%, rgba(0,0,0,0) 58%, rgba(0,0,0,0.48) 100%)",
        }}
      />
    </AbsoluteFill>
  );
};
