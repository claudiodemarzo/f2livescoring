export type ThemePreference = 'system' | 'light' | 'dark';

const STORAGE_KEY = 'f2.color-scheme';

export function getStoredThemePreference(): ThemePreference {
  try {
    const val = localStorage.getItem(STORAGE_KEY);
    if (val === 'light' || val === 'dark') return val;
  } catch {
    // storage disabled
  }
  return 'system';
}

export function getSystemTheme(): 'light' | 'dark' {
  if (typeof window === 'undefined' || !window.matchMedia) return 'dark';
  return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

export function resolveTheme(pref: ThemePreference): 'light' | 'dark' {
  return pref === 'system' ? getSystemTheme() : pref;
}

export function applyThemePreference(pref: ThemePreference): void {
  const meta = document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]');
  if (pref === 'system') {
    try {
      localStorage.removeItem(STORAGE_KEY);
    } catch {
      // ignore
    }
    if (meta) meta.content = 'light dark';
    delete document.documentElement.dataset.theme;
  } else {
    try {
      localStorage.setItem(STORAGE_KEY, pref);
    } catch {
      // ignore
    }
    if (meta) meta.content = pref;
    document.documentElement.dataset.theme = pref;
  }
}

/**
 * Two-state quick toggle following Modern Web Guidance:
 * flips away from currently rendered scheme; if target matches system preference,
 * unsets stored override so OS changes resume working cleanly.
 */
export function toggleQuickTheme(currentPref: ThemePreference): ThemePreference {
  const rendered = resolveTheme(currentPref);
  const target: 'light' | 'dark' = rendered === 'dark' ? 'light' : 'dark';
  const system = getSystemTheme();
  const next: ThemePreference = target === system ? 'system' : target;
  applyThemePreference(next);
  return next;
}

/* ==========================================================================
   Event Brand Color WCAG Contrast Validator
   Ensures custom EventConfig.brandPrimaryColor never compromises legibility
   ========================================================================== */

interface Rgb {
  r: number;
  g: number;
  b: number;
}

export function parseHexColor(input: string | null | undefined): Rgb | null {
  if (!input) return null;
  const trimmed = input.trim();
  const match = /^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6})$/.exec(trimmed);
  if (!match) return null;
  let hex = match[1];
  if (hex.length === 3) {
    hex = hex[0] + hex[0] + hex[1] + hex[1] + hex[2] + hex[2];
  }
  return {
    r: parseInt(hex.slice(0, 2), 16),
    g: parseInt(hex.slice(2, 4), 16),
    b: parseInt(hex.slice(4, 6), 16),
  };
}

function relativeLuminance({ r, g, b }: Rgb): number {
  const toLinear = (c: number) => {
    const s = c / 255;
    return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
  };
  return 0.2126 * toLinear(r) + 0.7152 * toLinear(g) + 0.0722 * toLinear(b);
}

export function contrastRatio(a: Rgb, b: Rgb): number {
  const l1 = relativeLuminance(a);
  const l2 = relativeLuminance(b);
  const lighter = Math.max(l1, l2);
  const darker = Math.min(l1, l2);
  return (lighter + 0.05) / (darker + 0.05);
}

function rgbToHex({ r, g, b }: Rgb): string {
  const h = (n: number) => Math.max(0, Math.min(255, Math.round(n))).toString(16).padStart(2, '0');
  return `#${h(r)}${h(g)}${h(b)}`;
}

function mixRgb(a: Rgb, b: Rgb, ratio: number): Rgb {
  return {
    r: a.r + (b.r - a.r) * ratio,
    g: a.g + (b.g - a.g) * ratio,
    b: a.b + (b.b - a.b) * ratio,
  };
}

const WHITE: Rgb = { r: 255, g: 255, b: 255 };
const DARK_INK: Rgb = { r: 13, g: 15, b: 18 };
const LIGHT_SURFACE: Rgb = { r: 255, g: 255, b: 255 };
const DARK_SURFACE: Rgb = { r: 21, g: 24, b: 30 };

export interface ValidatedBrandTokens {
  lightAccent: string;
  lightInk: string;
  lightSoft: string;
  darkAccent: string;
  darkInk: string;
  darkSoft: string;
}

