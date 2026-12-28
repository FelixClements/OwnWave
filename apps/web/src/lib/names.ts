import { words } from './search';

/** Texts as `textFilter` looks through them: their words as search compares them, and as they are written. */
export const searchable = (...texts: (string | undefined)[]) => {
  const all = texts.filter(Boolean).join(' ');
  return `${words(all).join(' ')} ${all.toLowerCase()}`;
};

/** Finds the texts with every word of the filter in them, or a part of one, in any order. */
export function textFilter(filter: string): (text: string) => boolean {
  const wanted = words(filter);
  if (wanted.length) return (text) => wanted.every((w) => text.includes(w));
  // Only signs, or nothing.
  const signs = filter.trim().toLowerCase();
  return (text) => text.includes(signs);
}

/** `base` compares without case and accents, and `numeric` puts 2 before 10. */
const collator = new Intl.Collator('en', { sensitivity: 'base', numeric: true });

/** What a name is sorted by: "The Beatles" are under B, and signs do not count. */
function sortKey(name: string): string {
  const all = words(name);
  return (all.length > 1 && all[0] === 'the' ? all.slice(1) : all).join(' ') || name.trim();
}

/** The items by name. `then` decides between those with the same name, before the order they had. */
export function sortedByName<T>(items: readonly T[], nameOf: (item: T) => string, then: (item: T) => string | undefined = () => ''): T[] {
  return items
    .map((item) => ({ item, name: sortKey(nameOf(item)), then: sortKey(then(item) ?? '') }))
    .sort((a, b) => collator.compare(a.name, b.name) || collator.compare(a.then, b.then))
    .map(({ item }) => item);
}
