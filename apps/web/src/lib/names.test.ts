import { describe, expect, it } from 'vitest';
import { searchable, sortedByName, textFilter } from './names';

const found = (filter: string, ...texts: (string | undefined)[]) => textFilter(filter)(searchable(...texts));

describe('a text filter', () => {
  it.each([
    ['BEYONCE', ['Beyoncé']],
    ['beyoncé', ['Beyonce']],
    ['don’t', ["Don't Stop"]],
    ['ac/dc', ['AC/DC']],
    ['ac dc', ['AC/DC']],
    ['arbo', ['Harbour']], // a part of a word
    ['oxia first', ['First', 'Oxia']], // in any order, over both
    ['first ox', ['First', 'Oxia']],
    ['  ', ['Anything']],
    ['', ['Anything']],
    ['!!!', ['!!!']],
    ['(', ['Mix (2)']],
    ['النور', ['فرقة النور']],
  ])('%s finds it', (filter, texts) => expect(found(filter, ...texts)).toBe(true));

  it.each([
    ['oxia second', ['First', 'Oxia']],
    ['!!!', ['First']],
    ['.*', ['First']],
    ['oxia', ['First', undefined]],
  ])('%s does not', (filter, texts) => expect(found(filter, ...texts)).toBe(false));
});

describe('sorting by name', () => {
  const sorted = (...names: string[]) => sortedByName(names, (n) => n);
  it('does not mind case and accents, and has numbers in order', () => {
    expect(sorted('vol 10', 'Élan', 'zoo', 'Vol 2', 'eko', 'Apple')).toEqual(['Apple', 'eko', 'Élan', 'Vol 2', 'vol 10', 'zoo']);
  });
  it('passes over a first “The” and signs, but not when that is the whole name', () => {
    expect(sorted('The Zombies', 'The Beatles', 'Air', '“Bad” Company', 'The The', 'Theodor', 'The', 'Can')).toEqual(['Air', '“Bad” Company', 'The Beatles', 'Can', 'The The', 'The', 'Theodor', 'The Zombies']);
  });
  it('has something for names of signs only, and keeps the order of equal names', () => {
    expect(sorted('b', '!!!', 'a')).toEqual(['!!!', 'a', 'b']);
    const hits = [{ n: 'Hits', by: 'Zoe' }, { n: 'Hits', by: 'Abe' }, { n: 'hits', by: 'Abe', second: true }, { n: 'Hits' }];
    expect(sortedByName(hits, (h) => h.n, (h) => h.by)).toEqual([hits[3], hits[1], hits[2], hits[0]]);
  });
  it('leaves the list it was given as it is', () => {
    const list = ['b', 'a'];
    sortedByName(list, (n) => n);
    expect(list).toEqual(['b', 'a']);
  });
});
