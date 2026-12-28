import { useEffect, useState } from 'react';
import { useCan, useWorkspace } from '../App';
import { Icon } from '../components/icons';
import { GeoRows, IpAddress } from '../components/ip';
import {
  Badge,
  Card,
  Drawer,
  ErrorAlert,
  Field,
  Loading,
  Modal,
  PageHeader,
  Pager,
  Select,
  Tabs,
  TextInput,
  useAsync,
  useConfirm,
  usePaged,
  useToast,
} from '../components/ui';
import { DataTable, NoExporter } from '../components/widgets';
import { canWrite } from '../lib/bootstrap';
import { fmtDate, fmtInt, fmtRelative } from '../lib/format';
import { itemsOf, NoExporterError, Q, runQuery } from '../lib/analytics';
import { hasPermission } from '../lib/platform';
import { Security, workspaceSecurity } from '../lib/security';

/**
 * The console during an incident, rather than the report afterwards.
 *
 * This workspace's traffic first, from the analytics. Then live state — what the fabric is holding
 * *right now* — which is about callers, not routes: a ban is issued against a caller and enforced on
 * every route. So the workspace is shown the callers seen on its own routes and its routes' part of
 * what they did, acts on what it saw, and lifts what it banned; the whole of the live state, with the
 * allowlist, is the install's.
 */

