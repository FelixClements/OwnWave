import { describe, expect, it } from 'vitest';
import { discsOf } from './discs';

const songs = (...all: [disc: number | undefined, track: number | undefined][]) => all.map(([disc_number, track_number], i) => ({ id: `${i}`, title: `${i}`, disc_number, track_number }));
/** Each disc as "number: row numbers". */
const shown = (all: ReturnType<typeof songs>) => discsOf(all).map((d) => `${d.number}: ${d.songs.map((s) => s.n).join(' ')}`);

describe('the discs of a release', () => {
  it('are the groups the songs come in', () => {
    expect(shown(songs([1, 1], [1, 2], [2, 1], [2, 2], [2, 3]))).toEqual(['1: 1 2', '2: 1 2 3']);
  });
  it('are one when no song has a number', () => {
    expect(shown(songs([undefined, 1], [undefined, 2]))).toEqual(['1: 1 2']);
  });
  it('put a song without a number on the first, wherever it comes', () => {
    const all = songs([1, 1], [2, 1], [undefined, 3]);
    expect(shown(all)).toEqual(['1: 1 3', '2: 1']);
    expect(discsOf(all).flatMap((d) => d.songs.map((s) => s.song.id))).toEqual(['0', '2', '1']);
    expect(shown(songs([undefined, 1], [2, 1]))).toEqual(['1: 1', '2: 1']);
    expect(shown(songs([2, 1], [undefined, 1]))).toEqual(['1: 1', '2: 1']);
  });
  it('show the track numbers, also when songs are missing', () => {
    expect(shown(songs([undefined, 2], [undefined, 5], [undefined, 11]))).toEqual(['1: 2 5 11']);
  });
  it('count instead when a number is missing or there twice', () => {
    expect(shown(songs([undefined, 3], [undefined, 4], [undefined, undefined]))).toEqual(['1: 1 2 3']);
    expect(shown(songs([undefined, 1], [undefined, 1], [undefined, 2], [undefined, 2]))).toEqual(['1: 1 2 3 4']);
    // Each disc by itself.
    expect(shown(songs([1, 4], [1, 5], [2, undefined], [2, undefined]))).toEqual(['1: 4 5', '2: 1 2']);
  });
  it('are none for no songs', () => {
    expect(discsOf([])).toEqual([]);
  });
});
