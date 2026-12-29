import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ApiError, api, call, forgetRequests, setUnauthorizedHandler } from '@/api/client';
import type { User } from '@/api/types';
import { keys } from './queries';
import { hideMessage } from './message';
import { forgetSearches } from './recent-searches';

type AuthValue = {
  /** Null when signed out, and also while that is not known: see `loading` and `failed`. */
  user: User | null;
  loading: boolean;
  /** Why the server could not say who is signed in. That is not signed out. */
  failed: unknown;
  retry: () => void;
  login: (username: string, password: string) => Promise<void>;
  register: (username: string, password: string, inviteToken?: string, setupToken?: string) => Promise<void>;
  logout: () => void;
  /** The user logged out here. The next one starts on the home page, not where this one was. */
  loggedOut: boolean;
};

/** Runs before the server is asked to end the session, for a last request that needs it. */
let beforeLogout: () => Promise<void> = async () => {};
export function setBeforeLogout(fn: () => Promise<void>) {
  beforeLogout = fn;
}

/** The last request may take this long, and then the log out itself. */
const LAST_REQUEST_MS = 2000;
const LOG_OUT_MS = 5000;

/**
 * Stored from the log out until the server knows of it. The cookie of the
 * session is not for scripts to remove: without this, a user who logged out
 * while the server was away would be signed in again after a reload.
 */
const unfinished = {
  key: 'ownwave.logout',
  get: () => {
    try {
      return localStorage.getItem(unfinished.key) !== null;
    } catch {
      return false;
    }
  },
  set: (on: boolean) => {
    try {
      if (on) localStorage.setItem(unfinished.key, '1');
      else localStorage.removeItem(unfinished.key);
    } catch {
      // Not there: then the log out is tried once.
    }
  },
};

/**
 * Who is signed in, for the other tabs. They share the cookie of the session, so
 * what they ask is asked by this user, whoever they show.
 */
const signedInUser = {
  key: 'ownwave.user',
  get: () => {
    try {
      return localStorage.getItem(signedInUser.key);
    } catch {
      return null;
    }
  },
  set: (id: string | null) => {
    try {
      if (id) localStorage.setItem(signedInUser.key, id);
      else localStorage.removeItem(signedInUser.key);
    } catch {
      // Not there: then a tab hears of it when it is loaded again.
    }
  },
};

async function endSession() {
  try {
    await call(api.POST('/api/logout', { keepalive: true, signal: AbortSignal.timeout?.(LOG_OUT_MS) }));
  } catch (e) {
    if (!(e instanceof ApiError && e.status === 401)) throw e; // it is over already
  }
  unfinished.set(false);
}

const AuthContext = createContext<AuthValue | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const qc = useQueryClient();
  const me = useQuery({
    queryKey: keys.me,
    queryFn: async () => {
      if (unfinished.get()) await endSession();
      try {
        return await call(api.GET('/api/me'));
      } catch (e) {
        if (e instanceof ApiError && e.status === 401) return null;
        throw e;
      }
    },
    staleTime: Infinity,
  });

  const [loggedOut, setLoggedOut] = useState(false);
  /** The log out that the server has not answered yet. */
  const leaving = useRef<Promise<void>>(Promise.resolve());

  /** Shows the login page. The user's pages go first, or they would ask for what is taken from them. */
  const leave = () => {
    forgetRequests();
    void qc.cancelQueries();
    qc.getMutationCache().clear();
    hideMessage();
    qc.setQueryData(keys.me, null);
  };
  useEffect(() => {
    setUnauthorizedHandler(() => {
      if (qc.getQueryData(keys.me)) leave();
    });
  }, [qc]);
  const nobody = me.data === null;
  useEffect(() => {
    if (nobody) qc.removeQueries({ predicate: (q) => q.queryKey[0] !== keys.me[0] && q.queryKey[0] !== keys.setup[0] });
  }, [qc, nobody]);

  const userId = me.data?.id;
  useEffect(() => {
    if (userId) signedInUser.set(userId);
  }, [userId]);

  /** Another tab logged this user out, or signed somebody in. */
  const follow = useRef<() => void>(() => {});
  follow.current = () => {
    const signedIn = signedInUser.get();
    if (userId && unfinished.get()) {
      setLoggedOut(true);
      void beforeLogout().catch(() => {});
      leave();
    } else if (signedIn && signedIn !== userId && !unfinished.get()) {
      if (userId) {
        setLoggedOut(true);
        leave();
      }
      void refresh().then(() => setLoggedOut(false));
    }
  };
  useEffect(() => {
    const stored = (e: StorageEvent) => {
      if (e.storageArea === localStorage && e.newValue !== null && (e.key === unfinished.key || e.key === signedInUser.key)) follow.current();
    };
    // A tab that slept may not have heard of it.
    const shown = () => {
      if (document.visibilityState === 'visible' && qc.getQueryData(keys.me)) follow.current();
    };
    window.addEventListener('storage', stored);
    document.addEventListener('visibilitychange', shown);
    return () => {
      window.removeEventListener('storage', stored);
      document.removeEventListener('visibilitychange', shown);
    };
  }, [qc]);

  /** A log out that arrives after the next user signed in would sign them out again. */
  const signIn = async (send: () => Promise<unknown>) => {
    await leaving.current;
    await send();
    unfinished.set(false); // the cookie is another one now
    setLoggedOut(false);
    await refresh();
  };

  const refresh = async () => {
    qc.removeQueries({ predicate: (q) => q.queryKey[0] !== 'me' });
    await qc.invalidateQueries({ queryKey: keys.me });
    await qc.invalidateQueries({ queryKey: keys.setup });
  };

  const value: AuthValue = {
    user: me.data ?? null,
    loading: me.isLoading,
    failed: me.data === undefined ? me.error : null,
    retry: () => void me.refetch(),
    login: (username, password) => signIn(() => call(api.POST('/api/login', { body: { username, password } }))),
    register: (username, password, inviteToken, setupToken) =>
      signIn(() => call(api.POST('/api/register', { body: { username, password, invite_token: inviteToken ?? '', setup_token: setupToken ?? '' } }))),
    loggedOut,
    logout: () => {
      const last = beforeLogout();
      if (me.data) forgetSearches(me.data.id);
      signedInUser.set(null);
      unfinished.set(true);
      setLoggedOut(true);
      leave();
      leaving.current = Promise.race([last, new Promise((r) => setTimeout(r, LAST_REQUEST_MS))])
        .then(endSession)
        .catch(() => {}); // tried again at the next start
    },
  };
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthValue {
  const v = useContext(AuthContext);
  if (!v) throw new Error('useAuth outside AuthProvider');
  return v;
}
