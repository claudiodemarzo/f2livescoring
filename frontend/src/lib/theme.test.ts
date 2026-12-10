import { describe, expect, it } from 'vitest';
import { computeValidatedBrandTokens, contrastRatio, parseHexColor } from './theme';

describe('theme brand color validator', () => {
  it('rejects invalid hex or near-gray brand colors', () => {
    expect(computeValidatedBrandTokens(null)).toBeNull();
    expect(computeValidatedBrandTokens('not-a-color')).toBeNull();
    expect(computeValidatedBrandTokens('#808080')).toBeNull();
  });

  it('calibrates vivid brand colors to maintain WCAG AA contrast on buttons, surfaces, and soft tints (AUD-23)', () => {
    const lightSurface = parseHexColor('#FFFFFF')!;
    const darkSurface = parseHexColor('#15181E')!;

    for (const hex of ['#FFDD00', '#E04010', '#D94316', '#00E5FF', '#1D4ED8', '#0A1A44', '#FF00AA']) {
      const tokens = computeValidatedBrandTokens(hex);
      expect(tokens).not.toBeNull();
      if (!tokens) continue;

      const lightBg = parseHexColor(tokens.lightAccent)!;
      const lightInk = parseHexColor(tokens.lightInk)!;
      const lightSoft = parseHexColor(tokens.lightSoft)!;
      expect(contrastRatio(lightBg, lightInk)).toBeGreaterThanOrEqual(4.5);
      expect(contrastRatio(lightBg, lightSoft)).toBeGreaterThanOrEqual(4.5);
      expect(contrastRatio(lightBg, lightSurface)).toBeGreaterThanOrEqual(4.5);

      const darkBg = parseHexColor(tokens.darkAccent)!;
      const darkInk = parseHexColor(tokens.darkInk)!;
      const darkSoft = parseHexColor(tokens.darkSoft)!;
      expect(contrastRatio(darkBg, darkInk)).toBeGreaterThanOrEqual(4.5);
      expect(contrastRatio(darkBg, darkSoft)).toBeGreaterThanOrEqual(4.5);
      expect(contrastRatio(darkBg, darkSurface)).toBeGreaterThanOrEqual(4.5);
    }
  });
});
