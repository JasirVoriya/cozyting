import React from "react";
import { AbsoluteFill, useCurrentFrame } from "remotion";
import { C, fontForLocale, prog, easeInOut, easeOut, sceneFade, type PromoLocale } from "../theme";
import { Eyebrow, Reveal } from "../components";
import { PhoneShadeMockup } from "../PhoneShadeMockup";
import { getCopy } from "../i18n";

/**
 * Scene 6 of the 66s main promo (3 bars = 360 frames / 6s):
 * ONE single large flagship phone with cinematic camera push-in / pull-back ("运镜"):
 *   Phase 1 (0..180f / 0-3s):
 *     - Camera pushes into top status bar while pulling down Control Center -> pulls back to full phone view
 *     - Camera pushes into 1x1 CozyTing tile while tapping -> pulls back to full phone view as floating card pops up
 *   Phase 2 (180..360f / 3-6s):
 *     - Camera pushes into top-left status bar while pulling down Notification Shade -> pulls back to full phone view
 *     - Camera pushes into casting notification while tapping -> pulls back to full phone view as floating card pops up
 *     - Gentle push-in toward side physical Volume +/- rocker as volume adjusts 58% -> 68%
 */
const camPulse = (f: number, inStart: number, inEnd: number, outStart: number, outEnd: number) =>
  prog(f, inStart, inEnd, easeInOut) * (1 - prog(f, outStart, outEnd, easeInOut));

