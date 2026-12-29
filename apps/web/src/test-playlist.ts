import type { PersonalPlaylist, PersonalPlaylistEntry, Track } from '@/api/types';
import type { Handler } from './test-app';

type Body = { track_ids: string[]; after?: string; first?: boolean; allow_duplicates?: boolean; entry_ids: string[]; name: string };
/** What the server says with a status. */
const TEXTS: Record<number, string> = {
  400: 'name must be 1 to 100 characters',
  404: 'this song is no longer on the playlist',
  409: 'the playlist has changed; read it again',
  500: 'Internal server error',
  503: 'the library is being scanned; try again in a minute',
};
const refused = (status: number, text = TEXTS[status] ?? '') => ({ status, text });
type Entry = { id: string; track: string };

/** One user's personal playlists on the fake server, with the rules of the real one. */
export class FakePlaylists {
  private all = new Map<string, { name: string; entries: Entry[]; revision: number; used: number }>();
  private count = 0;
  private clock = 0;
  /** The next change is answered with this status, and does nothing. */
  refuse: number | null = null;
  /** The next change is done, but its answer gets lost. */
  lose = false;
  /** Runs before each request is answered. */
  before: (method: string, path: string) => unknown = () => {};

  constructor(private readonly songOf: (id: string) => Track = (id) => ({ id, title: `Title ${id}`, artist: 'Oxia', artists: [{ id: 'a1', name: 'Oxia' }], duration_seconds: 321, liked: false, banned: false })) {}

  /** Makes a playlist with entries e1, e2, … of these songs. */
  make(id: string, name: string, tracks: string[] = []): this {
    this.all.set(id, { name, entries: tracks.map((track) => ({ id: `e${++this.count}`, track })), revision: 0, used: ++this.clock });
    return this;
  }
  /** What another device does. */
  edit(id: string, change: (entries: Entry[]) => Entry[]) {
    const p = this.of(id);
    p.entries = change(p.entries);
    p.revision++;
  }
  /** A file leaves the library, which writes nothing to the playlists it was on. */
  forget(track: string) {
    for (const p of this.all.values()) p.entries = p.entries.filter((e) => e.track !== track);
  }
  drop(id: string) {
    this.all.delete(id);
  }
  has = (id: string) => this.all.has(id);
  /** The songs of a playlist in its order, and its entries. */
  tracks = (id: string) => this.of(id).entries.map((e) => e.track);
  entries = (id: string) => this.of(id).entries.map((e) => e.id);
  nameOf = (id: string) => this.of(id).name;
  names = () => this.list().map((p) => p.name);

  private of(id: string) {
    const p = this.all.get(id);
    if (!p) throw refused(404, 'playlist not found');
    return p;
  }
  private meta(id: string): PersonalPlaylist {
    const p = this.of(id);
    const time = new Date(Date.UTC(2026, 11, 27) + p.used * 1000).toISOString();
    return { id, name: p.name, song_count: p.entries.length, duration_seconds: p.entries.length * 321, created_at: time, updated_at: time, last_used_at: time, version: `${p.revision}-${p.entries.length}` };
  }
  /** A server from before issue #187 does not say which version was there before a change. */
  old = false;
  private answer(id: string, previous_version?: string): PersonalPlaylist {
    const now = this.meta(id);
    return this.old ? now : { ...now, previous_version: previous_version ?? now.version };
  }
  private list = () => [...this.all.keys()].map((id) => this.meta(id)).sort((a, b) => b.last_used_at.localeCompare(a.last_used_at));

  private place(entries: Entry[], { after, first }: Partial<Body>) {
    if (first) return 0;
    const at = entries.findIndex((e) => e.id === after);
    return at < 0 ? null : at + 1;
  }

