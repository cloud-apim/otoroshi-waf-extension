import { useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Icon } from '../components/icons';
import { IpAddress } from '../components/ip';
import {
  Badge,
  Card,
  Drawer,
  Empty,
  ErrorAlert,
  Loading,
  PageHeader,
  Pager,
  Segmented,
  useAsync,
  useConfirm,
  usePaged,
  useToast,
} from '../components/ui';
import { fmtDate, fmtInt, fmtPercent, fmtRelative } from '../lib/format';
import { Link } from '../lib/router';
import { workspacePatterns } from '../lib/security';

/**
 * Attacks told by what their requests have in common, and the temporary rules against them (BEH-7,
 * BEH-8).
 *
 * An attack spread over a thousand addresses has no caller to ban, so it is not an incident: it is a
 * pattern of one route. Each one says what it is made of, why it was flagged, what a rule on it would
 * have done to the past week, and waits for someone, unless the workspace lets the guard act alone.
 */

const STATES = {
  observed: { label: 'Observed', kind: '' },
  proposed: { label: 'Waiting for you', kind: 'warning' },
  active: { label: 'Rule in force', kind: 'negative' },
  expired: { label: 'Expired', kind: '' },
  stopped: { label: 'Stopped', kind: '' },
  dismissed: { label: 'Not an attack', kind: '' },
};

const ATTRIBUTES = [
  ['tls', 'TLS fingerprint'],
  ['network', 'Network'],
  ['user_agent', 'User-Agent'],
  ['method', 'Method'],
  ['path', 'Path'],
];

const KINDS = {
  credential_stuffing: 'credential stuffing',
  vulnerability_scan: 'vulnerability scan',
  enumeration: 'enumeration',
  scraping: 'scraping',
  flood: 'flood',
  legitimate: 'legitimate traffic',
  other: 'something else',
};

const isOpen = (p) => p.state === 'proposed' || p.state === 'active' || p.state === 'observed';

function StateBadge({ state }) {
  const s = STATES[state] || { label: state, kind: '' };
  return <Badge kind={s.kind}>{s.label}</Badge>;
}

function PatternValues({ pattern, networkName }) {
  return (
    <dl className="kv">
      {ATTRIBUTES.filter(([key]) => pattern[key]).map(([key, label]) => (
        <div key={key} style={{ display: 'contents' }}>
          <dt>{label}</dt>
          <dd>
            <code>{pattern[key]}</code>
            {key === 'network' && networkName && <span className="muted"> {networkName}</span>}
          </dd>
        </div>
      ))}
    </dl>
  );
}

function Section({ title, children }) {
  return (
    <>
      <h3 style={{ margin: '22px 0 8px', fontSize: 15 }}>{title}</h3>
      {children}
    </>
  );
}

function Rule({ p }) {
  const rule = p.rule;
  if (!rule) return <p className="muted">None: {p.no_rule || 'no rule passed the replay'}.</p>;
  return (
    <>
      {rule.label !== p.label && <PatternValues pattern={rule.pattern} networkName={p.network_name} />}
      <dl className="kv">
        <dt>Covers</dt>
        <dd>{fmtPercent(rule.coverage, 0)} of the attack</dd>
        <dt>Would have touched</dt>
        <dd>
          {rule.touched_requests + rule.uncertain_requests === 0
            ? 'none'
            : `at most ${fmtInt(rule.touched_requests + rule.uncertain_requests)}`}{' '}
          of the {fmtInt(rule.replayed_requests)} past requests of the route
        </dd>
        {p.until && (
          <>
            <dt>{p.state === 'active' ? 'Until' : 'Ended'}</dt>
            <dd>
              {fmtDate(p.until)} ({fmtRelative(p.until)})
            </dd>
            <dt>Requests matched</dt>
            <dd>{fmtInt(p.hits)}</dd>
          </>
        )}
      </dl>
    </>
  );
}

function Advice({ advice, onAsk, canAsk, busy }) {
  return (
    <>
      {!advice && <p className="muted">Nobody was asked yet.</p>}
      {advice && advice.error && <p className="muted">{advice.advisor_name} could not answer: {advice.error}</p>}
      {advice && !advice.error && (
        <>
          <p>
            <b>{advice.advisor_name}</b> puts it at {fmtPercent(advice.probability || 0, 0)} to be an attack
            {advice.kind ? `, most likely ${KINDS[advice.kind] || advice.kind}` : ''}.
          </p>
          {advice.explanation && <p className="muted">{advice.explanation}</p>}
        </>
      )}
      {canAsk && (
        <div className="row" style={{ marginTop: 10 }}>
          <button className="btn sm" onClick={onAsk} disabled={busy}>
            <Icon name="sparkles" />
            {busy ? 'Asking…' : advice ? 'Ask again' : 'Ask the advisor'}
          </button>
        </div>
      )}
    </>
  );
}

