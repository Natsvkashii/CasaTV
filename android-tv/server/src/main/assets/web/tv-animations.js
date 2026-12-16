/* CasaTV Web Canvas Animations — Startup Splash, Zapping Loader & Signal Seeking/No-Signal */

const AVATAR_COLOR_PAIRS = {
  blue: ['#1D4ED8', '#60A5FA'],
  emerald: ['#047857', '#34D399'],
  cyan: ['#0E7490', '#22D3EE'],
  amber: ['#B45309', '#FBBF24'],
  violet: ['#6D28D9', '#A78BFA'],
  rose: ['#BE123C', '#FB7185'],
  indigo: ['#4338CA', '#818CF8'],
  slate: ['#334155', '#94A3B8'],
  teal: ['#0F766E', '#2DD4BF'],
  orange: ['#C2410C', '#FB923C'],
  pink: ['#BE185D', '#F472B6'],
  sky: ['#0369A1', '#38BDF8'],
  lime: ['#3F6212', '#A3E635'],
};

const ANALOG_GRAY_SHADES = [
  '#202020', '#3E3E3E', '#666666', '#909090', '#B8B8B8', '#DADADA',
];

const ZAP_DURATIONS_SEC = [0.40, 0.32, 0.25, 0.20, 0.15, 0.12, 0.09, 0.065];
const STATIC_FLASH_SEC = 0.028;
const ACT1_END_SEC = 0.82;
const ACT2_END_SEC = 1.40;
const MIN_BEFORE_ZOOM_SEC = 3.25;
const MAX_WAIT_PRELOAD_SEC = 6.50;
const ACT4_ZOOM_DURATION_SEC = 0.85;

function clamp01(v) {
  return Math.max(0, Math.min(1, v));
}

function easeOutCubic(t) {
  const u = 1 - clamp01(t);
  return 1 - u * u * u;
}

function easeInOutCubic(t) {
  const c = clamp01(t);
  return c < 0.5 ? 4 * c * c * c : 1 - Math.pow(-2 * c + 2, 3) / 2;
}

function easeOutBack(t, overshoot = 1.35) {
  const x = clamp01(t) - 1;
  return 1 + x * x * ((overshoot + 1) * x + overshoot);
}

function hexToRgb(hex) {
  const clean = String(hex || '#1D4ED8').replace('#', '');
  const n = parseInt(clean.length === 3 ? clean.replace(/(.)/g, '$1$1') : clean, 16) || 0;
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
}

function lerpColor(hexA, hexB, t, alpha = 1) {
  const [r1, g1, b1] = hexToRgb(hexA);
  const [r2, g2, b2] = hexToRgb(hexB);
  const c = clamp01(t);
  const r = Math.round(r1 + (r2 - r1) * c);
  const g = Math.round(g1 + (g2 - g1) * c);
  const b = Math.round(b1 + (b2 - b1) * c);
  return alpha >= 1 ? `rgb(${r},${g},${b})` : `rgba(${r},${g},${b},${alpha})`;
}

function pickAvatarColors(token) {
  const norm = String(token || '').trim().toLowerCase();
  return AVATAR_COLOR_PAIRS[norm] || AVATAR_COLOR_PAIRS.blue;
}

function roundRectPath(ctx, x, y, w, h, r) {
  const radius = Math.min(r, w / 2, h / 2);
  ctx.beginPath();
  ctx.moveTo(x + radius, y);
  ctx.lineTo(x + w - radius, y);
  ctx.quadraticCurveTo(x + w, y, x + w, y + radius);
  ctx.lineTo(x + w, y + h - radius);
  ctx.quadraticCurveTo(x + w, y + h, x + w - radius, y + h);
  ctx.lineTo(x + radius, y + h);
  ctx.quadraticCurveTo(x, y + h, x, y + h - radius);
  ctx.lineTo(x, y + radius);
  ctx.quadraticCurveTo(x, y, x + radius, y);
  ctx.closePath();
}

function withRotated(ctx, cx, cy, deg, fn) {
  if (!deg) {
    fn();
    return;
  }
  ctx.save();
  ctx.translate(cx, cy);
  ctx.rotate((deg * Math.PI) / 180);
  ctx.translate(-cx, -cy);
  fn();
  ctx.restore();
}

