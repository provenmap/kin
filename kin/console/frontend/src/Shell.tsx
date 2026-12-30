// The frame around every page: navigation, who is signed in, and the command palette (⌘K or Ctrl+K).
import { ComponentChildren, FunctionComponent } from 'preact';
import { useEffect, useMemo, useRef, useState } from 'preact/hooks';
import { api, Me } from './api';
import { go, Route } from './router';
import { inField, useData } from './ui';
import { Home } from './pages/Home';
import { Approvals } from './pages/Approvals';
import { Agents } from './pages/Agents';
import { Policies } from './pages/Policies';
import { Specs, Workflows } from './pages/Workflows';
import { Participants } from './pages/Participants';
import { Audit } from './pages/Audit';
import { Data } from './pages/Data';

export type PageProps = { me: Me; route: Route };

type Page = { id: string; label: string; key: string; component: FunctionComponent<PageProps>; show?: (me: Me) => boolean };

export const PAGES: Page[] = [
  { id: 'home', label: 'What needs you', key: 'h', component: Home },
  { id: 'approvals', label: 'Approvals', key: 'i', component: Approvals },
  { id: 'agents', label: 'Agents', key: 'a', component: Agents },
  { id: 'policies', label: 'Policies', key: 'p', component: Policies },
  { id: 'workflows', label: 'Workflows', key: 'w', component: Workflows },
  { id: 'specs', label: 'Workflow specs', key: 's', component: Specs, show: () => false },
  { id: 'participants', label: 'Participants', key: 'm', component: Participants },
  { id: 'audit', label: 'Audit log', key: 'l', component: Audit },
  { id: 'data', label: 'Erase data', key: 'e', component: Data, show: (me) => me.can.admin },
];

export function Shell({ me, route, onSignOut }: { me: Me; route: Route; onSignOut: () => void }) {
  const [palette, setPalette] = useState(false);
  const [menu, setMenu] = useState(false);
  const counts = useData<{ items: unknown[] }>('approvals?view=mine', ['approvals']);
  const page = PAGES.find((p) => p.id === route.page) || PAGES[0];
  const Component = page.component;
  useEffect(() => {
    const on = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') { e.preventDefault(); setPalette((x) => !x); return; }
      if (inField(e) || e.metaKey || e.ctrlKey || e.altKey) return;
      if (e.key === 'g') { goNext = true; setTimeout(() => (goNext = false), 1200); return; }
      if (goNext) {
        const p = PAGES.find((x) => x.key === e.key);
        goNext = false;
        if (p) { e.preventDefault(); go(p.id); }
      }
    };
    window.addEventListener('keydown', on);
    return () => window.removeEventListener('keydown', on);
  }, []);
  useEffect(() => { setMenu(false); }, [route.page]);
  const signOut = async () => { await api('auth/logout', {}).catch(() => null); onSignOut(); };
  const waiting = counts.data?.items.length || 0;
  return <div class={`shell${menu ? ' menu-open' : ''}`}>
    <a class="skip" href="#main" onClick={(e) => { e.preventDefault(); document.getElementById('main')?.focus(); }}>Skip to the page</a>
    <header class="top">
      <button class="btn ghost menu-btn" aria-expanded={menu} aria-controls="nav" onClick={() => setMenu(!menu)}>Menu</button>
      <span class="brand">{me.title}</span>
      <button class="btn ghost palette-btn" onClick={() => setPalette(true)} aria-keyshortcuts="Meta+K Control+K">
        Go to <kbd>⌘K</kbd>
      </button>
      <span class="who" title={me.grants.map((g) => `${roleWord(g.role)} for ${g.scope}`).join('\n')}>
        {me.name}<span class="who-role">{me.grants.map((g) => roleWord(g.role)).join(', ')}</span>
      </span>
      <button class="btn ghost" onClick={signOut}>Sign out</button>
    </header>
    <nav id="nav" class="nav" aria-label="Pages">
      {PAGES.filter((p) => !p.show || p.show(me)).map((p) => <a key={p.id} href={`#/${p.id}`} aria-current={p.id === (page.id === 'specs' ? 'workflows' : page.id) ? 'page' : undefined}
        title={`g then ${p.key}`}>
        {p.label}{p.id === 'approvals' && waiting > 0 && <span class="count" aria-label={`${waiting} waiting for you`}>{waiting}</span>}
      </a>)}
    </nav>
    <main id="main" tabIndex={-1}>
      <Component me={me} route={route} />
    </main>
    {palette && <Palette me={me} onClose={() => setPalette(false)} />}
  </div>;
}

let goNext = false;

export function roleWord(role: string) {
  return ({ VIEWER: 'viewer', APPROVER: 'approver', OPERATOR: 'operator', POLICY_ADMIN: 'policy admin', ADMIN: 'admin' } as Record<string, string>)[role] || role;
}

type Hit = { kind: string; label: string; link: string };

/** Go to any page, agent, workflow, instance or person, or run a common action. */
function Palette({ me, onClose }: { me: Me; onClose: () => void }) {
  const [q, setQ] = useState('');
  const [hits, setHits] = useState<Hit[]>([]);
  const [i, setI] = useState(0);
  const input = useRef<HTMLInputElement>(null);
  const pages: Hit[] = useMemo(() => PAGES.filter((p) => !p.show || p.show(me))
    .map((p) => ({ kind: 'page', label: p.label, link: `#/${p.id}` })), [me]);
  useEffect(() => { input.current?.focus(); }, []);
  useEffect(() => {
    const needle = q.trim().toLowerCase();
    const local = pages.filter((p) => !needle || p.label.toLowerCase().includes(needle));
    if (!needle) { setHits(local); setI(0); return; }
    const t = setTimeout(() => api<Hit[]>(`search?q=${encodeURIComponent(needle)}`)
      .then((r) => { setHits([...local, ...r]); setI(0); }).catch(() => setHits(local)), 150);
    return () => clearTimeout(t);
  }, [q]);
  const open = (h?: Hit) => { if (!h) return; onClose(); location.hash = h.link; };
  return <div class="palette-back" onClick={onClose}>
    <div class="palette" role="dialog" aria-modal="true" aria-label="Go to" onClick={(e) => e.stopPropagation()}>
      <input ref={input} value={q} placeholder="Page, agent, workflow, instance, subject or person" role="combobox"
        aria-expanded="true" aria-controls="palette-list" aria-activedescendant={hits[i] ? `hit-${i}` : undefined}
        onInput={(e) => setQ((e.target as HTMLInputElement).value)}
        onKeyDown={(e) => {
          if (e.key === 'Escape') onClose();
          else if (e.key === 'ArrowDown') { e.preventDefault(); setI((x) => Math.min(hits.length - 1, x + 1)); }
          else if (e.key === 'ArrowUp') { e.preventDefault(); setI((x) => Math.max(0, x - 1)); }
          else if (e.key === 'Enter') open(hits[i]);
        }} />
      <ul id="palette-list" role="listbox">
        {hits.map((h, n) => <li key={h.link + n} id={`hit-${n}`} role="option" aria-selected={n === i}
          onMouseEnter={() => setI(n)} onClick={() => open(h)}>
          <span class="hit-kind">{h.kind}</span>{h.label}
        </li>)}
        {q && !hits.length && <li class="none">Nothing matches “{q}”.</li>}
      </ul>
    </div>
  </div>;
}

export function PageHead({ title, children }: { title: string; children?: ComponentChildren }) {
  return <div class="page-head"><h1>{title}</h1>{children && <div class="page-actions">{children}</div>}</div>;
}
