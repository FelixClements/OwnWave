import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ReactNode, type RefObject } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { Sparkles, X } from 'lucide-react';
import clsx from 'clsx';
import { reasonOf } from '@/api/client';
import type { Home, StationSuggestion } from '@/api/types';
import { useAuth } from '@/lib/auth';
import { greeting, plural } from '@/lib/format';
import { inPlace, isStation, sectionsOf, type Shown } from '@/lib/home';
import { useDismissSuggestion, useHome, useSaveStation, useSuggestions } from '@/lib/queries';
import { usePlayer } from '@/player/PlayerProvider';
import { HomeItemCard, Tile } from '@/components/home-cards';
import { CardGrid, Section, pauseLabel, useStationPlay } from '@/components/media';
import { StationEditor } from '@/components/StationEditor';
import { useFocusNext } from '@/components/reorder';
import { Art, Button, ErrorText, IconButton, PauseGlyph, PlayGlyph } from '@/components/ui';

/** Nothing on the page moves this long after the user did something on it. */
const HANDS_ON_MS = 60_000;
const LOOK_AGAIN_MS = 5_000;

/**
 * Tells whether the user is at something on the page: the pointer is over it,
 * the focus is in it, or they touched it a moment ago.
 */
function useHands(page: RefObject<HTMLElement>) {
  const hands = useRef({ over: false, last: -Infinity });
  // Whoever comes back to the window has nothing in mind yet.
  useEffect(() => {
    const back = () => {
      if (document.visibilityState === 'visible') hands.current = { over: false, last: -Infinity };
    };
    document.addEventListener('visibilitychange', back);
    return () => document.removeEventListener('visibilitychange', back);
  }, []);
  const touched = () => void (hands.current.last = Date.now());
  return {
    busy: useCallback(() => hands.current.over || !!page.current?.contains(document.activeElement) || Date.now() - hands.current.last < HANDS_ON_MS, [page]),
    handlers: {
      onPointerOver: (e: React.PointerEvent) => void (hands.current.over = e.pointerType !== 'touch'),
      onPointerLeave: () => void (hands.current.over = false),
      onPointerDown: touched,
      onTouchMove: touched,
      onWheel: touched,
      onKeyDown: touched,
    },
  };
}

/**
 * The Home to show. While the user is at the page no card changes its place,
 * goes or comes: a newer answer only changes what the cards say. The rest of
 * it shows once they have left the page alone, or at their next visit.
 */
function useSteady(fresh: Home | undefined, busy: () => boolean): Home | undefined {
  const [shown, setShown] = useState(fresh);
  const latest = useRef(shown);
  latest.current = shown;
  // Before the page is painted: the first answer must not show late.
  useLayoutEffect(() => {
    if (!fresh || latest.current === fresh) return;
    if (!latest.current || !sectionsOf(latest.current).length || !busy()) {
      setShown(fresh);
      return;
    }
    setShown(inPlace(latest.current, fresh));
    const timer = setInterval(() => {
      if (busy()) return;
      clearInterval(timer);
      setShown(fresh);
    }, LOOK_AGAIN_MS);
    return () => clearInterval(timer);
  }, [fresh, busy]);
  return shown;
}

/** As high as a card in Home's grids, whose subtitles all have room for two lines. */
const EVEN_CARDS = '[&_[data-about]]:min-h-10';
/** Sections with at most six cards. The sixth would be alone in a second row of five. */
const UP_TO_SIX = ['stations_to_try', 'new_in_library'];
const FULL_ROW = 'xl:max-2xl:[&>:nth-child(6)]:hidden';
const TILES = 'grid grid-cols-2 gap-2 xl:grid-cols-3';

const Bone = ({ className }: { className: string }) => <div data-placeholder className={`rounded-md bg-card ${className}`} />;

/** Stands where the sections will be, with their size. */
function Placeholder() {
  return (
    <div role="status" aria-label="Loading Home">
      <div aria-hidden className="animate-pulse">
        <div className="mb-10">
          <Bone className="mb-3 h-8 w-44" />
          <div className={TILES}>
            {Array.from({ length: 6 }, (_, i) => (
              <Bone key={i} className="h-14" />
            ))}
          </div>
        </div>
        {[0, 1].map((n) => (
          <div key={n} className="mb-10">
            <Bone className="mb-3 h-8 w-52" />
            <CardGrid>
              {Array.from({ length: 6 }, (_, i) => (
                // The sixth would be alone in a second row of five.
                <div key={i} className={clsx('flex flex-col gap-3 p-3', i === 5 && 'xl:hidden 2xl:flex')}>
                  <Bone className="aspect-square w-full" />
                  <Bone className="h-16" />
                </div>
              ))}
            </CardGrid>
          </div>
        ))}
      </div>
    </div>
  );
}

