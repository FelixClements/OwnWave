import { createContext, useContext, useEffect, useMemo, useSyncExternalStore, type ReactNode } from 'react';
import { useQueryClient, type QueryKey } from '@tanstack/react-query';
import { Check, Plus } from 'lucide-react';
import type { FollowedArtist, SavedRelease } from '@/api/types';
import { ApiError } from '@/api/client';
import { quoted } from '@/lib/format';
import { showMessage } from '@/lib/message';
import { followArtist, isMissing, keys, saveRelease, useFollowedArtistList, useSavedReleaseList } from '@/lib/queries';
import { Switches, applied } from '@/lib/switches';
import { Button } from './ui';

type Value = { saves: Switches<SavedRelease>; follows: Switches<FollowedArtist> };
const Context = createContext<Value | null>(null);

function useYourMusic(): Value {
  const v = useContext(Context);
  if (!v) throw new Error('useYourMusic outside YourMusicProvider');
  return v;
}

const why = (e: unknown, missing: string) => (isMissing(e) ? missing : e instanceof ApiError ? e.message : 'the server cannot be reached');

/** The one place that saves releases and follows artists, whatever page the user is on. */
export function YourMusicProvider({ children }: { children: ReactNode }) {
  const qc = useQueryClient();
  const value = useMemo<Value>(() => {
    /** What says that an item is on: the list, and its own page. */
    const switches = <T extends { id: string }>(
      list: QueryKey,
      pageOf: (id: string) => QueryKey,
      field: 'saved' | 'followed',
      send: (id: string, on: boolean) => Promise<unknown>,
      sayFailed: (item: T, on: boolean, e: unknown) => string,
    ) => {
      const readAgain = (id: string) => [list, pageOf(id)].forEach((queryKey) => void qc.invalidateQueries({ queryKey, exact: true }));
      return new Switches<T>({
        send: ({ id }, on) => send(id, on),
        done: async (item, on) => {
          const page = pageOf(item.id);
          // An answer that was on its way may be from before the change.
          await Promise.all([list, page].map((queryKey) => qc.cancelQueries({ queryKey, exact: true })));
          qc.setQueryData<T[]>(list, (all) => all && applied(all, [{ item, on }]));
          qc.setQueryData<object>(page, (now) => now && { ...now, [field]: on });
          readAgain(item.id);
        },
        failed: (item, on, e) => {
          showMessage(sayFailed(item, on, e));
          // Without an answer it may have been done.
          readAgain(item.id);
        },
      });
    };
    return {
      saves: switches<SavedRelease>(keys.savedReleases, keys.release, 'saved', (id, on) => saveRelease(qc, id, on), ({ title }, on, e) =>
        `${on ? `Could not save ${quoted(title)}` : `${quoted(title)} is still saved`}: ${why(e, 'it is not in the library any more')}`,
      ),
      follows: switches<FollowedArtist>(keys.followedArtists, keys.artist, 'followed', followArtist, ({ name }, on, e) =>
        `${on ? `Could not follow ${quoted(name)}` : `You still follow ${quoted(name)}`}: ${why(e, 'they are not in the library any more')}`,
      ),
    };
  }, [qc]);

  // The next user hears nothing of what this one did.
  useEffect(() => {
    const ends = [value.saves.open(), value.follows.open()];
    return () => ends.forEach((end) => end());
  }, [value]);

  return <Context.Provider value={value}>{children}</Context.Provider>;
}

const useWaiting = <T extends { id: string }>(switches: Switches<T>) => useSyncExternalStore(switches.subscribe, () => switches.waiting);

/** Whether an item is on, and a press of its button. `was`: what the server said last. */
function useSwitch<T extends { id: string }>(switches: Switches<T>, item: T, was = false) {
  const on = useWaiting(switches).get(item.id)?.on ?? was;
  return { on, press: () => switches.set(item, !(switches.waiting.get(item.id)?.on ?? was)) };
}

const now = () => new Date().toISOString();

/** What a list shows of something is taken from its page until the server has given the list. */
export const useSaved = ({ id, title, album_artist, song_count, saved }: Omit<SavedRelease, 'saved_at'> & { saved?: boolean }) =>
  useSwitch(useYourMusic().saves, { id, title, album_artist, song_count, saved_at: now() }, saved);
export const useFollowed = ({ id, name, song_count, followed }: Omit<FollowedArtist, 'followed_at'> & { followed?: boolean }) =>
  useSwitch(useYourMusic().follows, { id, name, song_count, followed_at: now() }, followed);

/** The list with the changes that the server has not answered yet. */
function useWith<T extends { id: string }>(query: { data?: T[]; isError: boolean; refetch: () => unknown }, switches: Switches<T>) {
  const waiting = useWaiting(switches);
  const { data, isError, refetch } = query;
  return { data: useMemo(() => data && applied(data, waiting.values()), [data, waiting]), isError, refetch };
}
export const useSavedReleases = () => useWith(useSavedReleaseList(), useYourMusic().saves);
export const useFollowedArtists = () => useWith(useFollowedArtistList(), useYourMusic().follows);

/** A button that is on or off. `label` names what it does and stays the same: a screen reader says with it whether it is on. */
export function SwitchButton({ on, onPress, label, words: [off, done], describedBy }: { on: boolean; onPress: () => void; label: string; words: [off: string, on: string]; describedBy?: string }) {
  const Icon = on ? Check : Plus;
  return (
    // As wide with either word, so that what is next to it stays in its place.
    <Button aria-label={label} aria-pressed={on} aria-describedby={describedBy} onClick={onPress} className="min-w-[7.5rem]">
      <Icon className={on ? 'h-4 w-4 text-accent' : 'h-4 w-4'} aria-hidden /> {on ? done : off}
    </Button>
  );
}
