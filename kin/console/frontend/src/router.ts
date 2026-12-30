// Hash routes, so every page has a link that can be pasted: #/approvals/<id>, #/agents/<type>, and so on.
import { useEffect, useState } from 'preact/hooks';

export type Route = { page: string; parts: string[]; query: URLSearchParams };

export function parse(hash = location.hash): Route {
  const raw = hash.replace(/^#\/?/, '');
  const [path, q] = raw.split('?');
  const parts = path.split('/').filter(Boolean).map(decodeURIComponent);
  return { page: parts[0] || 'home', parts: parts.slice(1), query: new URLSearchParams(q || '') };
}

export function go(path: string) {
  const h = path.startsWith('#') ? path : `#/${path.replace(/^\//, '')}`;
  if (location.hash !== h) location.hash = h;
}

export function link(...parts: string[]) {
  return '#/' + parts.map(encodeURIComponent).join('/');
}

export function useRoute(): Route {
  const [r, setR] = useState(parse());
  useEffect(() => {
    const on = () => setR(parse());
    window.addEventListener('hashchange', on);
    return () => window.removeEventListener('hashchange', on);
  }, []);
  return r;
}