  /** The routes for `signedIn` or `fakeApi`. */
  routes(): Record<string, Handler> {
    const idOf = (url: URL) => url.pathname.split('/')[3];
    const on =
      (fn: (id: string, body: Body, url: URL) => unknown, changes = true): Handler =>
      async (body, url) => {
        await this.before(changes ? 'change' : 'read', url.pathname + url.search);
        const { refuse, lose } = this;
        if (changes) [this.refuse, this.lose] = [null, false];
        if (changes && refuse) throw refused(refuse);
        const answer = fn(idOf(url), body as Body, url);
        if (changes && lose) throw refused(502);
        return answer;
      };
    /** `more`: how many entries it has more. The version before follows from that, as on the server. */
    const changed = (id: string, more = 0) => {
      const p = this.of(id);
      return this.answer(id, `${p.revision++}-${p.entries.length - more}`);
    };
    return {
      'GET /api/personal-playlists': on(() => ({ playlists: this.list() }), false),
      'POST /api/personal-playlists': on((_id, { name }) => {
        if (name.length > 100) throw refused(400);
        const id = `n${++this.count}`;
        this.make(id, name.trim());
        return this.meta(id);
      }),
      'GET /api/personal-playlists/{id}': on((id, _b, url) => {
        const offset = Number(url.searchParams.get('offset') ?? 0);
        const limit = Math.min(200, Number(url.searchParams.get('limit') ?? 100));
        const entries: PersonalPlaylistEntry[] = this.of(id).entries.slice(offset, offset + limit).map((e) => ({ id: e.id, added_at: '2026-12-27T00:00:00Z', track: this.songOf(e.track) }));
        return { playlist: this.meta(id), entries };
      }, false),
      'PUT /api/personal-playlists/{id}': on((id, { name }) => {
        if (name.length > 100) throw refused(400);
        this.of(id).name = name.trim();
        return this.answer(id);
      }),
      'DELETE /api/personal-playlists/{id}': on((id) => {
        this.of(id);
        this.drop(id);
      }),
      'POST /api/personal-playlists/{id}/entries': on((id, body) => {
        const p = this.of(id);
        const there = new Set(body.allow_duplicates ? [] : p.entries.map((e) => e.track));
        const added: { id: string; track_id: string }[] = [];
        const already_there: string[] = [];
        const missing: string[] = [];
        for (const track of body.track_ids) {
          if (track.startsWith('gone')) missing.push(track);
          else if (there.has(track)) already_there.push(track);
          else {
            if (!body.allow_duplicates) there.add(track);
            added.push({ id: `e${++this.count}`, track_id: track });
          }
        }
        const at = this.place(p.entries, body) ?? p.entries.length;
        p.entries.splice(at, 0, ...added.map((a) => ({ id: a.id, track: a.track_id })));
        if (added.length) p.used = ++this.clock;
        return { playlist: added.length ? changed(id, added.length) : this.answer(id), added, already_there, missing };
      }),
      'POST /api/personal-playlists/{id}/entries/remove': on((id, { entry_ids }) => {
        const p = this.of(id);
        const removed: { track_ids: string[]; after?: string; first?: boolean }[] = [];
        p.entries.forEach((e, i) => {
          if (!entry_ids.includes(e.id)) return;
          const before = p.entries[i - 1];
          if (before && entry_ids.includes(before.id)) removed.at(-1)!.track_ids.push(e.track);
          else removed.push({ track_ids: [e.track], ...(before ? { after: before.id } : { first: true }) });
        });
        const count = p.entries.length;
        p.entries = p.entries.filter((e) => !entry_ids.includes(e.id));
        return { playlist: removed.length ? changed(id, p.entries.length - count) : this.answer(id), removed };
      }),
      'PUT /api/personal-playlists/{id}/entries/{entryId}/position': on((id, body, url) => {
        const p = this.of(id);
        const entry = p.entries.find((e) => e.id === url.pathname.split('/')[5]);
        if (!entry) throw refused(404);
        const others = p.entries.filter((e) => e !== entry);
        const at = this.place(others, body);
        if (at === null) throw refused(409);
        others.splice(at, 0, entry);
        p.entries = others;
        return changed(id);
      }),
    };
  }
}