const showAll = (to: string, what: string) => (
  <Link to={to} aria-label={`Show all ${what}`} className="text-[13px] font-bold text-muted hover:text-ink hover:underline">
    Show all
  </Link>
);
const ACTIONS: Record<string, ReactNode> = {
  your_stations: showAll('/stations', 'stations'),
  genre_stations: showAll('/stations?show=genre', 'genre stations'),
};

/**
 * Jump back in, as low rows: it is the first section and has more than
 * stations, and these are to be the largest part of the first screen.
 */
function Tiles({ items }: { items: Shown[] }) {
  const { error } = usePlayer();
  const pages: Record<string, string> = { station: 'station', release: 'release', playlist: 'playlist', personal_playlist: 'personal-playlist', artist: 'artist' };
  return (
    <>
      <div className={TILES}>
        {items.map((item) => (
          <HomeItemCard key={`${item.type} ${item.id}`} item={item} as={Tile} />
        ))}
      </div>
      {error && items.some((i) => error.href === `/${pages[i.type]}/${i.id}`) && (
        <div className="mt-2">
          <ErrorText error={error.message} />
        </div>
      )}
    </>
  );
}

/** A way on when there is nothing to play yet, or no station. It says only what is true in each of these cases. */
function Panel({ label, title, children, actions }: { label: string; title: string; children: ReactNode; actions: ReactNode }) {
  return (
    <section aria-label={label} className="mb-10 rounded-lg bg-card p-6">
      <h2 className="text-2xl font-bold tracking-tight">{title}</h2>
      <div className="mt-2 max-w-2xl text-sm text-muted">{children}</div>
      <div className="mt-5 flex flex-wrap gap-3">{actions}</div>
    </section>
  );
}

const LINK = 'inline-flex h-10 items-center rounded-full border border-line px-5 text-sm font-semibold transition hover:border-ink focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent';
const HOW = 'How to start';

/** For a new user: a station to play, and songs to like. */
function StartHere({ item }: { item: Shown }) {
  const { active: _, playing, onPlay } = useStationPlay({ id: item.id, name: item.title });
  const genre = item.station?.kind === 'genre';
  const play = `Play ${item.title}`;
  return (
    <Panel
      label={HOW}
      title="Start with a station"
      actions={
        <>
          <Button variant="primary" onClick={onPlay} className="min-w-0 max-w-full">
            {playing ? <PauseGlyph className="h-4 w-4 shrink-0" /> : <PlayGlyph className="h-4 w-4 shrink-0" />}
            <span className="truncate">{playing ? pauseLabel(play) : play}</span>
          </Button>
          <Link to="/library?tab=tracks" className={LINK}>
            Find songs to like
          </Link>
        </>
      }
    >
      Play {genre ? 'a genre station' : 'one of the stations below'}, or like songs with the heart. What you hear and like shapes this page: with time it has daily mixes and stations to try.
    </Panel>
  );
}

/** For whoever has no station here. The server can have left some out, so it does not say that there are none. */
function NoStations({ nothing, isNew, again }: { nothing: boolean; isNew: boolean; again: { retry: () => void; loading: boolean } }) {
  const { user } = useAuth();
  const [creating, setCreating] = useState(false);
  const scan = user?.is_admin && nothing;
  return (
    <>
      <Panel
        label={HOW}
        title={nothing && !isNew ? 'Nothing to show right now' : 'No stations to show'}
        actions={
          <>
            {scan && isNew && (
              <Link to="/settings/library" className={LINK}>
                Scan your music
              </Link>
            )}
            <Link to="/library?tab=tracks" className={LINK}>
              Look through the library
            </Link>
            <Button onClick={() => setCreating(true)}>Create a station</Button>
            {nothing && !isNew && (
              <Button loading={again.loading} onClick={again.retry}>
                Try again
              </Button>
            )}
          </>
        }
      >
        {nothing && !isNew ? (
          <p>What you played last, your stations and new music show up here.</p>
        ) : (
          <>
            <p>A genre gets a station once enough songs of the library have it. You can also start one from an artist or a song, and play and like any song of the library.</p>
            {nothing && <p className="mt-2">{scan ? 'If your music is not in the library yet, scan it first.' : 'If the library is still empty: an admin adds the music.'}</p>}
          </>
        )}
      </Panel>
      <StationEditor open={creating} onClose={() => setCreating(false)} />
    </>
  );
}

