import type { Track } from '@/api/types';

export type Disc<T> = {
  number: number;
  /** `n`: the number its row shows. */
  songs: { song: T; n: number }[];
};

/**
 * The songs of a release by disc, in the order they come. A song without a
 * disc number is on the first disc: until a scan has read the numbers, a
 * release can have them for some songs only, or for none.
 *
 * A row shows the track number of its file, so a release that is not complete
 * shows what is missing. When a disc has a song without a number, or a number
 * twice, its songs are counted instead.
 */
export function discsOf<T extends Pick<Track, 'disc_number' | 'track_number'>>(songs: readonly T[]): Disc<T>[] {
  const discs = new Map<number, T[]>();
  for (const song of songs) {
    const number = song.disc_number ?? 1;
    discs.set(number, [...(discs.get(number) ?? []), song]);
  }
  return [...discs]
    .sort(([a], [b]) => a - b)
    .map(([number, on]) => {
      const numbered = on.every((s, i) => s.track_number !== undefined && (i === 0 || s.track_number > (on[i - 1].track_number ?? Infinity)));
      return { number, songs: on.map((song, i) => ({ song, n: numbered ? song.track_number! : i + 1 })) };
    });
}
