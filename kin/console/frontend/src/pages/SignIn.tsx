import { useEffect, useState } from 'preact/hooks';
import { api } from '../api';
import { Problem } from '../ui';

type Info = { kind: 'PASSWORD' | 'REDIRECT' | 'TRUSTED'; label: string; title: string; devUsers?: string[] };

export function SignIn({ onSignedIn }: { onSignedIn: () => void }) {
  const [info, setInfo] = useState<Info | null>(null);
  const [user, setUser] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => { api<Info>('auth/info').then((i) => { setInfo(i); document.title = i.title; }).catch((e) => setError(e.message)); }, []);
  const submit = async (e: Event) => {
    e.preventDefault();
    setBusy(true);
    try { await api('auth/login', { user, password }); onSignedIn(); }
    catch (err: any) { setError(err.message); }
    finally { setBusy(false); }
  };
  return <main class="signin">
    <div class="signin-box">
      <h1>{info?.title || 'Console'}</h1>
      <p class="lede">Approvals, controls and the audit log for the agents and workflows you run.</p>
      <Problem error={error} />
      {info?.kind === 'PASSWORD' && <form onSubmit={submit}>
        <label class="fld">Name<input value={user} autoComplete="username" autoFocus onInput={(e) => setUser((e.target as HTMLInputElement).value)} /></label>
        <label class="fld">Password<input type="password" value={password} autoComplete="current-password" onInput={(e) => setPassword((e.target as HTMLInputElement).value)} /></label>
        <button class="btn primary wide" disabled={busy || !user || !password}>{busy ? 'Signing in' : 'Sign in'}</button>
        {info.devUsers && <p class="hint">Development users: {info.devUsers.join(', ')}. Do not use built-in users in production.</p>}
      </form>}
      {info?.kind === 'REDIRECT' && <a class="btn primary wide" href="api/v1/auth/start">{info.label}</a>}
      {info?.kind === 'TRUSTED' && <p>Your sign-in comes from the proxy in front of the console, and it did not name you. Ask whoever runs it to give you a console role.</p>}
    </div>
  </main>;
}