function SuggestionCard({ s, onDismiss }: { s: StationSuggestion; onDismiss: () => void }) {
  const save = useSaveStation();
  const dismiss = useDismissSuggestion();
  const error = save.error ?? dismiss.error;
  const navigate = useNavigate();
  return (
    <div className="group relative flex flex-col gap-3 rounded-lg p-3 transition hover:bg-card">
      <Art src={`/api/playlists/${encodeURIComponent(s.playlist_ids[0])}/cover`} name={s.name} className="aspect-square w-full shadow-lift" />
      <IconButton
        label={`Dismiss ${s.name}`}
        data-dismiss
        size="sm"
        className="absolute right-4 top-4 bg-black/60 text-ink opacity-0 focus:opacity-100 group-hover:opacity-100 [@media(hover:none)]:opacity-100"
        onClick={() => dismiss.mutate(s, { onSuccess: onDismiss })}
      >
        <X className="h-4 w-4" />
      </IconButton>
      <div className="min-w-0">
        <div className="truncate font-semibold">{s.name}</div>
        <div className="line-clamp-2 text-[13px] text-muted">
          Playlist · {plural(s.track_count, 'track')}
        </div>
      </div>
      <Button
        size="sm"
        variant="primary"
        aria-label={`Create station ${s.name}`}
        loading={save.isPending}
        onClick={() =>
          save.mutate(
            { body: { name: s.name, playlist_ids: s.playlist_ids, genres: [] } },
            { onSuccess: (st) => navigate(`/station/${st.id}`) },
          )
        }
      >
        Create station
      </Button>
      <ErrorText error={error && reasonOf(error)} />
    </div>
  );
}

/** For admins: stations of Spotify playlists that nobody made yet. */
function Suggestions() {
  const { data } = useSuggestions(true);
  const list = data?.suggestions ?? [];
  const box = useRef<HTMLDivElement>(null);
  // The button goes with its card.
  const focusNext = useFocusNext(box, data);
  if (!list.length) return null;
  return (
    <Section
      title="Suggested stations"
      action={
        <span className="flex items-center gap-1 text-[13px] text-muted">
          <Sparkles className="h-4 w-4" aria-hidden /> One per playlist
        </span>
      }
    >
      <div ref={box}>
        <CardGrid>
          {list.slice(0, 12).map((s) => (
            <SuggestionCard key={s.playlist_ids.join(',')} s={s} onDismiss={() => focusNext('[data-dismiss]')} />
          ))}
        </CardGrid>
      </div>
    </Section>
  );
}

export function HomePage() {
  const { user } = useAuth();
  const query = useHome();
  const page = useRef<HTMLDivElement>(null);
  const { busy, handlers } = useHands(page);
  const home = useSteady(query.data, busy);
  /** There is no Home to show. Also while it is asked for again, so that the button stays. */
  const failed = !home && query.errorUpdateCount > 0;
  const heading = useRef<HTMLHeadingElement>(null);
  const retry = async () => {
    const { isSuccess } = await query.refetch();
    // The button is gone, and the focus with it.
    if (isSuccess) setTimeout(() => document.activeElement === document.body && heading.current?.focus({ preventScroll: true }));
  };
  const again = { retry: () => void retry(), loading: query.isFetching };
  const sections = home ? sectionsOf(home) : [];
  const items = sections.flatMap((s) => s.items);
  const start = items.find((i) => i.station?.kind === 'genre') ?? items.find(isStation);

  return (
    <div className="-mx-4 -mt-16 bg-gradient-to-b from-[#123a37]/80 via-transparent to-transparent px-4 pt-20 md:-mx-8 md:px-8">
      <div className="mb-6 flex min-h-9 items-center justify-between gap-3">
        <h1 ref={heading} tabIndex={-1} className="text-2xl outline-none font-black tracking-tight sm:text-3xl">{greeting()}</h1>
        {home && query.isError && (
          <div role="status" className="flex shrink-0 items-center gap-3 text-[13px] text-muted">
            <span className="sr-only sm:not-sr-only">Not up to date</span>
            <Button size="sm" loading={again.loading} title={reasonOf(query.error)} onClick={again.retry}>
              Try again
            </Button>
          </div>
        )}
      </div>

      {home ? (
        <div ref={page} {...handlers}>
          {home.new_user && start && <StartHere item={start} />}
          {!start && items.length === 0 && <NoStations nothing isNew={home.new_user} again={again} />}
          {sections.map(({ type, title, items }) => (
            <Section key={type} title={title} action={ACTIONS[type]}>
              {type === 'jump_back_in' ? (
                <Tiles items={items} />
              ) : (
                <CardGrid className={clsx(EVEN_CARDS, UP_TO_SIX.includes(type) && FULL_ROW)}>
                  {items.map((item) => (
                    <HomeItemCard key={`${item.type} ${item.id}`} item={item} />
                  ))}
                </CardGrid>
              )}
            </Section>
          ))}
          {!start && items.length > 0 && <NoStations nothing={false} isNew={home.new_user} again={again} />}
        </div>
      ) : failed ? (
        <Panel
          label="Could not load Home"
          title="Could not load Home"
          actions={
            <Button loading={again.loading} onClick={again.retry}>
              Try again
            </Button>
          }
        >
          <div className="min-h-5">
            <ErrorText error={query.error && reasonOf(query.error)} />
          </div>
        </Panel>
      ) : (
        <Placeholder />
      )}
      {/* After the rest has come: they are below it, and nothing pushes them down. */}
      {user?.is_admin && (home || failed) ? <Suggestions /> : null}
    </div>
  );
}
