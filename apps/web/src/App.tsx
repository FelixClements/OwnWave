import { useRef, type ReactNode } from 'react';
import { BrowserRouter, Navigate, Route, Routes, useLocation, useNavigate, type Location } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { ApiError } from '@/api/client';
import { AuthProvider, useAuth } from '@/lib/auth';
import { useSetupStatus } from '@/lib/queries';
import { PlayerProvider } from '@/player/PlayerProvider';
import { SessionCheckFailed, Shell } from '@/components/Shell';
import { Spinner } from '@/components/ui';
import { ArtistPage } from '@/pages/Artist';
import { GenrePage } from '@/pages/Genre';
import { HomePage } from '@/pages/Home';
import { InvitePage } from '@/pages/Invite';
import { LibraryPage } from '@/pages/Library';
import { LoginPage } from '@/pages/Login';
import { NotFoundPage } from '@/pages/NotFound';
import { PersonalPlaylistPage } from '@/pages/PersonalPlaylist';
import { PlaylistPage } from '@/pages/Playlist';
import { PlaylistsPage } from '@/pages/Playlists';
import { ReleasePage } from '@/pages/Release';
import { SearchPage } from '@/pages/Search';
import { SettingsDialog } from '@/pages/Settings';
import { SetupPage } from '@/pages/Setup';
import { StationPage } from '@/pages/Station';
import { StationsPage } from '@/pages/Stations';

export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 30_000,
      retry: (n, e) => !(e instanceof ApiError && e.status < 500) && n < 2,
      refetchOnWindowFocus: false,
    },
  },
});

/** Sends visitors to setup (first run) or login; admins stay in setup until it is done. */
function RequireUser({ children }: { children: ReactNode }) {
  const { user, loading, failed, loggedOut } = useAuth();
  const setup = useSetupStatus();
  const location = useLocation();
  if (loading || setup.isLoading) return <Spinner />;
  if (failed) return <SessionCheckFailed />;
  if (setup.data && !setup.data.has_users) return <Navigate to="/setup" replace />;
  if (!user) return <Navigate to="/login" replace state={loggedOut ? null : { from: location.pathname }} />;
  if (setup.data && !setup.data.setup_completed && user.is_admin) return <Navigate to="/setup" replace />;
  return <>{children}</>;
}

function RequireAdmin({ children }: { children: ReactNode }) {
  const { user } = useAuth();
  return user?.is_admin ? <>{children}</> : <Navigate to="/" replace />;
}

const isSettingsPath = (pathname: string) => pathname === '/settings' || pathname.startsWith('/settings/');

/**
 * The signed-in app. Settings (and admin) open as a popup over the page you were
 * on: the page keeps rendering behind it from the last non-settings location.
 */
function SignedInApp() {
  const location = useLocation();
  const navigate = useNavigate();
  const settingsOpen = isSettingsPath(location.pathname);
  const background = useRef<Partial<Location>>({ pathname: '/' });
  if (!settingsOpen) background.current = location;
  return (
    <>
      <Routes location={settingsOpen ? background.current : location}>
        <Route element={<Shell />}>
          <Route index element={<HomePage />} />
          <Route path="search" element={<SearchPage />} />
          <Route path="stations" element={<StationsPage />} />
          <Route path="station/:id" element={<StationPage />} />
          <Route path="artist/:id" element={<ArtistPage />} />
          <Route path="release/:id" element={<ReleasePage />} />
          <Route path="genre/:id" element={<GenrePage />} />
          <Route path="playlists" element={<PlaylistsPage />} />
          <Route path="playlist/:id" element={<PlaylistPage />} />
          <Route path="personal-playlist/:id" element={<PersonalPlaylistPage />} />
          <Route path="library" element={<LibraryPage />} />
          <Route
            path="admin"
            element={
              <RequireAdmin>
                <Navigate to="/settings/overview" replace />
              </RequireAdmin>
            }
          />
          <Route path="*" element={<NotFoundPage />} />
        </Route>
      </Routes>
      {settingsOpen && (
        <Routes>
          <Route path="settings/*" element={<SettingsDialog onClose={() => navigate(background.current, { state: background.current.state })} />} />
        </Routes>
      )}
    </>
  );
}

export function AppRoutes() {
  return (
    <Routes>
      <Route path="/login" element={<LoginPage />} />
      <Route path="/setup" element={<SetupPage />} />
      <Route path="/invite/:token" element={<InvitePage />} />
      <Route
        path="*"
        element={
          <RequireUser>
            <PlayerProvider>
              <SignedInApp />
            </PlayerProvider>
          </RequireUser>
        }
      />
    </Routes>
  );
}

export function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <AuthProvider>
        <BrowserRouter>
          <AppRoutes />
        </BrowserRouter>
      </AuthProvider>
    </QueryClientProvider>
  );
}