export const QuickPanel: React.FC<{ dur: number; locale: PromoLocale }> = ({ dur, locale }) => {
  const f = useCurrentFrame();
  const copy = getCopy(locale).quickPanel;
  const s = getCopy(locale).quickPanelVideo.shade;
  const fontMain = fontForLocale(locale);

  const phoneIn = prog(f, 0, 22, easeOut);
  const inNotifPhase = f >= 180;

  // Phase 1 (0..180f): Pull down Control Center -> global view -> focus & tap 1x1 tile -> global pop-up -> dismiss
  const p1Swipe = prog(f, 10, 44, easeInOut);
  const p1Shade = prog(f, 12, 48, easeOut);
  const p1Tap = prog(f, 88, 116, easeOut);
  const p1Panel = prog(f, 112, 142, easeOut) * (1 - prog(f, 166, 178, easeInOut));

  // Phase 2 (180..360f): Pull down Notification Shade -> global view -> focus & tap notification -> global pop-up -> volume keys
  const p2Swipe = prog(f, 184, 214, easeInOut);
  const p2Shade = prog(f, 186, 218, easeOut);
  const p2Tap = prog(f, 250, 276, easeOut);
  const p2Panel = prog(f, 274, 302, easeOut);

  const press1 = prog(f, 310, 320, easeOut) * (1 - prog(f, 321, 332, easeInOut));
  const press2 = prog(f, 334, 344, easeOut) * (1 - prog(f, 345, 356, easeInOut));
  const volPress = Math.max(press1, press2);
  const volPct = Math.round(58 + 5 * prog(f, 312, 328, easeOut) + 5 * prog(f, 336, 352, easeOut));

  const mode = inNotifPhase ? "notification" : "control-center";
  const shadeOpen = inNotifPhase ? p2Shade : p1Shade;
  const swipeFinger = inNotifPhase ? p2Swipe : p1Swipe;
  const tapProgress = inNotifPhase ? p2Tap : p1Tap;
  const panelPop = inNotifPhase ? p2Panel : p1Panel;

  // Cinematic camera dolly pulses (non-overlapping -> exact linear focal tracking with zero arc drift)
  const phoneLeft = 1180;
  const zooms = [
    // 1. Push into top-right status bar during Control Center pull-down -> return to full phone
    { w: camPulse(f, 6, 24, 42, 58), z: 1.72, fx: phoneLeft + 240, fy: 170, tx: 1050, ty: 300 },
    // 2. Push straight onto 1x1 CozyTing circular tile during tap -> return to full phone as floating card pops
    { w: camPulse(f, 72, 90, 112, 134), z: 1.88, fx: phoneLeft + 164, fy: 470, tx: 990, ty: 510 },
    // 3. Push into top-left status bar during Notification Shade pull-down -> return to full phone
    { w: camPulse(f, 180, 196, 212, 228), z: 1.66, fx: phoneLeft + 165, fy: 170, tx: 1010, ty: 300 },
    // 4. Push into CozyTing casting notification during tap -> return to full phone as floating card pops
    { w: camPulse(f, 238, 254, 274, 294), z: 1.68, fx: phoneLeft + 210, fy: 415, tx: 1000, ty: 490 },
    // 5. Subtle accent zoom toward right-edge hardware Volume +/- rocker & badge
    { w: camPulse(f, 306, 322, 348, 360), z: 1.24, fx: phoneLeft + 340, fy: 350, tx: 1180, ty: 455 },
  ];
  const camScale = zooms.reduce((acc, q) => acc + (q.z - 1) * q.w, 1);
  const camTx = zooms.reduce((acc, q) => acc + (q.tx - q.fx * q.z) * q.w, 0);
  const camTy = zooms.reduce((acc, q) => acc + (q.ty - q.fy * q.z) * q.w, 0);
  // Smoothly fade out the left text column during close-up zooms so no clipped characters peek from the left edge
  const leftColOpacity = Math.max(0, Math.min(1, 1 - (camScale - 1.05) / 0.35));

  const activeCard = !inNotifPhase ? 0 : f < 304 ? 1 : 2;
  const stepText = !inNotifPhase
    ? f < 72
      ? s.stepPullCenter
      : f < 112
        ? s.stepTapTile
        : s.stepPanelPop
    : f < 238
      ? s.stepPullNotif
      : f < 274
        ? s.stepTapNotif
        : f < 304
          ? s.stepPanelPop
          : s.stepVolKey;

  const cards = [
    {
      badge: copy.tileBadge,
      title: copy.tileHint,
      desc: getCopy(locale).quickPanelVideo.tileAddBadge,
      accent: C.coral,
    },
    {
      badge: copy.notifBadge,
      title: copy.notifHint,
      desc: copy.phoneTag,
      accent: C.blue,
    },
    {
      badge: copy.volBadge,
      title: copy.volHint,
      desc: getCopy(locale).quickPanelVideo.volSafeNote,
      accent: C.emerald,
    },
  ] as const;

  return (
    <AbsoluteFill style={{ background: C.bg, opacity: sceneFade(f, dur, 10, 14), overflow: "hidden" }}>
      <AbsoluteFill
        style={{
          background: !inNotifPhase
            ? "radial-gradient(circle at 72% 54%, rgba(229,109,72,0.20) 0%, rgba(229,109,72,0) 46%), radial-gradient(circle at 24% 52%, rgba(76,141,255,0.12) 0%, rgba(76,141,255,0) 44%)"
            : "radial-gradient(circle at 72% 54%, rgba(76,141,255,0.22) 0%, rgba(76,141,255,0) 46%), radial-gradient(circle at 24% 52%, rgba(52,211,153,0.12) 0%, rgba(52,211,153,0) 44%)",
        }}
      />

      {/* Camera Rig: smoothly pushes into status bar / 1x1 tile / notification, then pulls back to global view */}
      <div
        style={{
          position: "absolute",
          inset: 0,
          transformOrigin: "0 0",
          transform: `translate3d(${camTx.toFixed(2)}px, ${camTy.toFixed(2)}px, 0) scale(${camScale.toFixed(4)})`,
          zIndex: 20,
        }}
      >
        {/* Left Column: Clean Header + 3 Sequential Stage Cards following the ONE phone on the right */}
        <div style={{ position: "absolute", left: 100, top: 64, width: 880, zIndex: 20, opacity: leftColOpacity }}>
        <Eyebrow text={copy.eyebrow} start={4} />
        <div style={{ marginTop: 12 }}>
          <Reveal
            text={copy.headline}
            start={10}
            size={locale === "zh" ? 56 : 48}
            weight={700}
            font={fontMain}
            stagger={locale === "en" ? 0.8 : 1.3}
          />
        </div>
        <div
          style={{
            marginTop: 12,
            fontFamily: fontMain,
            fontSize: locale === "zh" ? 25 : 22,
            fontWeight: 450,
            color: "#CBD5E1",
            opacity: prog(f, 24, 54, easeOut),
          }}
        >
          {copy.subtitle}
        </div>

        <div style={{ marginTop: 48, display: "flex", flexDirection: "column", gap: 22 }}>
          {cards.map((c, idx) => {
            const on = activeCard === idx;
            return (
              <div
                key={idx}
                style={{
                  padding: "24px 30px",
                  borderRadius: 28,
                  background: on ? "rgba(21,28,44,0.96)" : "rgba(17,22,34,0.68)",
                  border: `2px solid ${on ? c.accent : "rgba(255,255,255,0.10)"}`,
                  boxShadow: on ? `0 24px 60px rgba(0,0,0,0.52), 0 0 34px ${c.accent}33` : "none",
                  opacity: on ? 1 : 0.48,
                  transform: `translateX(${on ? 12 : 0}px) scale(${on ? 1.02 : 0.98})`,
                }}
              >
                <div style={{ display: "flex", alignItems: "center", justifyContent: "space-between", gap: 14 }}>
                  <span
                    style={{
                      padding: "5px 15px",
                      borderRadius: 999,
                      background: `${c.accent}2b`,
                      color: c.accent,
                      fontFamily: fontMain,
                      fontSize: 19,
                      fontWeight: 700,
                      whiteSpace: "nowrap",
                    }}
                  >
                    {c.badge}
                  </span>
                  <span style={{ fontFamily: fontMain, fontSize: locale === "zh" ? 18 : 15, fontWeight: 600, color: "#CBD5E1", whiteSpace: "nowrap" }}>
                    {c.desc}
                  </span>
                </div>
                <div style={{ marginTop: 12, fontFamily: fontMain, fontSize: locale === "zh" ? 26 : 22, fontWeight: 700, color: "#FFFFFF" }}>
                  {c.title}
                </div>
              </div>
            );
          })}
        </div>
      </div>

        {/* Right Stage: ONE Single Large Flagship Phone Performing Every Step Live */}
        <div
          style={{
            position: "absolute",
            left: phoneLeft,
            top: 56,
            display: "flex",
            flexDirection: "column",
            alignItems: "center",
            opacity: phoneIn,
            transform: `translateY(${(1 - phoneIn) * 44}px)`,
            zIndex: 20,
          }}
        >
          <PhoneShadeMockup
            locale={locale}
            mode={mode}
            width={420}
            shadeOpen={shadeOpen}
            swipeFinger={swipeFinger}
            tapProgress={tapProgress}
            panelPop={panelPop}
            volPress={volPress}
            volPct={volPct}
            showVolBadge={f >= 304}
          />
        </div>
      </div>

      {/* Steady HUD Step Pill outside the camera zoom so the viewer always sees the current step */}
      <div
        style={{
          position: "absolute",
          left: 0,
          right: 0,
          bottom: 26,
          display: "flex",
          justifyContent: "center",
          pointerEvents: "none",
          zIndex: 40,
        }}
      >
        <div
          style={{
            padding: "10px 28px",
            borderRadius: 999,
            background: "rgba(13,18,30,0.92)",
            border: `1.8px solid ${activeCard === 0 ? C.coral : activeCard === 1 ? C.blue : C.emerald}`,
            fontFamily: fontMain,
            fontSize: 22,
            fontWeight: 700,
            color: "#FFFFFF",
            whiteSpace: "nowrap",
            boxShadow: "0 16px 38px rgba(0,0,0,0.62)",
            backdropFilter: "blur(10px)",
          }}
        >
          {stepText}
        </div>
      </div>
    </AbsoluteFill>
  );
};