function BanDrawer({ entry, onClose, onAction, canAct, install }) {
  if (!entry) return null;
  return (
    <Drawer open title="Ban" onClose={onClose}>
      <dl className="kv">
        <dt>Caller</dt>
        <dd>
          <IpAddress value={entry.key} />
        </dd>
        <GeoRows value={entry.key} />
        <dt>Reason</dt>
        <dd>{entry.reason || '—'}</dd>
        <dt>Score</dt>
        <dd>{entry.score ?? '—'}</dd>
        <dt>Issued</dt>
        <dd>{fmtDate(entry.issued_at)} by {entry.issued_by || 'the fabric'}</dd>
        <dt>Until</dt>
        <dd>{entry.until ? `${fmtDate(entry.until)} (${fmtRelative(entry.until)})` : 'permanent'}</dd>
        <dt>Signals</dt>
        <dd>{(entry.tags || []).join(', ') || '—'}</dd>
      </dl>
      {(entry.timeline || []).length > 0 && (
        <>
          <h3 style={{ margin: '22px 0 8px', fontSize: 15 }}>Evidence</h3>
          <table className="table">
            <tbody>
              {entry.timeline.map((t, i) => (
                <tr key={i}>
                  <td className="faint small" style={{ whiteSpace: 'nowrap' }}>{fmtDate(t.at)}</td>
                  <td>{t.reason || t.action || t.category || '—'}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
      {(entry.timeline_elsewhere || 0) > 0 && (
        <p className="faint small">And {entry.timeline_elsewhere} event{entry.timeline_elsewhere === 1 ? '' : 's'} on routes of other workspaces.</p>
      )}
      {canAct && (
        <div className="row" style={{ gap: 8, marginTop: 22 }}>
          <button className="btn" onClick={() => onAction('extend', entry)}>
            Extend by an hour
          </button>
          <button className="btn danger" onClick={() => onAction('unban', entry)}>
            Lift the ban
          </button>
          {install && (
            <button className="btn" onClick={() => onAction('allow', entry)}>
              Allowlist
            </button>
          )}
        </div>
      )}
    </Drawer>
  );
}

/**
 * Banning an address by hand.
 *
 * The one action there was no way to start from the studio: everything else here reacts to a ban the
 * fabric already issued. A manual ban is issued against an identity — an IP by default — for a
 * duration, and enforced on every route of the install.
 */
function BanModal({ open, onClose, onBanned, sec }) {
  const toast = useToast();
  const [kind, setKind] = useState('ip');
  const [value, setValue] = useState('');
  const [hours, setHours] = useState(1);
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (!open) {
      setKind('ip');
      setValue('');
      setHours(1);
      setReason('');
    }
  }, [open]);

  const ban = () => {
    setBusy(true);
    sec.ban({
      ref: `${kind}:${value.trim()}`,
      duration_seconds: Math.max(1, Math.round(Number(hours) * 3600)),
      reason: reason.trim() || 'banned from Threat Studio',
    })
      .then((r) => {
        if (r && r.done === false) throw new Error(r.error || 'could not ban');
        toast.success('Ban issued');
        onBanned();
        onClose();
      })
      .catch(toast.error)
      .finally(() => setBusy(false));
  };

  return (
    <Modal
      open={open}
      title="Ban an address"
      onClose={onClose}
      footer={
        <>
          <button className="btn" onClick={onClose} disabled={busy}>
            Cancel
          </button>
          <button className="btn danger" onClick={ban} disabled={busy || !value.trim()}>
            {busy ? 'Banning…' : 'Ban'}
          </button>
        </>
      }
    >
      <Field label="Against">
        <div className="row" style={{ gap: 8 }}>
          <Select
            value={kind}
            onChange={setKind}
            options={[
              { value: 'ip', label: 'IP address' },
              { value: 'apikey', label: 'Api key' },
              { value: 'user', label: 'User' },
              { value: 'fingerprint', label: 'Fingerprint' },
            ]}
          />
          <TextInput value={value} onChange={setValue} placeholder={kind === 'ip' ? '203.0.113.10' : 'identifier'} className="grow" autoFocus />
        </div>
      </Field>
      <Field label="For (hours)" hint="How long the ban holds. It is enforced on every route.">
        <TextInput value={String(hours)} onChange={(v) => setHours(v)} type="number" />
      </Field>
      <Field label="Reason" hint="Kept on the ban, for whoever reviews it later.">
        <TextInput value={reason} onChange={setReason} placeholder="manual ban — abuse from this address" />
      </Field>
    </Modal>
  );
}

/** Whether a row of the live state is about what was searched for: its caller, or what it says. */
function matches(needle, ...values) {
  return !needle || values.some((v) => (Array.isArray(v) ? v.join(' ') : String(v || '')).toLowerCase().includes(needle));
}

/** `workspaceId` narrows the live state to what a workspace saw; without one it is the install's, whole. */
function LiveState({ workspaceId, canAct }) {
  const toast = useToast();
  const confirm = useConfirm();
  const install = !workspaceId;
  // who the fabric leaves alone holds on every route: the api reads it to a super admin only
  const showAllowlist = install && canWrite();
  const sec = install ? Security : workspaceSecurity(workspaceId);
  const [open, setOpen] = useState(null);
  const [banning, setBanning] = useState(false);
  const [search, setSearch] = useState('');
  const bans = useAsync(() => sec.bans(), [workspaceId]);
  const incidents = useAsync(() => sec.incidents(), [workspaceId]);
  const allowlist = useAsync(() => (showAllowlist ? Security.allowlist() : Promise.resolve({ entries: [] })), [workspaceId]);
  const status = useAsync(() => (install ? Security.status() : Promise.resolve(null)), [workspaceId]);

  // one search for the three lists: during an incident the question is about one caller, everywhere
  const needle = search.trim().toLowerCase();
  const banRows = ((bans.data && bans.data.bans) || []).filter((b) => matches(needle, b.key, b.reason, b.tags));
  const incidentRows = ((incidents.data && incidents.data.incidents) || []).filter((i) => matches(needle, i.key, i.state));
  const allowRows = ((allowlist.data && allowlist.data.entries) || []).filter((e) => matches(needle, e.key, e.reason));
  const bansPaged = usePaged(banRows, 20, needle);
  const incidentsPaged = usePaged(incidentRows, 10, needle);
  const allowPaged = usePaged(allowRows, 10, needle);
  const nothingFor = (what) => (needle ? `No ${what} matches “${search.trim()}”` : null);

  const reload = () => {
    bans.reload();
    incidents.reload();
    allowlist.reload();
  };

  const action = async (kind, entry) => {
    // the backend identifies a caller by the "kind:value" string, which is exactly the row's key
    const ref = entry.key;
    if (kind === 'unban') {
      const ok = await confirm({ title: 'Lift this ban?', message: `${entry.key} will be let through again.`, danger: true, confirmLabel: 'Lift' });
      if (!ok) return;
      await sec.unban({ ref }).then(() => toast.success('Ban lifted')).catch(toast.error);
    }
    if (kind === 'extend') {
      await sec.extend({ ref, duration_seconds: 3600 }).then(() => toast.success('Ban extended')).catch(toast.error);
    }
    if (kind === 'allow') {
      const ok = await confirm({
        title: 'Allowlist this caller?',
        message: `${entry.key} will be left alone by every detector, on every route.`,
        confirmLabel: 'Allowlist',
      });
      if (!ok) return;
      await Security.allow({ ref, reason: 'allowlisted from Threat Studio' }).then(() => toast.success('Allowlisted')).catch(toast.error);
    }
    setOpen(null);
    reload();
  };

  const shared = status.data && status.data.shared_state;

  return (
    <>
      {shared && shared.warning && (
        <div className="alert" style={{ margin: '16px 0' }}>
          {shared.warning}
        </div>
      )}

      <div className="row" style={{ marginTop: 16 }}>
        <TextInput value={search} onChange={setSearch} placeholder="Search a caller, a reason or a signal" className="search sm" style={{ maxWidth: 320 }} />
      </div>

      <Card
        className="flush"
        style={{ marginTop: 16, marginBottom: 18 }}
        title="What the fabric is holding now"
        description={
          install
            ? 'Bans are issued against a caller and enforced on every route of the install.'
            : 'The bans this workspace issued, and the ones whose evidence is on its routes. A ban is enforced on every route of the install.'
        }
        actions={
          canAct && (
            <button className="btn sm danger" onClick={() => setBanning(true)}>
              <Icon name="ban" />
              {install ? 'Ban an address' : 'Ban a caller seen here'}
            </button>
          )
        }
      >
        <Pager paged={bansPaged} position="top" />
        {bans.loading ? (
          <div style={{ padding: 20 }}><Loading /></div>
        ) : bans.error ? (
          <div style={{ padding: 20 }}><ErrorAlert error={bans.error} /></div>
        ) : banRows.length === 0 ? (
          <div className="chart-empty" style={{ height: 120 }}>{nothingFor('ban') || 'Nobody is banned right now'}</div>
        ) : (
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Caller</th>
                  <th>Reason</th>
                  <th style={{ textAlign: 'right' }}>Score</th>
                  <th>Until</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {bansPaged.shown.map((b) => (
                  <tr key={b.key} style={{ cursor: 'pointer' }} onClick={() => setOpen(b)}>
                    <td>
                      <IpAddress value={b.key} />
                    </td>
                    <td className="truncate">{b.reason || '—'}</td>
                    <td style={{ textAlign: 'right' }}>{b.score ?? '—'}</td>
                    <td className="faint small">{b.until ? fmtRelative(b.until) : 'permanent'}</td>
                    <td style={{ textAlign: 'right' }}>
                      <Badge kind="negative">{(b.tags || []).length} signal{(b.tags || []).length === 1 ? '' : 's'}</Badge>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <Pager paged={bansPaged} position="bottom" />
      </Card>

      <div className="grid c2">
        <Card
          className="flush"
          title="Incidents"
          description={
            install
              ? 'What the fabric is still watching, merged across every node.'
              : 'The callers seen on this workspace’s routes, and where this workspace is with each one.'
          }
        >
          <Pager paged={incidentsPaged} position="top" />
          {incidents.loading ? (
            <div style={{ padding: 20 }}><Loading /></div>
          ) : incidents.error ? (
            <div style={{ padding: 20 }}><ErrorAlert error={incidents.error} /></div>
          ) : incidentRows.length === 0 ? (
            <div className="chart-empty" style={{ height: 120 }}>{nothingFor('incident') || 'No open incident'}</div>
          ) : (
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>Caller</th>
                    <th>State</th>
                    <th style={{ textAlign: 'right' }}>Evidence</th>
                    <th>Last seen</th>
                  </tr>
                </thead>
                <tbody>
                  {incidentsPaged.shown.map((i) => (
                    <tr key={i.key}>
                      <td>
                        <IpAddress value={i.key} />
                      </td>
                      <td>
                        <Select
                          value={i.state || 'open'}
                          disabled={!canAct}
                          onChange={(v) =>
                            sec.incidentState({ key: i.key, state: v })
                              .then(() => {
                                toast.success('Incident moved');
                                incidents.reload();
                              })
                              .catch(toast.error)
                          }
                          options={[
                            { value: 'open', label: 'Open' },
                            { value: 'acknowledged', label: 'Acknowledged' },
                            { value: 'resolved', label: 'Resolved' },
                          ]}
                        />
                      </td>
                      <td style={{ textAlign: 'right' }}>
                        {fmtInt(i.count)}
                        {i.banned && (
                          <Badge kind="negative" title="This caller is currently held">
                            held
                          </Badge>
                        )}
                      </td>
                      <td className="faint small">{fmtRelative(i.last_seen)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          <Pager paged={incidentsPaged} position="bottom" />
        </Card>

        {showAllowlist && (
        <Card className="flush" title="Allowlist" description="What the fabric has been told to leave alone, on every route.">
          <Pager paged={allowPaged} position="top" />
          {allowlist.loading ? (
            <div style={{ padding: 20 }}><Loading /></div>
          ) : allowRows.length === 0 ? (
            <div className="chart-empty" style={{ height: 120 }}>{nothingFor('allowlisted caller') || 'Nothing allowlisted'}</div>
          ) : (
            <div className="table-wrap">
              <table className="table">
                <thead>
                  <tr>
                    <th>Caller</th>
                    <th>Reason</th>
                    <th>Until</th>
                    <th />
                  </tr>
                </thead>
                <tbody>
                  {allowPaged.shown.map((e) => (
                    <tr key={e.key}>
                      <td>
                        <IpAddress value={e.key} />
                      </td>
                      <td className="truncate">{e.reason || '—'}</td>
                      <td className="faint small">{e.permanent ? 'permanent' : fmtRelative(e.until)}</td>
                      <td style={{ textAlign: 'right' }}>
                        <button
                          className="copy-btn"
                          title="Remove from the allowlist"
                          onClick={() =>
                            Security.disallow({ ref: e.key })
                              .then(() => {
                                toast.success('Removed');
                                allowlist.reload();
                              })
                              .catch(toast.error)
                          }
                        >
                          <Icon name="trash" />
                        </button>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          <Pager paged={allowPaged} position="bottom" />
        </Card>
        )}
      </div>

      <BanDrawer entry={open} onClose={() => setOpen(null)} onAction={action} canAct={canAct} install={install} />
      <BanModal open={banning} onClose={() => setBanning(false)} onBanned={reload} sec={sec} />
    </>
  );
}

function WorkspaceIncidents({ workspaceId }) {
  const [search, setSearch] = useState('');
  const state = useAsync(() => runQuery(Q.topIncidents, { period: '7d', workspace: workspaceId, params: { top_n: 200 } }), [workspaceId]);
  const needle = search.trim().toLowerCase();
  const rows = (state.data && !state.error ? itemsOf(state.data) : []).filter((row) => !needle || String(row.source || '').toLowerCase().includes(needle));
  const paged = usePaged(rows, 20, needle);
  if (state.error instanceof NoExporterError) return <Card style={{ marginTop: 16 }}><NoExporter /></Card>;
  if (state.loading) return <Card style={{ marginTop: 16 }}><Loading /></Card>;
  if (state.error) return <ErrorAlert error={state.error} />;
  return (
    <>
      <div className="row" style={{ marginTop: 16 }}>
        <TextInput value={search} onChange={setSearch} placeholder="Search a caller" className="search sm" style={{ maxWidth: 280 }} />
      </div>
      <Card
        className="flush"
        style={{ marginTop: 12 }}
        title="Incidents in this workspace's traffic"
        description="Correlated over the past week, on the routes this workspace governs, the 200 heaviest."
      >
        <Pager paged={paged} position="top" />
        <DataTable
          res={paged.shown}
          columns={[
            { key: 'source', label: 'Caller', render: (row) => <IpAddress value={row.source} /> },
            { key: 'events', label: 'Evidence', align: 'right', format: fmtInt },
            { key: 'decisions', label: 'Decisions', align: 'right', format: fmtInt },
            { key: 'enforced', label: 'Enforced', align: 'right', format: fmtInt },
            { key: 'max_score', label: 'Max score', align: 'right', format: fmtInt },
          ]}
          empty={needle ? `No incident matches “${search.trim()}”` : 'No incident on these routes in the past week'}
        />
        <Pager paged={paged} position="bottom" />
      </Card>
    </>
  );
}

export function IncidentsPage() {
  const { workspace } = useWorkspace();
  const can = useCan();
  const [tab, setTab] = useState('workspace');
  const TABS = [
    { value: 'workspace', label: 'This workspace' },
    { value: 'live', label: 'Live state' },
    ...(hasPermission('admin:read') ? [{ value: 'install', label: 'Live state (install-wide)' }] : []),
  ];

  return (
    <div className="content wide">
      <PageHeader
        title="Bans & incidents"
        description="Who is being stopped, on what evidence, and what to do about them."
      />
      <Tabs tabs={TABS} value={tab} onChange={setTab} />
      {tab === 'workspace' && <WorkspaceIncidents workspaceId={workspace.id} />}
      {tab === 'live' && <LiveState workspaceId={workspace.id} canAct={can('incidents:respond')} />}
      {tab === 'install' && <LiveState canAct={hasPermission('admin')} />}
    </div>
  );
}
