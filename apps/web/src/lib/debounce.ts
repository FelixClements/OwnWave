import { useEffect, useRef, useState } from 'react';
import { useSearchParams } from 'react-router-dom';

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
