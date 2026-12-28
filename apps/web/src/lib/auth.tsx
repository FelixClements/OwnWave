import { createContext, useContext, useEffect, type ReactNode } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ApiError, api, call, setUnauthorizedHandler } from '@/api/client';
import type { User } from '@/api/types';
import { keys } from './queries';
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
  logout: () => Promise<void>;
};

/** Runs before the server is asked to end the session, for a last request that needs it. */
let beforeLogout: () => Promise<void> = async () => {};
export function setBeforeLogout(fn: () => Promise<void>) {
  beforeLogout = fn;
}

const AuthContext = createContext<AuthValue | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const qc = useQueryClient();
  const me = useQuery({
    queryKey: keys.me,
    queryFn: async () => {
      try {
        return await call(api.GET('/api/me'));
      } catch (e) {
        if (e instanceof ApiError && e.status === 401) return null;
        throw e;
      }
    },
    staleTime: Infinity,
  });

  useEffect(() => {
    setUnauthorizedHandler(() => {
      if (qc.getQueryData(keys.me)) qc.setQueryData(keys.me, null);
    });
  }, [qc]);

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
    login: async (username, password) => {
      await call(api.POST('/api/login', { body: { username, password } }));
      await refresh();
    },
    register: async (username, password, inviteToken, setupToken) => {
      await call(
        api.POST('/api/register', { body: { username, password, invite_token: inviteToken ?? '', setup_token: setupToken ?? '' } }),
      );
      await refresh();
    },
    logout: async () => {
      await beforeLogout();
      if (me.data) forgetSearches(me.data.id);
      await call(api.POST('/api/logout')).catch(() => {});
      qc.clear();
      qc.setQueryData(keys.me, null);
    },
  };
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthValue {
  const v = useContext(AuthContext);
  if (!v) throw new Error('useAuth outside AuthProvider');
  return v;
}
