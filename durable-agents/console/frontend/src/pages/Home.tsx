// What needs you: only items someone has to act on, each a click away from acting. Nothing else.
import { link } from '../router';
import { PageHead, PageProps } from '../Shell';
import { ago, Empty, Problem, State, timeLeft, useData, useTick } from '../ui';
import { inboxOf } from '../inbox';
import { diffWords } from './Policies';

type Item = { id: string; title: string; role?: string; assignee?: string; createdAt: string; deadline?: string; amount?: string; summary?: string; tool?: string; agentType?: string };
type Inst = { id: string; workflowId: string; status: string; step?: string; failure?: string; lastAt?: string; finishedAt?: string };
type HomeData = {
  approvals: { count: number; oldest: Item[] };
  failed: Inst[]; stuck: Inst[];
  budgets: { agentType: string; percent: number; spend: string; spendLimit?: string; tokens: number; tokenLimit?: number }[];
  paused: { agentType: string; by?: string; reason?: string }[];
  people: { id: string; name?: string; presence: string; open: number }[];
  robots: { id: string; type: string; problem: string; since?: string }[];
  reviews: { id: string; summary: string; by: string; at: string }[];
  nothing: boolean; readModelLoaded: boolean;
};

const plural = (n: number, one: string, many = one + 's') => `${n} ${n === 1 ? one : many}`;

export function Home(_: PageProps) {
  useTick();
  const { data, error } = useData<HomeData>('home', ['approvals', 'workflows', 'agents', 'policy', 'participants']);
  return <section class="page home">
    <PageHead title="What needs you" />
    <Problem error={error} />
    {!data && !error && <p class="loading">Reading what is waiting</p>}
    {data?.nothing && <Empty>Nothing needs you right now. New approvals and problems appear here as they happen.</Empty>}
    {data && !data.nothing && <div class="attention">
      {data.approvals.count > 0 && <Block title={`${plural(data.approvals.count, 'approval')} waiting for you`} more={['Open the inbox', '#/approvals']}>
        <ul class="rows">{data.approvals.oldest.map((a) => {
          const left = timeLeft(a.deadline);
          return <li key={a.id}><a href={link('approvals', a.id)}>{a.tool ? a.tool : a.title}</a>
            {a.amount && <span class="amount">{a.amount}</span>}
            {a.agentType && <span class="meta">asked by {a.agentType}</span>}
            <span class="meta">{inboxOf(a)}, waiting {ago(a.createdAt).replace(' ago', '')}</span>
            {left && <span class={`meta${left.urgent ? ' urgent' : ''}`}>{left.text} before it escalates</span>}
          </li>;
        })}</ul>
      </Block>}
      {data.reviews.length > 0 && <Block title={`${plural(data.reviews.length, 'policy change')} waiting for a second review`} more={['Review', '#/policies/reviews']}>
        <ul class="rows">{data.reviews.map((r) => <li key={r.id}><a href={`#/policies/reviews/${r.id}`}>{r.summary.split('; ').map(diffWords).join('; ')}</a>
          <span class="meta">proposed by {r.by}, {ago(r.at)}</span></li>)}</ul>
      </Block>}
      {data.failed.length > 0 && <Block title={`${plural(data.failed.length, 'workflow instance')} failed in the last 24 hours`}>
        <ul class="rows">{data.failed.map((i) => <li key={i.id}><a href={link('workflows', i.id)}>{i.id}</a>
          <span class="meta">{i.workflowId}</span><span class="meta">{i.failure}</span><span class="meta">{ago(i.finishedAt)}</span></li>)}</ul>
      </Block>}
      {data.stuck.length > 0 && <Block title={`${plural(data.stuck.length, 'instance')} with no progress for 30 minutes`}>
        <ul class="rows">{data.stuck.map((i) => <li key={i.id}><a href={link('workflows', i.id)}>{i.id}</a>
          <span class="meta">{i.workflowId}</span>{i.step && <span class="meta">at {i.step}</span>}<span class="meta">last moved {ago(i.lastAt)}</span></li>)}</ul>
      </Block>}
      {data.budgets.length > 0 && <Block title={`${plural(data.budgets.length, 'agent')} near or over the daily budget`}>
        <ul class="rows">{data.budgets.map((b) => <li key={b.agentType}><a href={link('agents', b.agentType)}>{b.agentType}</a>
          <Meter percent={b.percent} />
          <span class="meta">{b.spendLimit ? `${b.spend} of ${b.spendLimit} spent today` : `${b.tokens} of ${b.tokenLimit} tokens today`}</span></li>)}</ul>
      </Block>}
      {data.paused.length > 0 && <Block title={`${plural(data.paused.length, 'agent is', 'agents are')} paused`}>
        <ul class="rows">{data.paused.map((p) => <li key={p.agentType}><a href={link('agents', p.agentType)}>{p.agentType}</a>
          <State value="paused" />{p.by && <span class="meta">by {p.by}</span>}{p.reason && <span class="meta">“{p.reason}”</span>}</li>)}</ul>
      </Block>}
      {data.people.length > 0 && <Block title={`${plural(data.people.length, 'person', 'people')} away with open tasks`}>
        <ul class="rows">{data.people.map((p) => <li key={p.id}><a href={link('participants', p.id)}>{p.name || p.id}</a>
          <State value={p.presence} /><span class="meta">{plural(p.open, 'open task')}</span></li>)}</ul>
      </Block>}
      {data.robots.length > 0 && <Block title={`${plural(data.robots.length, 'robot')} faulted or offline`}>
        <ul class="rows">{data.robots.map((r) => <li key={r.id}><a href={link('participants', 'robot:' + r.id)}>{r.id}</a>
          <State value={r.problem} /><span class="meta">{r.type}</span>{r.since && <span class="meta">since {ago(r.since)}</span>}</li>)}</ul>
      </Block>}
    </div>}
    {data && !data.readModelLoaded && <p class="hint">Still reading older workflow instances from the journal; the lists fill in as it goes.</p>}
  </section>;
}

function Block({ title, more, children }: { title: string; more?: [string, string]; children: preact.ComponentChildren }) {
  return <section class="block">
    <div class="block-head"><h2>{title}</h2>{more && <a class="more" href={more[1]}>{more[0]}</a>}</div>
    {children}
  </section>;
}

export function Meter({ percent }: { percent: number }) {
  const tone = percent >= 100 ? 'bad' : percent >= 80 ? 'warn' : 'ok';
  return <span class={`meter ${tone}`} role="img" aria-label={`${percent}% used`}>
    <span style={{ width: `${Math.min(100, percent)}%` }} /><b>{percent}%</b>
  </span>;
}