function PatternDrawer({ p, onClose, onDecide, onAsk, canAct, busy }) {
  if (!p) return null;
  const s = p.stats || {};
  return (
    <Drawer
      open
      title="Attack pattern"
      onClose={onClose}
      footer={
        canAct && (
          <div className="row" style={{ gap: 8, flexWrap: 'wrap' }}>
            {p.rule && p.state !== 'active' && (
              <button className="btn danger" disabled={busy} onClick={() => onDecide('approve', p)}>
                Put the rule in force
              </button>
            )}
            {p.state === 'active' && (
              <>
                <button className="btn" disabled={busy} onClick={() => onDecide('stop', p)}>
                  Stop the rule
                </button>
                <button className="btn" disabled={busy} onClick={() => onDecide('extend', p)}>
                  Extend it
                </button>
              </>
            )}
            {p.state !== 'dismissed' && (
              <button className="btn" disabled={busy} onClick={() => onDecide('dismiss', p)}>
                Not an attack
              </button>
            )}
          </div>
        )
      }
    >
      <div className="row" style={{ gap: 8 }}>
        <StateBadge state={p.state} />
        <Badge kind={p.score >= 80 ? 'negative' : 'warning'}>score {p.score}</Badge>
        <span className="muted">on {p.route_name}</span>
      </div>
      {p.note && <p className="muted" style={{ marginTop: 8 }}>{p.state === 'proposed' ? `Left to you: ${p.note}.` : p.note}</p>}

      <Section title="What these requests have in common">
        <PatternValues pattern={p.pattern} networkName={p.network_name} />
      </Section>

      <Section title="Why it was flagged">
        <table className="table">
          <tbody>
            {(p.reasons || []).map((r) => (
              <tr key={r.name}>
                <td>{r.detail}</td>
                <td style={{ textAlign: 'right', whiteSpace: 'nowrap' }}>
                  {r.points > 0 ? '+' : ''}
                  {r.points}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </Section>

      <Section title="The rule">
        <Rule p={p} />
      </Section>

      <Section title="The advisor">
        <Advice advice={p.advice} onAsk={() => onAsk(p)} canAsk={canAct && !!(p.settings || {}).advisor} busy={busy} />
        {!(p.settings || {}).advisor && !p.advice && (
          <p className="faint small">Choose a decision model or an LLM in Protection to have its opinion here.</p>
        )}
      </Section>

      <Section title="In numbers">
        <dl className="kv">
          <dt>Requests</dt>
          <dd>
            {fmtInt(s.requests)} in the last window, {fmtInt(s.expected)} at most usually
          </dd>
          <dt>Sources</dt>
          <dd>about {fmtInt(s.sources)}</dd>
          <dt>Answered in 4xx</dt>
          <dd>
            {fmtInt(s.client_errors)} of {fmtInt(s.answered)}
          </dd>
          <dt>Refused</dt>
          <dd>{fmtInt(s.refused)} by the gateway</dd>
          <dt>Seen</dt>
          <dd>
            {fmtDate(p.first_seen)} to {fmtDate(p.last_seen)}
          </dd>
          <dt>{p.state === 'proposed' ? 'Proposed' : p.state === 'observed' ? 'Reported' : 'Decided'}</dt>
          <dd>
            {fmtDate(p.decided_at)} by {p.decided_by}
          </dd>
          {(p.samples || []).length > 0 && (
            <>
              <dt>For example</dt>
              <dd>
                {p.samples.map((ip) => (
                  <div key={ip}>
                    <IpAddress value={ip} />
                  </div>
                ))}
              </dd>
            </>
          )}
        </dl>
      </Section>
    </Drawer>
  );
}

export function PatternsPage() {
  const { workspace } = useWorkspace();
  const toast = useToast();
  const confirm = useConfirm();
  const canAct = useCan()('incidents:respond');
  const api = workspacePatterns(workspace.id);
  const state = useAsync(() => api.list(), [workspace.id]);
  const [view, setView] = useState('open');
  const [openId, setOpenId] = useState(null);
  const [busy, setBusy] = useState(false);

  const armed = !!(workspace.preset || {}).patterns;
  const all = (state.data && state.data.patterns) || [];
  const rows = view === 'open' ? all.filter(isOpen) : all;
  const paged = usePaged(rows, 20, view);
  const current = all.find((p) => p.id === openId) || null;

  const run = (promise, done) => {
    setBusy(true);
    promise
      .then((p) => {
        done(p);
        state.reload();
      })
      .catch(toast.error)
      .finally(() => setBusy(false));
  };

  const decide = async (action, p) => {
    if (action === 'approve') {
      const minutes = Math.round(((p.settings || {}).rule_ttl_seconds || 3600) / 60);
      const ok = await confirm({
        title: 'Put this rule in force?',
        message: `Requests of ${p.route_name} with ${p.rule.label} will add ${(p.settings || {}).rule_weight ?? 80} to their threat score for ${minutes} minutes, and the threat policy decides what that does to them.`,
        confirmLabel: 'Put it in force',
        danger: true,
      });
      if (!ok) return;
    }
    if (action === 'dismiss') {
      const ok = await confirm({
        title: 'Not an attack?',
        message: 'It will not be reported again while it lasts, and it will be learned as usual traffic of this route.',
        confirmLabel: 'Not an attack',
      });
      if (!ok) return;
    }
    const said = { approve: 'The rule is in force', stop: 'The rule is stopped', extend: 'The rule is extended', dismiss: 'Dismissed' };
    run(api.decide(p.id, { action }), () => toast.success(said[action]));
  };

  const ask = (p) =>
    run(api.ask(p.id), (r) => (r.advice && r.advice.error ? toast.error(r.advice.error) : toast.success('The advisor answered')));

  return (
    <div className="content wide">
      <PageHeader
        title="Attack patterns"
        description="Attacks spread over many addresses, told by what their requests have in common, and the temporary rules against them."
      >
        <button className="btn" onClick={state.reload}>
          <Icon name="refresh" />
          Refresh
        </button>
      </PageHeader>

      {!armed && (
        <div className="alert info" style={{ marginBottom: 18 }}>
          The pattern guard is off on this workspace: nothing new is detected. Turn it on in{' '}
          <Link to={`/workspaces/${workspace.id}/protection`}>Protection</Link>. It learns a day of traffic before it says anything.
        </div>
      )}
      {state.data && state.data.status && state.data.status.last_error && (
        <div className="alert error" style={{ marginBottom: 18 }}>The detection could not run: {state.data.status.last_error}</div>
      )}

      <Card
        className="flush"
        title="Detected on these routes"
        actions={
          <Segmented
            options={[
              { value: 'open', label: 'To look at' },
              { value: 'all', label: 'Past week' },
            ]}
            value={view}
            onChange={setView}
          />
        }
      >
        <Pager paged={paged} position="top" />
        {state.loading && !state.data ? (
          <div style={{ padding: 20 }}><Loading /></div>
        ) : state.error ? (
          <div style={{ padding: 20 }}><ErrorAlert error={state.error} /></div>
        ) : rows.length === 0 ? (
          <Empty title={view === 'open' ? 'Nothing to look at' : 'No attack pattern in the past week'}>
            {armed ? 'A surge of requests that look alike, from many addresses, shows up here.' : null}
          </Empty>
        ) : (
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>State</th>
                  <th>In common</th>
                  <th>Route</th>
                  <th style={{ textAlign: 'right' }}>Score</th>
                  <th style={{ textAlign: 'right' }}>Requests</th>
                  <th style={{ textAlign: 'right' }}>Sources</th>
                  <th>Last seen</th>
                </tr>
              </thead>
              <tbody>
                {paged.shown.map((p) => (
                  <tr key={p.id} style={{ cursor: 'pointer' }} onClick={() => setOpenId(p.id)}>
                    <td><StateBadge state={p.state} /></td>
                    <td style={{ maxWidth: 420 }}>
                      <div className="truncate" title={p.label}>{p.label}</div>
                    </td>
                    <td>{p.route_name}</td>
                    <td style={{ textAlign: 'right' }}>{p.score}</td>
                    <td style={{ textAlign: 'right' }}>{fmtInt((p.stats || {}).requests)}</td>
                    <td style={{ textAlign: 'right' }}>{fmtInt((p.stats || {}).sources)}</td>
                    <td className="faint small">{fmtRelative(p.last_seen)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <Pager paged={paged} position="bottom" />
      </Card>

      <PatternDrawer p={current} onClose={() => setOpenId(null)} onDecide={decide} onAsk={ask} canAct={canAct} busy={busy} />
    </div>
  );
}
