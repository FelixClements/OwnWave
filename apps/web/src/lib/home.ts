import type { Home, HomeItem, HomeSection, Station } from '@/api/types';

/** The sections of Home this version knows (ADR 0015). The server decides which there are, and in what order. */
const SECTIONS = ['jump_back_in', 'made_for_you', 'your_stations', 'stations_to_try', 'new_in_library', 'genre_stations'];
/** The items besides stations. All they need is what they are of. */
const THINGS = ['release', 'playlist', 'personal_playlist', 'artist', 'try_artist_station'];

/** An item that a card can show. */
export type Shown = HomeItem & { id: string };
type ShownStation = Shown & { station: Station };

export const isStation = (item: HomeItem): item is ShownStation => item.type === 'station' && !!item.id && !!item.station;
const canShow = (item: HomeItem): item is Shown => isStation(item) || (THINGS.includes(item.type) && !!item.id);

/** What to show of Home: without sections and items of a type that is not known, and without a section of which nothing is left. */
export const sectionsOf = (home: Home): (Omit<HomeSection, 'items'> & { items: Shown[] })[] =>
  home.sections
    .filter((s) => SECTIONS.includes(s.type))
    .map((s) => ({ ...s, items: s.items.filter(canShow) }))
    .filter((s) => s.items.length > 0);

const sameItem = (a: HomeItem) => (b: HomeItem) => a.type === b.type && a.id === b.id;

/** The Home that shows, with what a newer one says about its cards. Every card stays where it is, also one that is no longer there. */
export const inPlace = (shown: Home, fresh: Home): Home => ({
  ...shown,
  sections: shown.sections.map((section) => {
    const items = fresh.sections.find((s) => s.type === section.type)?.items ?? [];
    return { ...section, items: section.items.map((item) => items.find(sameItem(item)) ?? item) };
  }),
});

/** Home without something that was deleted, wherever it was. */
export const without = (home: Home, type: string, id: string): Home => ({
  ...home,
  sections: home.sections.map((s) => ({ ...s, items: s.items.filter((i) => i.type !== type || i.id !== id) })),
});