function drawRetroTvChassis(ctx, width, height, opts, drawScreenFn) {
  const u = Math.min(width, height) / 512;
  const ox = (width - 512 * u) / 2;
  const oy = (height - 512 * u) / 2;
  const px = (x) => ox + x * u;
  const py = (y) => oy + y * u;

  const strokeColor = opts.strokeColor || '#FFFFFF';
  const antPivotX = px(256);
  const antPivotY = py(175);

  ctx.lineCap = 'round';
  ctx.lineJoin = 'round';

  // V-Antennas
  withRotated(ctx, antPivotX, antPivotY, opts.leftAntDeg || 0, () => {
    ctx.strokeStyle = strokeColor;
    ctx.lineWidth = 11 * u;
    ctx.beginPath();
    ctx.moveTo(antPivotX, antPivotY);
    ctx.lineTo(px(175), py(75));
    ctx.stroke();
  });
  withRotated(ctx, antPivotX, antPivotY, opts.rightAntDeg || 0, () => {
    ctx.strokeStyle = strokeColor;
    ctx.lineWidth = 11 * u;
    ctx.beginPath();
    ctx.moveTo(antPivotX, antPivotY);
    ctx.lineTo(px(345), py(60));
    ctx.stroke();
  });

  // 4 Support legs
  ctx.strokeStyle = strokeColor;
  ctx.lineWidth = 12 * u;
  [
    [148, 390, 122, 445],
    [186, 390, 172, 430],
    [326, 390, 340, 430],
    [364, 390, 390, 445],
  ].forEach(([x1, y1, x2, y2]) => {
    ctx.beginPath();
    ctx.moveTo(px(x1), py(y1));
    ctx.lineTo(px(x2), py(y2));
    ctx.stroke();
  });

  // Outer TV Shell
  roundRectPath(ctx, px(66), py(175), 380 * u, 215 * u, 36 * u);
  ctx.fillStyle = '#080808';
  ctx.fill();
  ctx.strokeStyle = strokeColor;
  ctx.lineWidth = 11 * u;
  ctx.stroke();

  // Inner CRT Screen
  const crtLeft = px(90);
  const crtTop = py(198);
  const crtW = 218 * u;
  const crtH = 169 * u;
  const crtCorner = 26 * u;

  ctx.save();
  roundRectPath(ctx, crtLeft, crtTop, crtW, crtH, crtCorner);
  ctx.clip();
  drawScreenFn(crtLeft, crtTop, crtW, crtH, u);
  ctx.restore();

  // CRT Border
  roundRectPath(ctx, crtLeft, crtTop, crtW, crtH, crtCorner);
  ctx.strokeStyle = strokeColor;
  ctx.lineWidth = 10 * u;
  ctx.stroke();

  // Upper channel dial
  const d1x = px(377);
  const d1y = py(230);
  ctx.strokeStyle = strokeColor;
  ctx.lineWidth = 8 * u;
  ctx.beginPath();
  ctx.arc(d1x, d1y, 18 * u, 0, Math.PI * 2);
  ctx.stroke();
  withRotated(ctx, d1x, d1y, opts.knob1Deg || 0, () => {
    ctx.lineWidth = 6 * u;
    ctx.beginPath();
    ctx.moveTo(d1x, d1y - 10 * u);
    ctx.lineTo(d1x, d1y + 4 * u);
    ctx.stroke();
  });

  // Lower power dial
  const d2x = px(377);
  const d2y = py(282);
  ctx.lineWidth = 8 * u;
  ctx.beginPath();
  ctx.arc(d2x, d2y, 18 * u, 0, Math.PI * 2);
  ctx.stroke();
  withRotated(ctx, d2x, d2y, opts.knob2Deg || 0, () => {
    ctx.lineWidth = 6 * u;
    ctx.beginPath();
    ctx.moveTo(d2x + 8 * u, d2y);
    ctx.lineTo(d2x - 4 * u, d2y);
    ctx.stroke();
  });

  // Speaker grill slits
  ctx.strokeStyle = strokeColor;
  ctx.globalAlpha = opts.spkPulse ?? 1;
  ctx.lineWidth = 7 * u;
  [316, 331, 346, 361].forEach((sy) => {
    ctx.beginPath();
    ctx.moveTo(px(346), py(sy));
    ctx.lineTo(px(408), py(sy));
    ctx.stroke();
  });
  ctx.globalAlpha = 1;
}

function drawCrtScanlines(ctx, left, top, width, height, u, alphaScale = 1) {
  if (alphaScale <= 0.02) return;
  const step = 10 * u;
  ctx.strokeStyle = `rgba(0,0,0,${0.24 * alphaScale})`;
  ctx.lineWidth = 1.5 * u;
  ctx.beginPath();
  for (let sy = top + step; sy < top + height; sy += step) {
    ctx.moveTo(left, sy);
    ctx.lineTo(left + width, sy);
  }
  ctx.stroke();
}

function drawZapStaticFlash(ctx, left, top, width, height, u, seedSec) {
  ctx.fillStyle = '#141414';
  ctx.fillRect(left, top, width, height);
  const bands = 8;
  const bandH = height / bands;
  for (let i = 0; i < bands; i += 1) {
    const v = (Math.sin(seedSec * 213.7 + i * 47.3) + 1) * 0.5;
    if (v > 0.35) {
      ctx.fillStyle = `rgba(255,255,255,${0.25 + 0.55 * v})`;
      ctx.fillRect(left + ((v * 37) % 19) * u, top + i * bandH, width * (0.45 + v * 0.5), bandH * 0.55);
    }
  }
}

