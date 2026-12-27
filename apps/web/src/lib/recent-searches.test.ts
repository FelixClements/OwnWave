import { afterEach, describe, expect, it, vi } from 'vitest';
import { forgetSearch, forgetSearches, recentSearches, rememberSearch } from './recent-searches';

const KEY = 'ownwave.searches.a';

describe('recent searches', () => {
  afterEach(() => {
    vi.restoreAllMocks();
    localStorage.clear();
  });

  it('are the last ones first, each once, for their user', () => {
    rememberSearch('a', 'daft punk');
    rememberSearch('a', 'oxia');
    expect(rememberSearch('a', '  Daft   Punk ')).toEqual(['Daft Punk', 'oxia']);
    expect(recentSearches('a')).toEqual(['Daft Punk', 'oxia']);
    expect(recentSearches('b')).toEqual([]);
  });

  it('are 10 at most, and not longer than a search can be', () => {
    for (let i = 0; i < 15; i++) rememberSearch('a', `text ${i}`);
    expect(recentSearches('a')).toEqual(Array.from({ length: 10 }, (_, i) => `text ${14 - i}`));
    expect(rememberSearch('a', 'x'.repeat(5000))[0]).toHaveLength(200);
    expect(rememberSearch('a', '   ')).toHaveLength(10);
  });

  it('can be removed, one or all', () => {
    ['one', 'two', 'three'].forEach((t) => rememberSearch('a', t));
    expect(forgetSearch('a', 'two')).toEqual(['three', 'one']);
    expect(recentSearches('a')).toEqual(['three', 'one']);
    rememberSearch('b', 'other');
    forgetSearches('a');
    expect(localStorage.getItem(KEY)).toBeNull();
    expect(recentSearches('b')).toEqual(['other']);
    forgetSearch('b', 'other');
    expect(localStorage).toHaveLength(0);
  });

  it.each([
    ['{"v":1', []],
    ['{"a":1}', []],
    ['null', []],
    ['"text"', []],
    ['[1, null, "ok", {}, "", "  ", "OK"]', ['ok']],
  ])('survive a damaged entry: %s', (stored, kept) => {
    localStorage.setItem(KEY, stored);
    expect(recentSearches('a')).toEqual(kept);
    expect(rememberSearch('a', 'new')).toEqual(['new', ...kept]);
  });

  it('do without storage, and when it is full', () => {
    vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
      throw new DOMException('full', 'QuotaExceededError');
    });
    expect(rememberSearch('a', 'one')).toEqual(['one']);
    expect(recentSearches('a')).toEqual([]);
    vi.stubGlobal('localStorage', undefined);
    expect(rememberSearch('a', 'one')).toEqual(['one']);
    expect(recentSearches('a')).toEqual([]);
    expect(forgetSearch('a', 'one')).toEqual([]);
    expect(() => forgetSearches('a')).not.toThrow();
    vi.unstubAllGlobals();
  });
});
