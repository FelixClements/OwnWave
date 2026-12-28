import { describe, expect, it } from 'vitest';
import type { SearchHit } from '@/api/types';
import { stationRank, topResult, type Found } from './search';

const hit = (title: string, reason: SearchHit['reason'] = 'station', subtitle = '30 tracks'): SearchHit => ({ id: `station:${title}`, station_id: title, title, subtitle, reason, browsable: false, playable: true });
const song = (title: string, match_rank?: number) => ({ id: title, title, match_rank });
const artist = (name: string, match_rank?: number) => ({ id: name, name, match_rank });
const release = (title: string, match_rank: number) => ({ id: title, title, song_count: 3, match_rank });
const playlist = (name: string, match_rank: number) => ({ id: name, name, song_count: 3, match_rank });
const nothing: Found = { text: 'x', stations: [], artists: [], releases: [], songs: [], banned: () => false };
const top = (found: Partial<Found>) => {
  const t = topResult({ ...nothing, ...found });
  return t && [t.kind, t.kind === 'station' ? t.hit.title : t.kind === 'playlist' ? t.playlist.name : t.kind === 'artist' ? t.artist.name : t.kind === 'release' ? t.release.title : t.song.title];
};

describe('how well a station matches, on the scale of the API', () => {
  it.each<[string, SearchHit, number]>([
    ['techno', hit('Techno'), 0],
    ['beyonce', hit('Beyoncé'), 0],
    [' deep   HOUSE ', hit('Deep House'), 0],
    ['ac/dc', hit('AC/DC'), 0],
    ['deep', hit('Deep House'), 1],
    ['hou', hit('Deep House'), 2],
    ['echno', hit('Techno'), 4], // inside a word, where songs are not found at all
    // By what goes with its name.
    ['techno', hit('Bunker', 'genre', '30 tracks · House, Techno'), 2],
    ['queen rock you', hit('Rock', 'genre', '30 tracks · Rock'), 4], // only a part of the text
    ['workout', hit('Gym', 'playlist'), 3],
    ['oxia', hit('Late Night', 'artist'), 3],
    ['!!!', hit('Anything'), 4],
  ])('%s', (text, station, rank) => {
    expect(stationRank(text, station)).toBe(rank);
  });

  it('is not exact when the server left out words to find it', () => {
    expect(stationRank('techno radio', hit('Techno'), 'techno')).toBe(1);
    expect(stationRank('Techno', hit('Techno'), 'techno')).toBe(0);
  });
});

describe('the top result', () => {
  it('is what matches best, of any kind', () => {
    const all = { text: 'deep', stations: [hit('So Deep')], artists: [artist('Deep Purple', 1)], releases: [release('In the Deep', 2)], songs: [song('Deeper', 1)] };
    expect(top(all)).toEqual(['artist', 'Deep Purple']);
    expect(top({ ...all, songs: [song('Deep', 0)] })).toEqual(['song', 'Deep']);
    expect(top({ ...all, releases: [release('Deep', 0)] })).toEqual(['release', 'Deep']);
    expect(top({ ...all, stations: [hit('Deep')] })).toEqual(['station', 'Deep']);
  });

  it('is a station on a tie, then an artist, a release and a song', () => {
    const all = { text: 'deep', stations: [hit('Deep')], artists: [artist('Deep', 0)], releases: [release('Deep', 0)], songs: [song('Deep', 0)] };
    expect(top(all)?.[0]).toBe('station');
    expect(top({ ...all, stations: [] })?.[0]).toBe('artist');
    expect(top({ ...all, stations: [], artists: [] })?.[0]).toBe('release');
    expect(top({ ...all, stations: [], artists: [], releases: [] })?.[0]).toBe('song');
  });

  it('is a playlist of the user before an artist, but after a station', () => {
    const all = { text: 'deep', stations: [hit('Deep')], playlists: [playlist('Deep', 0)], artists: [artist('Deep', 0)] };
    expect(top(all)?.[0]).toBe('station');
    expect(top({ ...all, stations: [] })).toEqual(['playlist', 'Deep']);
    expect(top({ ...all, stations: [], playlists: [playlist('Deep Night', 1)] })?.[0]).toBe('artist');
  });

  it('is never a typo match when something matches as typed', () => {
    expect(top({ text: 'dune', stations: [], artists: [artist('Tune', 4)], songs: [song('Red Dune Song', 3)] })).toEqual(['song', 'Red Dune Song']);
    expect(top({ text: 'dune', stations: [hit('Late Night', 'artist')], artists: [artist('Tune', 4)] })).toEqual(['station', 'Late Night']);
  });

  it('is the best station, also when the server puts another one first', () => {
    expect(top({ text: 'house', stations: [hit('Late Night', 'playlist'), hit('House')] })).toEqual(['station', 'House']);
  });

  it('is never a banned song', () => {
    const banned = (s: { id: string }) => s.id === 'Deep';
    expect(top({ text: 'deep', songs: [song('Deep', 0), song('Deeper', 1)], banned })).toEqual(['song', 'Deeper']);
    expect(top({ text: 'deep', songs: [song('Deep', 0)], banned })).toBeNull();
  });

  it('is nothing without a match, or when nobody says how well something matches', () => {
    expect(top({})).toBeNull();
    expect(top({ songs: [song('x')], artists: [artist('x')] })).toBeNull();
  });
});
