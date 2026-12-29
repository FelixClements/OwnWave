import { useState } from 'react';
import { Link } from 'react-router-dom';
import clsx from 'clsx';
import { reasonOf } from '@/api/client';
import type { HomeItem, Station } from '@/api/types';
import { FALLBACK, nameColor, rgb } from '@/lib/color';
import { plural } from '@/lib/format';
import { isStation, type Shown } from '@/lib/home';
import { useArtistStation, useUnreadLists } from '@/lib/queries';
import { usePlayer } from '@/player/PlayerProvider';
import { stationSource } from '@/player/source';
import { ArtistCard, PersonalPlaylistCard, ReleaseCard, SpotifyPlaylistCard, type Look } from './cards';
import { Card, artistCover, pauseLabel, startedFrom, stationCover, useStationPlay, type CardProps } from './media';
import { Art, PlayButton } from './ui';

/** A card on Home says itself what is wrong: the page is long. */
function HomeCard(props: CardProps) {
  const { error } = usePlayer();
  return <Card {...props} error={props.error || (error?.href === props.to && error.message)} />;
}
type As = NonNullable<Look['as']>;

/**
 * The same as a low row, for Jump back in. A narrow one has its play button
 * on the cover and only its name, for which it has two lines.
 */
export function Tile({ to, art, title, subtitle, active, playing, playLabel, onPlay }: CardProps) {
  return (
    <div className="group relative min-w-0 rounded-md bg-white/[0.07] transition [container-type:inline-size] focus-within:bg-white/[0.14] hover:bg-white/[0.14]">
      <div className="flex h-14 items-center gap-3 pr-2 [@container(min-width:15rem)]:pr-14">
        <div className="w-14 shrink-0">{art}</div>
        <div className="min-w-0 flex-1">
          <Link
            to={to}
            className={clsx(
              'line-clamp-2 break-words text-[13px] font-bold leading-tight after:absolute after:inset-0 after:rounded-md focus-visible:outline-none focus-visible:after:outline focus-visible:after:outline-2 focus-visible:after:outline-accent',
              '[@container(min-width:15rem)]:line-clamp-1 [@container(min-width:15rem)]:text-sm',
              active && 'text-accent',
            )}
          >
            {title}
          </Link>
          <div data-about className="hidden truncate text-[13px] text-muted [@container(min-width:15rem)]:block">
            {subtitle}
          </div>
        </div>
      </div>
      {onPlay && (
        <PlayButton
          size="sm"
          playing={playing}
          label={playing ? pauseLabel(playLabel) : playLabel}
          onClick={onPlay}
          className={clsx(
            'absolute left-2.5 top-2.5 [@container(min-width:15rem)]:left-auto [@container(min-width:15rem)]:right-3',
            !playing && 'opacity-0 focus-visible:opacity-100 group-focus-within:opacity-100 group-hover:opacity-100 [@media(hover:none)]:opacity-100',
          )}
        />
      )}
    </div>
  );
}

const ART = 'aspect-square w-full shadow-lift';

/** What a station is, by who made it or what it started from. */
const kindOf = (s: Station, genre?: string) =>
  startedFrom(s) ??
  (s.kind !== 'genre' ? (s.shared ? 'Station' : 'Your station') : genre && genre !== s.name ? genre : s.parent_genre ? 'Style station' : 'Genre station');

function StationItem({ station, genre, as: As }: { station: Station; genre?: string; as: As }) {
  return (
    <As
      to={`/station/${station.id}`}
      art={<Art src={stationCover(station.id)} name={station.name} className={ART} />}
      title={station.name}
      subtitle={`${kindOf(station, genre)} · ${plural(station.track_count, 'track')}`}
      playLabel={`Play ${station.name}`}
      {...useStationPlay(station)}
    />
  );
}

/** The daily stations this version knows. Another one is a daily station all the same. */
const DAILY: Record<string, { label: string; about?: string }> = {
  daily_mix: { label: 'Daily mix' },
  rediscover: { label: 'New every day', about: 'Songs you liked and have not heard for a while' },
};

