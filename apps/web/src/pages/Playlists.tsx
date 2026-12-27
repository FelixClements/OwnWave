import { useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { ListMusic, Plus } from 'lucide-react';
import type { Playlist } from '@/api/types';
import { useAuth } from '@/lib/auth';
import { timeAgo } from '@/lib/format';
import { usePersonalPlaylists, usePlaylistActions, usePlaylists } from '@/lib/queries';
import { usePlayer } from '@/player/PlayerProvider';
import { personalPlaylistSource } from '@/player/source';
import { PersonalPlaylistCard } from '@/components/cards';
import { CardGrid, Section, playlistCover } from '@/components/media';
import { NameDialog, usePlaylistChanges } from '@/components/personal-playlists';
import { Art, Button, Empty, ErrorText, Input, Spinner } from '@/components/ui';

export const matchPct = (p: Playlist) => (p.track_count ? Math.round((p.matched_count / p.track_count) * 100) : 0);

function PlaylistCard({ p }: { p: Playlist }) {
  const pct = matchPct(p);
  return (
    <Link to={`/playlist/${p.id}`} className="group flex flex-col gap-3 rounded-lg p-3 transition hover:bg-card">
      <div className="relative">
        <Art src={playlistCover(p)} name={p.name} className="aspect-square w-full shadow-lift" />
        <span className="absolute bottom-2 left-2 rounded-full bg-black/70 px-2 py-0.5 text-[11px] font-bold tabular-nums">{pct}% in library</span>
      </div>
      <div className="min-w-0">
        <div className="truncate font-semibold">{p.name}</div>
        <div className="text-[13px] text-muted">
          {p.matched_count} of {p.track_count} tracks
          {p.last_sync_error ? <span className="text-danger"> · sync failed</span> : p.last_synced_at && ` · synced ${timeAgo(p.last_synced_at)}`}
        </div>
      </div>
    </Link>
  );
}

/** The playlists of the user, which nobody else sees. */
function YourPlaylists() {
  const list = usePersonalPlaylists();
  const { create } = usePlaylistChanges();
  const { error } = usePlayer();
  const [naming, setNaming] = useState(false);
  const navigate = useNavigate();
  const playlists = list.data ?? [];
  return (
    <Section
      title="Your playlists"
      action={
        <Button onClick={() => setNaming(true)}>
          <Plus className="h-4 w-4" aria-hidden /> New playlist
        </Button>
      }
    >
      <ErrorText error={playlists.some((p) => personalPlaylistSource(p).href === error?.href) ? error?.message : null} />
      {playlists.length > 0 ? (
        <CardGrid>
          {playlists.map((p) => (
            <PersonalPlaylistCard key={p.id} playlist={p} />
          ))}
        </CardGrid>
      ) : list.isLoading ? (
        <Spinner />
      ) : list.isError ? (
        <div className="flex flex-wrap items-center gap-3 py-2">
          <ErrorText error="Could not load your playlists" />
          <Button size="sm" onClick={() => void list.refetch()}>
            Try again
          </Button>
        </div>
      ) : (
        <Empty title="Make your first playlist">Choose “Add to playlist” in the menu of any song or on the page of a release. Only you see your playlists.</Empty>
      )}
      {naming && (
        <NameDialog
          title="New playlist"
          submit="Make playlist"
          onName={async (name) => {
            const { id } = await create(name);
            navigate(`/personal-playlist/${id}`);
          }}
          onClose={() => setNaming(false)}
        />
      )}
    </Section>
  );
}

export function PlaylistsPage() {
  const { user } = useAuth();
  const { data, isLoading } = usePlaylists();
  const { add } = usePlaylistActions();
  const [url, setUrl] = useState('');
  const [adding, setAdding] = useState(false);
  return (
    <div className="pt-2">
      <h1 className="mb-6 text-3xl font-black tracking-tight">Playlists</h1>
      <YourPlaylists />
      <Section
        title="From Spotify"
        action={
          user?.is_admin &&
          !adding && (
            <Button onClick={() => setAdding(true)}>
              <Plus className="h-4 w-4" aria-hidden /> Add Spotify playlist
            </Button>
          )
        }
      >
        <p className="-mt-2 mb-4 text-sm text-muted">Public Spotify playlists that everyone here sees, synced daily. They only grow: songs Spotify drops stay.</p>
        {adding && (
          <form
            className="mb-8 flex max-w-2xl flex-col gap-3 rounded-lg bg-card p-4 sm:flex-row sm:items-end"
            onSubmit={(e) => {
              e.preventDefault();
              if (url.trim()) add.mutate(url.trim(), { onSuccess: () => (setUrl(''), setAdding(false)) });
            }}
          >
            <div className="flex-1">
              <Input label="Spotify playlist link" placeholder="https://open.spotify.com/playlist/37i9dQZF1DX1spT6G94GFC" value={url} onChange={(e) => setUrl(e.target.value)} autoFocus />
            </div>
            <Button type="submit" variant="primary" loading={add.isPending} disabled={!url.trim()}>
              Add and sync
            </Button>
            <Button variant="ghost" onClick={() => setAdding(false)}>
              Cancel
            </Button>
          </form>
        )}
        <ErrorText error={add.error} />
        {isLoading ? (
          <Spinner />
        ) : data?.length ? (
          <CardGrid>
            {data.map((p) => (
              <PlaylistCard key={p.id} p={p} />
            ))}
          </CardGrid>
        ) : (
          <Empty icon={<ListMusic className="h-12 w-12" />} title="No Spotify playlists yet">
            {user?.is_admin ? 'Paste a public Spotify playlist link to start.' : 'An admin adds Spotify playlists here.'}
          </Empty>
        )}
      </Section>
    </div>
  );
}