function drawAnalogSnow(ctx, left, top, width, height, seed = 42) {
  ctx.fillStyle = '#555555';
  ctx.fillRect(left, top, width, height);
  const cols = 18;
  const rows = 14;
  const cw = width / cols;
  const ch = height / rows;
  for (let r = 0; r < rows; r += 1) {
    for (let c = 0; c < cols; c += 1) {
      const h = ((r * 73856093) ^ (c * 19349663) ^ (seed * 83492791)) & 0x7fffffff;
      ctx.fillStyle = ANALOG_GRAY_SHADES[h % ANALOG_GRAY_SHADES.length];
      ctx.fillRect(left + c * cw, top + r * ch, cw + 0.6, ch + 0.6);
    }
  }
  ctx.fillStyle = 'rgba(255,255,255,0.18)';
  ctx.fillRect(left, top + height * 0.62, width, ch * 1.1);
}

function drawMiniChannel(ctx, idx, left, top, width, height, u, timeSec, fade = 1) {
  const cx = left + width / 2;
  const cy = top + height / 2;
  const white = `rgba(255,255,255,${fade})`;
  const dim = `rgba(255,255,255,${0.34 * fade})`;

  switch (idx % 8) {
    case 0: {
      ctx.fillStyle = '#141414';
      ctx.fillRect(left, top, width, height);
      ctx.strokeStyle = dim;
      ctx.lineWidth = 2.5 * u;
      ctx.beginPath();
      ctx.moveTo(left, cy);
      ctx.lineTo(left + width, cy);
      ctx.moveTo(cx, top);
      ctx.lineTo(cx, top + height);
      ctx.stroke();
      ctx.strokeStyle = white;
      ctx.lineWidth = 4 * u;
      ctx.beginPath();
      ctx.arc(cx, cy, 48 * u, 0, Math.PI * 2);
      ctx.stroke();
      ctx.strokeStyle = dim;
      ctx.lineWidth = 3 * u;
      ctx.beginPath();
      ctx.arc(cx, cy, 24 * u, 0, Math.PI * 2);
      ctx.stroke();
      ctx.fillStyle = white;
      ctx.beginPath();
      ctx.arc(cx, cy, 6 * u, 0, Math.PI * 2);
      ctx.fill();
      break;
    }
    case 1: {
      ctx.fillStyle = '#0A0E16';
      ctx.fillRect(left, top, width, height);
      ctx.fillStyle = '#000000';
      ctx.fillRect(left, top, width, 28 * u);
      ctx.fillRect(left, top + height - 28 * u, width, 28 * u);
      const sweepX = left + ((timeSec * 1.4) % 1) * width;
      const gStart = Math.max(left + 12 * u, sweepX - 40 * u);
      const gEnd = Math.min(left + width - 12 * u, sweepX + 40 * u);
      if (gEnd > gStart) {
        ctx.strokeStyle = `rgba(255,255,255,${0.35 * fade})`;
        ctx.lineWidth = 7 * u;
        ctx.beginPath();
        ctx.moveTo(gStart, cy);
        ctx.lineTo(gEnd, cy);
        ctx.stroke();
      }
      ctx.fillStyle = white;
      ctx.beginPath();
      ctx.moveTo(cx - 12 * u, cy - 18 * u);
      ctx.lineTo(cx + 18 * u, cy);
      ctx.lineTo(cx - 12 * u, cy + 18 * u);
      ctx.closePath();
      ctx.fill();
      break;
    }
    case 2: {
      ctx.fillStyle = '#0D1812';
      ctx.fillRect(left, top, width, height);
      ctx.strokeStyle = dim;
      ctx.lineWidth = 3 * u;
      ctx.beginPath();
      ctx.moveTo(left + 20 * u, top + height - 28 * u);
      ctx.lineTo(left + width - 20 * u, top + height - 28 * u);
      ctx.stroke();
      const ballT = (timeSec * 2.2) % 1;
      const bx = left + 28 * u + (width - 56 * u) * ballT;
      const by = top + height - 30 * u - Math.sin(ballT * Math.PI) * (height * 0.56);
      ctx.fillStyle = white;
      ctx.beginPath();
      ctx.arc(bx, by, 9.5 * u, 0, Math.PI * 2);
      ctx.fill();
      break;
    }
    case 3: {
      ctx.fillStyle = '#181012';
      ctx.fillRect(left, top, width, height);
      const gr = 38 * u;
      ctx.strokeStyle = white;
      ctx.lineWidth = 3.5 * u;
      ctx.beginPath();
      ctx.arc(cx, cy - 12 * u, gr, 0, Math.PI * 2);
      ctx.stroke();
      ctx.fillStyle = white;
      ctx.fillRect(left + 20 * u, top + height - 36 * u, width - 40 * u, 12 * u);
      ctx.fillStyle = '#E50914';
      ctx.beginPath();
      ctx.arc(left + 28 * u, top + 22 * u, 6 * u, 0, Math.PI * 2);
      ctx.fill();
      break;
    }
    case 4: {
      ctx.fillStyle = '#14111B';
      ctx.fillRect(left, top, width, height);
      const barW = 14 * u;
      const gap = 10 * u;
      const startX = cx - (5 * barW + 4 * gap) / 2;
      const bottomY = top + height - 34 * u;
      ctx.fillStyle = white;
      for (let i = 0; i < 5; i += 1) {
        const hFrac = 0.35 + 0.6 * ((Math.sin(timeSec * 9 + i * 1.4) + 1) * 0.5);
        const bh = height * 0.58 * hFrac;
        roundRectPath(ctx, startX + i * (barW + gap), bottomY - bh, barW, bh, 4 * u);
        ctx.fill();
      }
      break;
    }
    case 5: {
      ctx.fillStyle = '#0C161D';
      ctx.fillRect(left, top, width, height);
      ctx.fillStyle = white;
      ctx.beginPath();
      ctx.arc(left + width * 0.72, top + 36 * u, 16 * u, 0, Math.PI * 2);
      ctx.fill();
      ctx.strokeStyle = white;
      ctx.lineWidth = 5 * u;
      ctx.beginPath();
      ctx.moveTo(left, cy + 16 * u);
      ctx.quadraticCurveTo(left + width * 0.35, cy - 12 * u, cx + 10 * u, cy + 16 * u);
      ctx.quadraticCurveTo(left + width * 0.8, cy + 36 * u, left + width, cy + 8 * u);
      ctx.stroke();
      break;
    }
    case 6: {
      ctx.fillStyle = '#0D0F18';
      ctx.fillRect(left, top, width, height);
      ctx.strokeStyle = dim;
      ctx.lineWidth = 2.5 * u;
      ctx.beginPath();
      ctx.arc(cx, cy, 52 * u, 0, Math.PI * 2);
      ctx.stroke();
      ctx.beginPath();
      ctx.arc(cx, cy, 30 * u, 0, Math.PI * 2);
      ctx.stroke();
      ctx.fillStyle = white;
      ctx.beginPath();
      ctx.arc(cx, cy, 10 * u, 0, Math.PI * 2);
      ctx.fill();
      const ang = timeSec * 5.2;
      ctx.beginPath();
      ctx.arc(cx + Math.cos(ang) * 52 * u, cy + Math.sin(ang) * 52 * u, 6 * u, 0, Math.PI * 2);
      ctx.fill();
      break;
    }
    default: {
      ctx.fillStyle = '#101010';
      ctx.fillRect(left, top, width, height);
      const ringPhase = (timeSec * 2.4) % 1;
      for (let k = 0; k < 3; k += 1) {
        const p = (ringPhase + k * 0.33) % 1;
        ctx.strokeStyle = `rgba(255,255,255,${(1 - p) * 0.9 * fade})`;
        ctx.lineWidth = 4.5 * u;
        ctx.beginPath();
        ctx.arc(cx, cy, (12 + p * 64) * u, 0, Math.PI * 2);
        ctx.stroke();
      }
      ctx.fillStyle = white;
      ctx.beginPath();
      ctx.arc(cx, cy, 10 * u, 0, Math.PI * 2);
      ctx.fill();
    }
  }
}

