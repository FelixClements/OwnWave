import { useEffect, useRef, useState } from 'react';
import { useLocation, useNavigate, useSearchParams } from 'react-router-dom';

/** The value once it has stayed the same for `ms`, for searching while typing. */
export function useDebounced<T>(value: T, ms = 250): T {
  const [v, setV] = useState(value);
  useEffect(() => {
    const t = setTimeout(() => setV(value), ms);
    return () => clearTimeout(t);
  }, [value, ms]);
  return v;
}

/**
 * A text field for the page's ?q=, which follows a moment after the user
 * stops typing. A link to the page with another ?q= changes the field.
 * `filter`: another part of the address, which goes when the text is cleared.
 */
export function useSearchText(filter?: string) {
  const [params, setParams] = useSearchParams();
  const query = (params.get('q') ?? '').trim();
  const [text, setText] = useState(query);
  const typed = useDebounced(text.trim());
  useEffect(() => setText((t) => (t.trim() === query ? t : query)), [query]);
  const latest = useRef({ query, params, setParams });
  latest.current = { query, params, setParams };
  useEffect(() => {
    const { query, params, setParams } = latest.current;
    if (typed === query) return;
    const next = new URLSearchParams(params);
    if (typed) next.set('q', typed);
    else for (const name of ['q', filter]) name && next.delete(name);
    setParams(next, { replace: true });
  }, [typed]);
  return { text, setText, query };
}

/**
 * A text field for what belongs to this visit of a page: it is there again
 * after going back and after a reload. It is kept with the page in the
 * browser's history, and not in the address, so that it can be the user's: one
 * who signs in later and goes back does not see it.
 */
export function useVisitText(userId: string | undefined) {
  const { pathname, search, state } = useLocation();
  const navigate = useNavigate();
  const kept: { user: string; text: string } | undefined = state?.filter;
  const before = kept && kept.user === userId ? kept.text : '';
  const [text, setText] = useState(before);
  const typed = useDebounced(text.trim());
  useEffect(() => setText((t) => (t.trim() === before ? t : before)), [before]);
  const latest = useRef(() => {});
  latest.current = () => {
    if (typed !== before) navigate({ pathname, search }, { replace: true, state: { ...state, filter: typed ? { user: userId, text: typed } : undefined } });
  };
  useEffect(() => latest.current(), [typed]);
  return { text, setText };
}
