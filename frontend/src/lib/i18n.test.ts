import { describe, expect, it } from 'vitest';
import { getLocaleKeys, t, type I18nKey } from './i18n';

describe('i18n parity (AUD-23.6)', () => {
  it('has identical, non-empty keys across English and Italian dictionaries', () => {
    const enKeys = getLocaleKeys('en').sort();
    const itKeys = getLocaleKeys('it').sort();
    expect(itKeys).toEqual(enKeys);

    for (const key of enKeys as I18nKey[]) {
      expect(t('en', key).trim().length).toBeGreaterThan(0);
      expect(t('it', key).trim().length).toBeGreaterThan(0);
    }
  });
});