function drawProfilesPreviewScene(ctx, left, top, width, height, u, profiles, colorProgress, isLightTheme) {
  const targetBg = isLightTheme ? '#FFFFFF' : '#000000';
  const targetSurface = isLightTheme ? '#F4F4F5' : '#111111';
  const targetText = isLightTheme ? '#000000' : '#FFFFFF';
  const targetAccent = '#22C55E';

  ctx.fillStyle = lerpColor('#0A0A0A', targetBg, colorProgress);
  ctx.fillRect(left, top, width, height);

  const cx = left + width / 2;
  const headerY = top + height * 0.21;
  ctx.fillStyle = lerpColor('#D9D9D9', targetText, colorProgress, 0.9);
  roundRectPath(ctx, cx - 46 * u, headerY, 92 * u, 6.5 * u, 3.2 * u);
  ctx.fill();
  ctx.fillStyle = lerpColor('#7A7A7A', targetText, colorProgress, 0.45);
  roundRectPath(ctx, cx - 34 * u, headerY + 11 * u, 68 * u, 3.2 * u, 1.6 * u);
  ctx.fill();

  const items = Array.isArray(profiles) && profiles.length ? profiles.slice(0, 5) : [{ avatar: 'blue', name: 'TV' }];
  const count = items.length;
  const radius = count <= 2 ? 19.5 * u : count === 3 ? 16.5 * u : count === 4 ? 14.0 * u : 12.0 * u;
  const gap = count <= 2 ? 18 * u : count === 3 ? 13 * u : 9.5 * u;
  const rowWidth = count * radius * 2 + (count - 1) * gap;
  const startX = cx - rowWidth / 2 + radius;
  const rowY = top + height * 0.56;
  const surfaceCol = lerpColor('#1A1A1A', targetSurface, colorProgress);

  for (let i = 0; i < count; i += 1) {
    const itemCx = startX + i * (radius * 2 + gap);
    const focused = i === 0;
    const [c1, c2] = pickAvatarColors(items[i]?.avatar);

    ctx.fillStyle = surfaceCol;
    ctx.beginPath();
    ctx.arc(itemCx, rowY, radius, 0, Math.PI * 2);
    ctx.fill();

    ctx.strokeStyle = focused
      ? lerpColor('#FFFFFF', targetAccent, colorProgress)
      : lerpColor('#777777', targetText, colorProgress, 0.25);
    ctx.lineWidth = (focused ? 2.4 : 1.1) * u;
    ctx.beginPath();
    ctx.arc(itemCx, rowY, radius, 0, Math.PI * 2);
    ctx.stroke();

    const innerR = radius * 0.76;
    ctx.fillStyle = lerpColor('#6B6B6B', c1, colorProgress);
    ctx.beginPath();
    ctx.arc(itemCx, rowY, innerR, 0, Math.PI * 2);
    ctx.fill();

    ctx.fillStyle = lerpColor('#D6D6D6', c2, colorProgress, 0.55);
    ctx.beginPath();
    ctx.arc(itemCx + innerR * 0.14, rowY + innerR * 0.14, innerR * 0.72, 0, Math.PI * 2);
    ctx.fill();

    const barW = radius * 1.45;
    ctx.fillStyle = focused && !isLightTheme
      ? lerpColor('#DCDCDC', targetAccent, colorProgress)
      : lerpColor('#8E8E8E', targetText, colorProgress, 0.72);
    roundRectPath(ctx, itemCx - barW / 2, rowY + radius + 5.5 * u, barW, 3.6 * u, 1.8 * u);
    ctx.fill();
  }

  ctx.fillStyle = lerpColor('#444444', targetSurface, colorProgress, 0.9);
  roundRectPath(ctx, cx - 26 * u, top + height * 0.82, 52 * u, 8.5 * u, 4.2 * u);
  ctx.fill();
}

