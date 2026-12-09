import { describe, expect, it } from 'vitest';
import { computeValidatedBrandTokens, contrastRatio, parseHexColor } from './theme';

describe('theme brand color validator', () => {
  it('rejects invalid hex or near-gray brand colors', () => {
    expect(computeValidatedBrandTokens(null)).toBeNull();
    expect(computeValidatedBrandTokens('not-a-color')).toBeNull();
    expect(computeValidatedBrandTokens('#808080')).toBeNull();
  });

  it('calibrates vivid brand colors to maintain WCAG AA ink contrast in light and dark modes', () => {
    const tokens = computeValidatedBrandTokens('#FFDD00'); // bright yellow fails on white without calibration
    expect(tokens).not.toBeNull();
    if (!tokens) return;

    const lightBg = parseHexColor(tokens.lightAccent)!;
    const lightInk = parseHexColor(tokens.lightInk)!;
    expect(contrastRatio(lightBg, lightInk)).toBeGreaterThanOrEqual(4.5);

    const darkBg = parseHexColor(tokens.darkAccent)!;
    const darkInk = parseHexColor(tokens.darkInk)!;
    expect(contrastRatio(darkBg, darkInk)).toBeGreaterThanOrEqual(4.5);
  });
});
