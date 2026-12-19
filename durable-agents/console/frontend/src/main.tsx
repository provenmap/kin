import '@fontsource/atkinson-hyperlegible/400.css';
import '@fontsource/atkinson-hyperlegible/700.css';
import './styles.css';
import { render } from 'preact';
import { useEffect, useState } from 'preact/hooks';
import { api, closeStream, Me, setCsrf } from './api';
import { useRoute } from './router';
import { Dialog, Notices } from './ui';
import { SignIn } from './pages/SignIn';
import { Shell } from './Shell';

function App() {
  const [me, setMe] = useState<Me | null | undefined>(undefined);
  const route = useRoute();
  const load = () => api<Me>('me').then((m) => { setCsrf(m.csrf); setMe(m); document.title = m.title; })
    .catch(() => setMe(null));
  useEffect(() => { load(); }, []);
  useEffect(() => {
    const out = () => { closeStream(); setMe(null); };
    window.addEventListener('signed-out', out);
    return () => window.removeEventListener('signed-out', out);
  }, []);
  if (me === undefined) return <p class="boot">Loading the console</p>;
  return <>
    {me === null ? <SignIn onSignedIn={load} /> : <Shell me={me} route={route} onSignOut={() => { closeStream(); setMe(null); }} />}
    <Dialog />
    <Notices />
  </>;
}

render(<App />, document.getElementById('app')!);