export function createZappingLoaderHtml(subtitle = '') {
  const lang = String(document.documentElement.lang || 'it').slice(0, 2);
  const label = lang === 'en' ? 'LOADING' : lang === 'es' ? 'CARGANDO' : 'CARICAMENTO';
  return `
    <div class="loading-box casatv-loader-wrap">
      <canvas class="casatv-loader-canvas" data-casatv-loader="zapping" width="216" height="216"></canvas>
      <div class="casatv-loader-label">
        <span>${label}</span><span class="casatv-dots" data-casatv-dots><span class="casatv-dot">.</span><span class="casatv-dot">.</span><span class="casatv-dot">.</span></span>
      </div>
      ${subtitle ? `<p class="casatv-loader-sub">${subtitle}</p>` : ''}
    </div>
  `;
}

let loadersDriverRunning = false;

export function startWebLoadersDriver() {
  if (loadersDriverRunning) return;
  loadersDriverRunning = true;
  let idleTimer = null;

  const tick = () => {
    idleTimer = null;
    if (document.hidden) {
      idleTimer = setTimeout(tick, 1000);
      return;
    }
    const nowMs = performance.now();
    const nowSec = nowMs / 1000;
    const isLight = document.documentElement.dataset.theme === 'light';
    const themeStroke = isLight ? '#0F172A' : '#FFFFFF';
    let activeCount = 0;

    const canvases = document.querySelectorAll('canvas[data-casatv-loader]');
    for (let i = 0; i < canvases.length; i += 1) {
      const cv = canvases[i];
      if (!cv.isConnected || cv.offsetParent === null) continue;
      activeCount += 1;
      const mode = cv.dataset.casatvLoader;
      const ctx = cv.getContext('2d');
      if (!ctx) continue;

      if (mode === 'nosignal') {
        if (cv.dataset.nosignalStroke === themeStroke && cv.dataset.nosignalDrawn === '1') continue;
        cv.dataset.nosignalStroke = themeStroke;
        cv.dataset.nosignalDrawn = '1';
        ctx.clearRect(0, 0, cv.width, cv.height);
        drawRetroTvChassis(
          ctx,
          cv.width,
          cv.height,
          { strokeColor: '#FFFFFF', leftAntDeg: 0, rightAntDeg: 0, knob1Deg: 0, knob2Deg: 0 },
          (l, t, w, h, u) => {
            drawAnalogSnow(ctx, l, t, w, h, 42);
            drawCrtScanlines(ctx, l, t, w, h, u);
          },
        );
        continue;
      }

      if (mode === 'seeking') {
        const phase = nowSec * 4.2;
        const leftDeg = Math.sin(phase) * 18;
        const rightDeg = Math.sin(phase + 1.15) * 15;
        const knob1 = ((nowMs % 12000) / 12000) * 360;
        ctx.clearRect(0, 0, cv.width, cv.height);
        drawRetroTvChassis(
          ctx,
          cv.width,
          cv.height,
          { strokeColor: '#FFFFFF', leftAntDeg: leftDeg, rightAntDeg: rightDeg, knob1Deg: knob1, knob2Deg: -36 },
          (l, t, w, h, u) => {
            ctx.fillStyle = '#0A0D12';
            ctx.fillRect(l, t, w, h);
            const cx = l + w / 2;
            const cy = t + h / 2;
            const ringPhase = (nowMs % 1400) / 1400;
            for (let k = 0; k < 3; k += 1) {
              const p = (ringPhase + k * 0.333) % 1;
              ctx.strokeStyle = `rgba(255,255,255,${(1 - p) * 0.85})`;
              ctx.lineWidth = 4.2 * u;
              ctx.beginPath();
              ctx.arc(cx, cy, (10 + p * 64) * u, 0, Math.PI * 2);
              ctx.stroke();
            }
            ctx.fillStyle = '#FFFFFF';
            ctx.beginPath();
            ctx.arc(cx, cy, 8.5 * u, 0, Math.PI * 2);
            ctx.fill();
            drawCrtScanlines(ctx, l, t, w, h, u);
          },
        );
        continue;
      }

      // Default: 'zapping'
      const zapStepMs = 185;
      const zapIndex = Math.floor(nowMs / zapStepMs);
      const chIdx = zapIndex % 6;
      const withinZapMs = nowMs % zapStepMs;
      const inStatic = withinZapMs < 26;
      const knobDeg = (zapIndex % 10) * 36;
      const jitter = inStatic ? Math.sin(nowSec * 90) * 1.4 : 0;

      ctx.clearRect(0, 0, cv.width, cv.height);
      drawRetroTvChassis(
        ctx,
        cv.width,
        cv.height,
        {
          strokeColor: themeStroke,
          leftAntDeg: jitter,
          rightAntDeg: jitter * 0.7,
          knob1Deg: knobDeg,
          knob2Deg: -34,
          spkPulse: inStatic ? 0.55 : 1,
        },
        (l, t, w, h, u) => {
          if (inStatic) {
            drawZapStaticFlash(ctx, l, t, w, h, u, nowSec);
          } else {
            drawMiniChannel(ctx, chIdx, l, t, w, h, u, nowSec, 1);
          }
          drawCrtScanlines(ctx, l, t, w, h, u);
        },
      );
    }

    const dotGroups = document.querySelectorAll('[data-casatv-dots]');
    const step = Math.floor(nowMs / 340) % 4;
    for (let g = 0; g < dotGroups.length; g += 1) {
      const grp = dotGroups[g];
      if (!grp.isConnected || grp.offsetParent === null) continue;
      activeCount += 1;
      const children = grp.children;
      for (let d = 0; d < children.length; d += 1) {
        children[d].style.opacity = step >= d + 1 ? '1' : '0';
      }
    }

    if (activeCount > 0) {
      requestAnimationFrame(tick);
    } else {
      idleTimer = setTimeout(tick, 450);
    }
  };

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden && idleTimer !== null) {
      clearTimeout(idleTimer);
      idleTimer = null;
      requestAnimationFrame(tick);
    }
  });

  requestAnimationFrame(tick);
}