/** The artwork of a daily station: its genre in large letters on the colour of the genre, over the cover. */
function DailyArt({ station, type, date, text, label }: { station: Station; type: string; date: string; text: string; label: string }) {
  const [failed, setFailed] = useState(false);
  const rediscover = type === 'rediscover';
  const c = rediscover ? FALLBACK : nameColor(text);
  return (
    <div data-daily={type} aria-hidden className={clsx(ART, 'relative overflow-hidden rounded-md', rediscover ? 'text-black' : 'text-white')} style={{ backgroundColor: rgb(c), containerType: 'inline-size' }}>
      {/* The songs are others tomorrow, and so is the cover. */}
      {!failed && <img src={`${stationCover(station.id)}?day=${date}`} alt="" loading="lazy" onError={() => setFailed(true)} className="absolute inset-0 h-full w-full object-cover" />}
      <div className="absolute inset-0" style={{ backgroundImage: `linear-gradient(to bottom, ${rgb(c)} 45%, ${rgb(c, 0.15)})` }} />
      <div className="absolute inset-x-0 top-0 p-[8cqw]">
        <div className="text-[max(10px,7cqw)] font-semibold leading-tight opacity-80">{label}</div>
        <div className="mt-[2cqw] line-clamp-3 text-[14cqw] font-black leading-[1.05] tracking-tight [overflow-wrap:anywhere]">{text}</div>
      </div>
    </div>
  );
}

function DailyItem({ item, station, type, date }: { item: HomeItem; station: Station; type: string; date: string }) {
  const { label, about } = DAILY[type] ?? { label: 'New every day' };
  const artists = item.artists?.map((a) => a.name).join(', ');
  return (
    <HomeCard
      to={`/station/${station.id}`}
      art={<DailyArt key={date} station={station} type={type} date={date} text={item.genre?.name || station.name} label={label} />}
      title={station.name}
      subtitle={about ?? (artists || `${plural(station.track_count, 'track')}, new every day`)}
      playLabel={`Play ${station.name}`}
      {...useStationPlay(station)}
    />
  );
}

/**
 * An artist to start a station of. One press makes the station and plays it.
 * The card stays then, and is that of the station: the user may still be at
 * it. The rest of the card leads to the artist, before and after.
 */
function TryItem({ item, as: As }: { item: Shown; as: As }) {
  const player = usePlayer();
  const station = useArtistStation(item.id);
  const play = useStationPlay(station ?? { id: '', name: '' });
  const [failed, setFailed] = useState<string | null>(null);
  const starting = player.starting === item.id;
  const start = () => {
    setFailed(null);
    player.startArtistStation({ id: item.id }).catch((e: unknown) => setFailed(reasonOf(e)));
  };
  const error = station ? player.error?.href === stationSource(station).href && player.error.message : failed;
  return (
    <As
      to={`/artist/${item.id}`}
      art={<Art src={artistCover(item.id)} name={item.title} className={ART} />}
      title={item.title}
      subtitle={
        starting ? (
          'Starting…'
        ) : station ? (
          // Over the link of the card.
          <Link to={`/station/${station.id}`} className="relative rounded-sm hover:text-ink hover:underline focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent">
            Go to your artist station
          </Link>
        ) : (
          `New station · ${item.song_count === undefined ? 'their songs' : plural(item.song_count, 'song')} and similar ones`
        )
      }
      playLabel={station ? `Play ${station.name}` : `Start a station of ${item.title}`}
      {...(station ? play : { active: false, playing: false, onPlay: start })}
      error={error}
    />
  );
}

/** An item of Home, as a card or in another form. */
export function HomeItemCard({ item, as = HomeCard }: { item: Shown; as?: As }) {
  const { artistSongs, releaseSongs, playlistSongs } = useUnreadLists();
  const { id, title, song_count } = item;
  if (isStation(item)) {
    const { station } = item;
    const daily = station.made_for_you;
    if (daily && as === HomeCard) return <DailyItem item={item} station={station} {...daily} />;
    return <StationItem station={station} genre={item.genre?.name} as={as} />;
  }
  switch (item.type) {
    case 'release':
      return <ReleaseCard release={{ id, title, album_artist: item.album_artist, song_count }} songs={releaseSongs({ id, title })} as={as} />;
    case 'artist':
      return <ArtistCard artist={{ id, name: title, song_count }} songs={artistSongs({ id, name: title })} as={as} />;
    case 'personal_playlist':
      return <PersonalPlaylistCard playlist={{ id, name: title, song_count, version: item.version }} as={as} />;
    case 'try_artist_station':
      return <TryItem item={item} as={as} />;
    default:
      return <SpotifyPlaylistCard playlist={{ id, name: title, song_count, has_cover: !!item.has_cover }} songs={playlistSongs({ id, name: title })} as={as} />;
  }
}
