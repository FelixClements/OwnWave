/**
 * What a user searched for, on this device. A text counts when they press
 * Enter or a result, so the pauses while typing leave nothing behind.
 */

const MAX = 10;
/** The server reads no more of a search. */
const MAX_LENGTH = 200;

const storageKey = (userId: string) => `ownwave.searches.${userId}`;

const tidy = (text: string) => text.trim().replace(/\s+/g, ' ').slice(0, MAX_LENGTH);
const same = (a: string) => (b: string) => a.toLowerCase() === b.toLowerCase();

/** The last ones first. What is stored may be damaged. */
export function recentSearches(userId: string): string[] {
  try {
    const stored: unknown = JSON.parse(localStorage.getItem(storageKey(userId)) ?? '[]');
    if (!Array.isArray(stored)) return [];
    const texts = stored.filter((t): t is string => typeof t === 'string').map(tidy).filter(Boolean);
    return texts.filter((t, i) => texts.findIndex(same(t)) === i).slice(0, MAX);
  } catch {
    return [];
  }
}

/** These return the list as it is then, also when it cannot be stored. */
export function rememberSearch(userId: string, text: string): string[] {
  const next = tidy(text);
  const before = recentSearches(userId);
  return next ? store(userId, [next, ...before.filter((t) => !same(next)(t))].slice(0, MAX)) : before;
}

export function forgetSearch(userId: string, text: string): string[] {
  return store(userId, recentSearches(userId).filter((t) => !same(tidy(text))(t)));
}

export function forgetSearches(userId: string): string[] {
  return store(userId, []);
}

function store(userId: string, texts: string[]): string[] {
  try {
    if (texts.length) localStorage.setItem(storageKey(userId), JSON.stringify(texts));
    else localStorage.removeItem(storageKey(userId));
  } catch {
    // Full, or not there: then they are not kept.
  }
  return texts;
}