/**
 * Validates and gently calibrates an event's primary brand color so it keeps
 * >= 4.5:1 button-label contrast and >= 3:1 non-text contrast against both
 * Daylight Chalk (light) and Arena Graphite (dark) surfaces.
 */
export function computeValidatedBrandTokens(hex: string | null | undefined): ValidatedBrandTokens | null {
  const parsed = parseHexColor(hex);
  if (!parsed) return null;

  // Reject near-neutral grays that would blur primary CTA hierarchy
  const maxC = Math.max(parsed.r, parsed.g, parsed.b);
  const minC = Math.min(parsed.r, parsed.g, parsed.b);
  if (maxC - minC < 28) return null;

  // Light mode accent: darken if needed so accent hits >= 4.5:1 against white surface,
  // soft tint background, and button label ink (WCAG AA — AUD-23.3)
  let lightColor = parsed;
  for (let step = 0; step < 28; step++) {
    const candidateSoft = mixRgb(lightColor, WHITE, 0.9);
    const surfaceRatio = contrastRatio(lightColor, LIGHT_SURFACE);
    const softRatio = contrastRatio(lightColor, candidateSoft);
    const whiteInkRatio = contrastRatio(lightColor, WHITE);
    const darkInkRatio = contrastRatio(lightColor, DARK_INK);
    if (surfaceRatio >= 4.5 && softRatio >= 4.5 && Math.max(whiteInkRatio, darkInkRatio) >= 4.5) {
      break;
    }
    lightColor = mixRgb(lightColor, DARK_INK, 0.12);
  }
  const lightSoftRgb = mixRgb(lightColor, WHITE, 0.9);
  const lightInk = contrastRatio(lightColor, WHITE) >= contrastRatio(lightColor, DARK_INK) ? '#FFFFFF' : '#0D0F12';

  // Dark mode accent: lift if needed so accent hits >= 4.5:1 against Arena Graphite surface,
  // soft tint background, and button label ink (WCAG AA — AUD-23.3)
  let darkColor = parsed;
  for (let step = 0; step < 28; step++) {
    const candidateSoft = mixRgb(darkColor, DARK_SURFACE, 0.82);
    const surfaceRatio = contrastRatio(darkColor, DARK_SURFACE);
    const softRatio = contrastRatio(darkColor, candidateSoft);
    const whiteInkRatio = contrastRatio(darkColor, WHITE);
    const darkInkRatio = contrastRatio(darkColor, DARK_INK);
    if (surfaceRatio >= 4.5 && softRatio >= 4.5 && Math.max(whiteInkRatio, darkInkRatio) >= 4.5) {
      break;
    }
    darkColor = mixRgb(darkColor, WHITE, 0.12);
  }
  const darkSoftRgb = mixRgb(darkColor, DARK_SURFACE, 0.82);
  const darkInk = contrastRatio(darkColor, DARK_INK) >= contrastRatio(darkColor, WHITE) ? '#0D0F12' : '#FFFFFF';

  return {
    lightAccent: rgbToHex(lightColor),
    lightInk,
    lightSoft: rgbToHex(lightSoftRgb),
    darkAccent: rgbToHex(darkColor),
    darkInk,
    darkSoft: rgbToHex(darkSoftRgb),
  };
}

export function applyEventBrandColor(brandPrimaryColor: string | null | undefined): boolean {
  const root = document.documentElement;
  const tokens = computeValidatedBrandTokens(brandPrimaryColor);
  if (!tokens) {
    root.style.removeProperty('--brand-light');
    root.style.removeProperty('--brand-ink-light');
    root.style.removeProperty('--brand-soft-light');
    root.style.removeProperty('--brand-dark');
    root.style.removeProperty('--brand-ink-dark');
    root.style.removeProperty('--brand-soft-dark');
    return false;
  }
  root.style.setProperty('--brand-light', tokens.lightAccent);
  root.style.setProperty('--brand-ink-light', tokens.lightInk);
  root.style.setProperty('--brand-soft-light', tokens.lightSoft);
  root.style.setProperty('--brand-dark', tokens.darkAccent);
  root.style.setProperty('--brand-ink-dark', tokens.darkInk);
  root.style.setProperty('--brand-soft-dark', tokens.darkSoft);
  return true;
}