export function runWebStartupSplash({
  overlayEl,
  canvasEl,
  wordmarkEl,
  stageEl,
  getProfiles,
  isReady,
  onZoomProgress,
  onFinished,
}) {
  if (!overlayEl || !canvasEl) {
    onFinished?.();
    return;
  }
  const ctx = canvasEl.getContext('2d');
  if (!ctx) {
    onFinished?.();
    return;
  }

  overlayEl.hidden = false;
  overlayEl.style.opacity = '1';

  let lastTs = 0;
  let accumSec = 0;
  let warmupFrames = 0;
  let currentChannel = 0;
  let channelTimerSec = 0;
  let zapCount = 0;
  let staticRemainingSec = 0;
  let knobAngleDeg = 0;
  let zoomStartSec = -1;
  let done = false;

  const loop = (ts) => {
    if (done) return;
    if (warmupFrames < 3) {
      warmupFrames += 1;
      lastTs = ts;
      requestAnimationFrame(loop);
      return;
    }
    const rawDtSec = Math.min(0.033, Math.max(0.001, (ts - lastTs) / 1000));
    lastTs = ts;
    accumSec += rawDtSec;

    if (accumSec >= ACT2_END_SEC && zoomStartSec < 0) {
      const readyNow = Boolean(isReady?.());
      const waitingOnData = !readyNow && accumSec < MAX_WAIT_PRELOAD_SEC;
      const readyToZoom =
        (readyNow || accumSec >= MAX_WAIT_PRELOAD_SEC) &&
        accumSec >= MIN_BEFORE_ZOOM_SEC &&
        zapCount >= 6;

      if (readyToZoom && staticRemainingSec <= 0) {
        zoomStartSec = accumSec;
      } else {
        if (staticRemainingSec > 0) {
          staticRemainingSec = Math.max(0, staticRemainingSec - rawDtSec);
        }
        channelTimerSec += rawDtSec;
        let targetDur = ZAP_DURATIONS_SEC[Math.min(zapCount, ZAP_DURATIONS_SEC.length - 1)];
        if (waitingOnData && accumSec >= 2.2) targetDur = Math.max(targetDur, 0.24);
        if (channelTimerSec >= targetDur) {
          channelTimerSec = 0;
          zapCount += 1;
          currentChannel = (currentChannel + 1) % 8;
          staticRemainingSec = STATIC_FLASH_SEC;
          knobAngleDeg += 36;
        }
      }
    }

    const act1T = clamp01(accumSec / ACT1_END_SEC);
    const jumpAppearAlpha = clamp01(accumSec / 0.14);
    let jumpYNorm = 0;
    if (act1T < 0.42) {
      jumpYNorm = (1 - easeOutCubic(act1T / 0.42)) * 0.45;
    } else if (act1T < 0.72) {
      jumpYNorm = -Math.sin(((act1T - 0.42) / 0.30) * Math.PI) * 0.09;
    } else {
      const u = (act1T - 0.72) / 0.28;
      jumpYNorm = Math.sin(u * Math.PI) * 0.025 * (1 - u);
    }
    const impactSquash = act1T >= 0.40 && act1T <= 0.75 ? Math.sin(((act1T - 0.40) / 0.35) * Math.PI) * 0.10 : 0;
    const bodyScale = act1T < 0.05 ? 0.01 : easeOutBack(clamp01(act1T / 0.45), 1.35);

    const antBounceDeg = act1T >= 0.38
      ? Math.sin(((act1T - 0.38) / 0.62) * Math.PI * 3) * 8.5 * (1 - (act1T - 0.38) / 0.62)
      : -10 * (1 - act1T / 0.38);
    const zapJitter = zapCount >= 4 && zoomStartSec < 0 ? Math.sin(accumSec * 48) * 1.4 : 0;

    const zoomRawT = zoomStartSec >= 0 ? clamp01((accumSec - zoomStartSec) / ACT4_ZOOM_DURATION_SEC) : 0;
    const zoomFactor = zoomRawT <= 0
      ? 1
      : 1 + 8.5 * (0.18 * zoomRawT + 0.82 * Math.pow(zoomRawT, 2.15));
    const zoomCenterT = easeOutCubic(clamp01(zoomRawT / 0.65));

    const overlayAlpha = zoomRawT > 0.35 ? 1 - easeInOutCubic(clamp01((zoomRawT - 0.35) / 0.52)) : 1;
    const wordmarkAlpha = zoomRawT > 0
      ? Math.max(0, 1 - zoomRawT * 4)
      : accumSec < ACT2_END_SEC
        ? clamp01((accumSec - 1.15) / 0.45)
        : 1;

    overlayEl.style.opacity = String(overlayAlpha);
    if (wordmarkEl) {
      wordmarkEl.style.opacity = String(wordmarkAlpha * 0.92);
    }

    if (stageEl) {
      const boxW = stageEl.offsetWidth || 280;
      const unit = boxW / 512;
      const crtDx = (199 - 256) * unit;
      const crtDy = (282.5 - 256) * unit;
      const jitterPx = staticRemainingSec > 0 ? Math.sin(accumSec * 90) * 1.8 : 0;
      const sx = bodyScale * (1 + impactSquash) * zoomFactor;
      const sy = bodyScale * (1 - impactSquash * 0.85) * zoomFactor;
      const tx = -crtDx * (zoomFactor - 1 + zoomCenterT) + jitterPx;
      const ty = jumpYNorm * boxW - crtDy * (zoomFactor - 1 + zoomCenterT);
      stageEl.style.opacity = String(jumpAppearAlpha);
      stageEl.style.transform = `translate3d(${tx.toFixed(2)}px, ${ty.toFixed(2)}px, 0) scale(${sx.toFixed(4)}, ${sy.toFixed(4)})`;
    }

    onZoomProgress?.(zoomRawT);

    // Draw Canvas TV frame
    const cw = canvasEl.width;
    const ch = canvasEl.height;
    ctx.clearRect(0, 0, cw, ch);

    if (accumSec < 0.25) {
      const sparkT = 1 - clamp01(accumSec / 0.25);
      const u = cw / 512;
      ctx.fillStyle = `rgba(255,255,255,${sparkT * 0.85})`;
      ctx.beginPath();
      ctx.arc(cw / 2, 282 * u, (6 + sparkT * 10) * u, 0, Math.PI * 2);
      ctx.fill();
    }

    const isLight = document.documentElement.dataset.theme === 'light';
    drawRetroTvChassis(
      ctx,
      cw,
      ch,
      {
        strokeColor: '#FFFFFF',
        leftAntDeg: antBounceDeg * 0.85 + zapJitter,
        rightAntDeg: -antBounceDeg + zapJitter * 0.8,
        knob1Deg: knobAngleDeg,
        knob2Deg: accumSec >= ACT1_END_SEC ? -38 * easeOutCubic(clamp01((accumSec - ACT1_END_SEC) / 0.18)) : 0,
        spkPulse: staticRemainingSec > 0 ? 0.55 : 1,
      },
      (crtLeft, crtTop, crtW, crtH, u) => {
        ctx.fillStyle = '#030303';
        ctx.fillRect(crtLeft, crtTop, crtW, crtH);
        const crtCx = crtLeft + crtW / 2;
        const crtCy = crtTop + crtH / 2;

        if (accumSec < ACT1_END_SEC) {
          // Dark CRT before power-on
        } else if (accumSec < ACT2_END_SEC) {
          const pT = clamp01((accumSec - ACT1_END_SEC) / (ACT2_END_SEC - ACT1_END_SEC));
          if (pT < 0.35) {
            const beamW = Math.max(6 * u, crtW * easeOutCubic(pT / 0.35));
            ctx.fillStyle = '#FFFFFF';
            ctx.fillRect(crtCx - beamW / 2, crtCy - 2 * u, beamW, 4 * u);
          } else {
            const openFrac = easeOutCubic((pT - 0.35) / 0.65);
            drawMiniChannel(ctx, 0, crtLeft, crtTop, crtW, crtH, u, accumSec, openFrac);
            const maskH = (crtH - crtH * openFrac) / 2;
            if (maskH > 1) {
              ctx.fillStyle = '#000000';
              ctx.fillRect(crtLeft, crtTop, crtW, maskH);
              ctx.fillRect(crtLeft, crtTop + crtH - maskH, crtW, maskH);
            }
            const flashAlpha = (1 - (pT - 0.35) / 0.65) * 0.65;
            if (flashAlpha > 0.01) {
              ctx.fillStyle = `rgba(255,255,255,${flashAlpha * 0.28})`;
              ctx.beginPath();
              ctx.arc(crtCx, crtCy, crtW * 0.72, 0, Math.PI * 2);
              ctx.fill();
              ctx.fillStyle = `rgba(255,255,255,${flashAlpha * 0.55})`;
              ctx.beginPath();
              ctx.arc(crtCx, crtCy, crtW * 0.36, 0, Math.PI * 2);
              ctx.fill();
            }
          }
        } else {
          const showProfiles = zoomStartSec >= 0 || (Boolean(isReady?.()) && accumSec >= MIN_BEFORE_ZOOM_SEC - 0.12 && staticRemainingSec <= 0);
          if (staticRemainingSec > 0 && zoomStartSec < 0) {
            drawZapStaticFlash(ctx, crtLeft, crtTop, crtW, crtH, u, accumSec);
          } else if (showProfiles) {
            const colorProgress = zoomRawT > 0 ? easeOutCubic(clamp01((zoomRawT - 0.04) / 0.46)) : 0;
            drawProfilesPreviewScene(ctx, crtLeft, crtTop, crtW, crtH, u, getProfiles?.() || [], colorProgress, isLight);
          } else {
            drawMiniChannel(ctx, currentChannel, crtLeft, crtTop, crtW, crtH, u, accumSec, 1);
          }
        }

        const scanFade = zoomRawT > 0 ? 1 - clamp01((zoomRawT - 0.04) / 0.28) : 1;
        if (accumSec >= ACT1_END_SEC) {
          drawCrtScanlines(ctx, crtLeft, crtTop, crtW, crtH, u, scanFade);
        }
      },
    );

    if (zoomStartSec >= 0 && zoomRawT >= 1) {
      done = true;
      overlayEl.hidden = true;
      onFinished?.();
      return;
    }
    requestAnimationFrame(loop);
  };

  requestAnimationFrame(loop);
}
