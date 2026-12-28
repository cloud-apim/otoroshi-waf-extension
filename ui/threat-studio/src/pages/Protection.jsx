import { useEffect, useState } from 'react';
import { useCan, useStudio, useWorkspace } from '../App';
import { Icon } from '../components/icons';
import {
  Badge,
  Card,
  ErrorAlert,
  Field,
  LinesInput,
  Loading,
  NumberInput,
  PageHeader,
  Segmented,
  Select,
  TextInput,
  Toggle,
  useAsync,
  useConfirm,
  useToast,
} from '../components/ui';
import { Link } from '../lib/router';
import { useEntities } from '../lib/scope';
import {
  CONTRACT_META,
  enforcementOf,
  loadWorkspaceRoutes,
  PRESET_DEFAULTS,
  savePreset,
  SECTIONS,
  SENSITIVE_DETECTORS,
  setRouteContract,
  tierReached,
} from '../lib/workspaces';

/**
 * The contract each route of the workspace names, for a workspace that leaves it to them. Written on
 * the route at once, as its own metadata: it is the route's, not the workspace's, and follows the
 * route if another workspace claims it later.
 */
function RouteContracts({ workspace, contracts, writable }) {
  const toast = useToast();
  const claims = (workspace.claims || []).length;
  // the routes the admin api stores: the ones an api or a service descriptor generates take no contract here
  const routes = useAsync(
    () => loadWorkspaceRoutes(workspace.id).then((r) => ((r && r.routes) || []).filter((route) => route.stored !== false)),
    [workspace.id, claims]
  );
  const [busy, setBusy] = useState(null);

  const link = (route, contractId) => {
    if ((route.contract || '') === (contractId || '')) return;
    setBusy(route.route_id);
    setRouteContract(workspace.id, route.route_id, contractId)
      .then(() => {
        const c = contracts.find((x) => x.id === contractId);
        toast.success(c ? `${route.route_name} is checked against ${c.name}` : `${route.route_name} names no contract any more`);
        routes.reload();
      })
      .catch(toast.error)
      .finally(() => setBusy(null));
  };

  if (!routes.data) return <Loading />;
  if (routes.data.length === 0) return <p className="muted small">This workspace claims no route yet.</p>;
  const options = [{ value: '', label: 'None — not checked' }].concat(contracts.map((c) => ({ value: c.id, label: c.name })));
  return (
    <table className="table" style={{ marginTop: 8 }}>
      <thead>
        <tr>
          <th>Route</th>
          <th>Its contract</th>
        </tr>
      </thead>
      <tbody>
        {routes.data.map((r) => (
          <tr key={r.route_id}>
            <td>{r.route_name}</td>
            <td>
              <Select
                value={r.contract || ''}
                onChange={(v) => link(r, v)}
                options={options}
                disabled={!writable || busy === r.route_id}
              />
            </td>
          </tr>
        ))}
      </tbody>
    </table>
  );
}

// what a rule of the pattern guard adds to the score of a request it matches (CloudApimPatternGuardConfig)
const PATTERN_RULE_WEIGHT = 80;

const PATTERN_MODES = {
  observe: 'Observe: an attack is reported, and no rule is proposed on its own.',
  review: 'Review: an attack comes with a rule, which waits for someone to put it in force.',
  autonomous:
    'Autonomous: a rule goes in force at once when the attack is plain and the rule touches next to nothing of the past week. The others wait for someone.',
};

/** What the threat policy makes of a rule in force, said where the rule is allowed rather than found out during an attack. */
function PatternOutcome({ preset, policies }) {
  const policy = policies.find((p) => p.id === preset.threat_policy);
  if (!preset.response) return <div className="alert warning">The threat response is off: a rule in force changes nothing.</div>;
  if (!policy) return <div className="alert warning">No threat policy is chosen: the built-in one is a dry run, a rule in force refuses nothing.</div>;
  const tier = tierReached(policy.tiers, PATTERN_RULE_WEIGHT);
  const action = tier ? tier.action : 'nothing';
  const refuses = !policy.dry_run && (action === 'deny' || action === 'ban' || action === 'challenge');
  return (
    <div className={`alert ${refuses ? 'info' : 'warning'}`}>
      A rule in force adds {PATTERN_RULE_WEIGHT} to the score. Under {policy.name}, that alone gives <b>{action}</b>
      {policy.dry_run ? ', recorded only: the policy is in dry run' : ''}.
      {!refuses && !policy.dry_run && ` Give it a deny tier at ${PATTERN_RULE_WEIGHT} or less for a rule to refuse on its own.`}
    </div>
  );
}

/**
 * The arming console.
 *
 * Every switch here changes what expands onto a fleet of routes at once, so the page leads with the
 * one question that matters — can any of this actually stop a request — rather than with the
 * switches. A section switched off expands into nothing at all, not into a disabled plugin.
 */
export function ProtectionPage() {
  const { workspace } = useWorkspace();
  const studio = useStudio();
  const toast = useToast();
  const confirm = useConfirm();
  const writable = useCan()('config:write');
  const entities = useEntities();

  const [preset, setPreset] = useState({ ...PRESET_DEFAULTS, ...(workspace.preset || {}) });
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    setPreset({ ...PRESET_DEFAULTS, ...(workspace.preset || {}) });
  }, [workspace.id, JSON.stringify(workspace.preset)]);

  const refs = useAsync(
    () =>
      Promise.all([
        entities('threat-policies').list(),
        entities('bot-policies').list(),
        entities('waf-configs').list(),
        entities('malware-scanners').list(),
        entities('api-contracts').list(),
        entities('threat-advisors').list(),
      ]).then(([policies, bots, configs, scanners, contracts, advisors]) => ({ policies, bots, configs, scanners, contracts, advisors })),
    []
  );

  const saved = { ...PRESET_DEFAULTS, ...(workspace.preset || {}) };
  const dirty = JSON.stringify(preset) !== JSON.stringify(saved);
  const set = (patch) => setPreset((p) => ({ ...p, ...patch }));

  const before = enforcementOf({ ...workspace, preset: saved }, refs.data || {});
  const after = enforcementOf({ ...workspace, preset }, refs.data || {});
  const routes = (workspace.claims || []).length;

  const save = async () => {
    if (!before.armed && after.armed) {
      const ok = await confirm({
        title: 'Arm this workspace?',
        message: `${routes} route${routes === 1 ? '' : 's'} will start refusing traffic: ${after.reason}. Until now everything here only recorded.`,
        confirmLabel: 'Arm it',
        danger: true,
      });
      if (!ok) return;
    }
    setBusy(true);
    savePreset(workspace.id, preset)
      .then(() => {
        studio.reload();
        toast.success('Protection saved');
      })
      .catch(toast.error)
      .finally(() => setBusy(false));
  };

  if (refs.loading) return <div className="content"><Loading /></div>;
  if (refs.error) return <div className="content"><ErrorAlert error={refs.error} /></div>;

  const options = (list, empty) => [{ value: '', label: empty }].concat(list.map((e) => ({ value: e.id, label: e.name })));

  if (workspace.skip) {
    return (
      <div className="content narrow">
        <PageHeader title="Protection" description="This workspace is an opt-out." />
        <Card>
          <p className="muted">
            It matches, lays down nothing at all and stops the search, so there is nothing to arm. Turn the opt-out off
            in <Link to={`/workspaces/${workspace.id}/scope`}>Scope</Link> to give it a protection.
          </p>
        </Card>
      </div>
    );
  }

  return (
    <div className="content narrow">
      <PageHeader
        title="Protection"
        description={`What every route this workspace governs receives, in the one order that makes the chain work.`}
      >
        {writable && dirty && (
          <button className="btn primary" onClick={save} disabled={busy}>
            Save
          </button>
        )}
      </PageHeader>

      <Card className="tight" style={{ marginBottom: 18 }}>
        <div className="row between" style={{ gap: 12, flexWrap: 'wrap' }}>
          <div>
            <div className="row" style={{ gap: 8 }}>
              {after.armed ? <Badge kind="positive">enforcing</Badge> : <Badge kind="warning">observing only</Badge>}
              <b>{after.reason}</b>
            </div>
            <div className="muted small" style={{ marginTop: 4 }}>
              On {routes} route{routes === 1 ? '' : 's'}.{' '}
              {after.armed
                ? 'Traffic matching these detectors is refused.'
                : 'Everything is recorded and every request still goes through.'}
            </div>
          </div>
          {dirty && before.armed !== after.armed && (
            <Badge kind={after.armed ? 'negative' : 'info'}>
              {after.armed ? 'saving will arm it' : 'saving will disarm it'}
            </Badge>
          )}
        </div>
      </Card>

      <Card title="Sections" description="A section switched off expands into nothing at all — not into a plugin sitting there doing nothing.">
        {SECTIONS.map((s) => (
          <div className="setting-row" key={s.key}>
            <div>
              <b>{s.label}</b>
              <div className="muted small">{s.help}</div>
            </div>
            <div className="row" style={{ gap: 12 }}>
              <Toggle value={!!preset[s.key]} onChange={(v) => set({ [s.key]: v })} disabled={!writable} />
              {s.key === 'reputation' && preset.reputation && (
                <Segmented
                  options={[
                    { value: 'block', label: 'Block' },
                    { value: 'monitor', label: 'Monitor' },
                  ]}
                  value={preset.reputation_mode}
                  onChange={(v) => set({ reputation_mode: v })}
                />
              )}
              {s.key === 'fail2ban' && preset.fail2ban && (
                <Segmented
                  options={[
                    { value: 'dry', label: 'Dry run' },
                    { value: 'armed', label: 'Armed' },
                  ]}
                  value={preset.fail2ban_dry_run ? 'dry' : 'armed'}
                  onChange={(v) => set({ fail2ban_dry_run: v === 'dry' })}
                />
              )}
              {s.key === 'waf' && preset.waf && !preset.waf_config && <Badge kind="warning">no config</Badge>}
              {s.key === 'error_leakage' && preset.error_leakage && (
                <Segmented
                  options={[
                    { value: 'mask', label: 'Mask' },
                    { value: 'monitor', label: 'Monitor' },
                  ]}
                  value={preset.error_leakage_mode}
                  onChange={(v) => set({ error_leakage_mode: v })}
                />
              )}
              {s.key === 'traffic' && preset.traffic && (
                <Segmented
                  options={[
                    { value: 'low', label: 'Low' },
                    { value: 'medium', label: 'Medium' },
                    { value: 'high', label: 'High' },
                  ]}
                  value={preset.traffic_sensitivity}
                  onChange={(v) => set({ traffic_sensitivity: v })}
                />
              )}
              {s.key === 'patterns' && preset.patterns && (
                <Segmented
                  options={[
                    { value: 'observe', label: 'Observe' },
                    { value: 'review', label: 'Review' },
                    { value: 'autonomous', label: 'Autonomous' },
                  ]}
                  value={preset.patterns_mode}
                  onChange={(v) => set({ patterns_mode: v })}
                />
              )}
              {s.key === 'api_contract' && preset.api_contract && (
                <Segmented
                  options={[
                    { value: 'monitor', label: 'Monitor' },
                    { value: 'enforce', label: 'Enforce' },
                  ]}
                  value={preset.api_contract_mode}
                  onChange={(v) => set({ api_contract_mode: v })}
                />
              )}
              {s.key === 'objects' && preset.objects && (
                <Segmented
                  options={[
                    { value: 'alert', label: 'Alert only' },
                    { value: 'score', label: 'Score' },
                  ]}
                  value={preset.objects_mode}
                  onChange={(v) => set({ objects_mode: v })}
                />
              )}
              {s.key === 'uploads' && preset.uploads && (
                <Segmented
                  options={[
                    { value: 'enforce', label: 'Enforce' },
                    { value: 'monitor', label: 'Monitor' },
                  ]}
                  value={preset.uploads_mode}
                  onChange={(v) => set({ uploads_mode: v })}
                />
              )}
              {s.key === 'sensitive_data' && preset.sensitive_data && (
                <Segmented
                  options={[
                    { value: 'enforce', label: 'Enforce' },
                    { value: 'monitor', label: 'Monitor' },
                  ]}
                  value={preset.sensitive_data_mode}
                  onChange={(v) => set({ sensitive_data_mode: v })}
                />
              )}
            </div>
          </div>
        ))}
      </Card>

      {preset.patterns && (
        <Card
          style={{ marginTop: 18 }}
          title="Pattern guard"
          description={`${PATTERN_MODES[preset.patterns_mode] || ''} A route is learned for a day of traffic first.`}
          actions={
            <Link className="small" to={`/workspaces/${workspace.id}/patterns`}>
              See what was detected
            </Link>
          }
        >
          {preset.patterns_mode !== 'observe' && <PatternOutcome preset={preset} policies={refs.data.policies || []} />}
          <div className="setting-row" style={{ marginTop: 8 }}>
            <div>
              <b>Sensitivity</b>
              <div className="muted small">
                How far above the busiest usual window a kind of requests must go: 8 times for low, 5 for medium, 3 for high.
              </div>
            </div>
            <Segmented
              options={[
                { value: 'low', label: 'Low' },
                { value: 'medium', label: 'Medium' },
                { value: 'high', label: 'High' },
              ]}
              value={preset.patterns_sensitivity}
              onChange={(v) => set({ patterns_sensitivity: v })}
            />
          </div>
          <div className="setting-row top">
            <div>
              <b>Threat advisor</b>
              <div className="muted small">
                A decision model or an LLM asked for its opinion on each attack. A doubt holds an autonomous rule back.
              </div>
            </div>
            <div>
              <Select
                value={preset.patterns_advisor || ''}
                onChange={(v) => set({ patterns_advisor: v || null })}
                options={options(refs.data.advisors || [], 'None — no opinion is asked')}
                disabled={!writable}
              />
              <Link className="small" to="/advisors" style={{ marginTop: 6, display: 'inline-block' }}>
                Manage threat advisors
              </Link>
            </div>
          </div>
          <div className="setting-row top">
            <div>
              <b>TLS fingerprint header</b>
              <div className="muted small">
                The header your CDN or load balancer sends the JA3 or JA4 in. Leave it empty unless it removes the one a client
                sends: anyone could forge it otherwise.
              </div>
            </div>
            <TextInput
              value={preset.patterns_fingerprint_header || ''}
              onChange={(v) => set({ patterns_fingerprint_header: v.trim() || null })}
              placeholder="None"
              disabled={!writable}
            />
          </div>
        </Card>
      )}

      {preset.uploads && (
        <Card
          style={{ marginTop: 18 }}
          title="Upload guard"
          description="Scripts, executables and HTML are refused whatever they are called, and so are archive bombs and entries escaping their directory. What else a file may be is up to the route."
        >
          <div className="setting-row top">
            <div>
              <b>Allowed extensions</b>
              <div className="muted small">
                One per line, without the dot, for instance <code>png</code>. Empty accepts any extension that is not denied.
              </div>
            </div>
            <LinesInput
              value={preset.uploads_allowed_extensions || []}
              onChange={(v) => set({ uploads_allowed_extensions: v.map((e) => e.replace(/^\./, '').toLowerCase()) })}
              rows={4}
              disabled={!writable}
            />
          </div>
          <div className="setting-row top">
            <div>
              <b>Malware scanner</b>
              <div className="muted small">Every uploaded file also goes to this antivirus, and the upload waits for its answer.</div>
            </div>
            <div>
              <Select
                value={preset.uploads_scanner || ''}
                onChange={(v) => set({ uploads_scanner: v || null })}
                options={options(refs.data.scanners || [], 'None — no malware scan')}
                disabled={!writable}
              />
              <Link className="small" to="/scanners" style={{ marginTop: 6, display: 'inline-block' }}>
                Manage malware scanners
              </Link>
            </div>
          </div>
          {preset.uploads_scanner && (
            <div className="setting-row">
              <div>
                <b>When a scan fails</b>
                <div className="muted small">The scanner down, timing out, or a file too large for it.</div>
              </div>
              <Segmented
                options={[
                  { value: 'reject', label: 'Reject the upload' },
                  { value: 'allow', label: 'Let it through' },
                ]}
                value={preset.uploads_scan_failure_action}
                onChange={(v) => set({ uploads_scan_failure_action: v })}
              />
            </div>
          )}
        </Card>
      )}

      {preset.login && (
        <Card
          style={{ marginTop: 18 }}
          title="Login guard"
          description="Failed logins are counted per source and per account. What the counts show becomes signals on the threat score: the threat policy decides whether that challenges, slows, refuses or bans. An account is never locked out."
        >
          <div className="setting-row top">
            <div>
              <b>Login paths</b>
              <div className="muted small">
                One per line, exact or ending in <code>*</code>, for instance <code>/api/auth/*</code>. Empty means every POST of the
                routes.
              </div>
            </div>
            <LinesInput value={preset.login_paths || []} onChange={(v) => set({ login_paths: v })} rows={3} disabled={!writable} />
          </div>
        </Card>
      )}

      {preset.api_contract && refs.data && (
        <Card
          style={{ marginTop: 18 }}
          title="API contract"
          description={
            preset.api_contract_mode === 'enforce'
              ? 'Enforce: a request outside the contract is refused, 404 for a path it does not declare, 405 for a method, 415 for a media type, 400 for a parameter or a body that does not match.'
              : 'Monitor: what does not match the contract is reported, and goes through. Leave it here until the reports are only about callers you want refused.'
          }
        >
          <div className="setting-row">
            <div>
              <b>Contract</b>
              <div className="muted small">
                One contract for every route of the workspace, or each route&apos;s own, named in its metadata under{' '}
                <code>cloud-apim-api-contract</code>.
              </div>
            </div>
            <div>
              <Select
                value={preset.api_contract_id || ''}
                onChange={(v) => set({ api_contract_id: v || null })}
                options={options(refs.data.contracts || [], "Each route's own, from its metadata")}
                disabled={!writable}
              />
              <Link className="small" to="/contracts" style={{ marginTop: 6, display: 'inline-block' }}>
                Manage API contracts
              </Link>
            </div>
          </div>
          {!preset.api_contract_id && (
            <div className="setting-row top">
              <div>
                <b>Each route&apos;s contract</b>
                <div className="muted small">
                  Saved on the route right away, as its <code>{CONTRACT_META}</code> metadata. A route that names none is not
                  checked.
                </div>
              </div>
              <RouteContracts workspace={workspace} contracts={refs.data.contracts || []} writable={writable} />
            </div>
          )}
        </Card>
      )}

      {preset.objects && (
        <Card
          style={{ marginTop: 18 }}
          title="Object guard"
          description={
            preset.objects_mode === 'score'
              ? 'A surge of new objects, a walk through identifiers and mostly refused object requests become signals on the threat score, per consumer: the threat policy decides what that does.'
              : 'Alert only: a surge of new objects, a walk through identifiers and mostly refused object requests are reported per consumer, and change nothing. The budget below refuses either way.'
          }
        >
          <div className="setting-row top">
            <div>
              <b>Object paths</b>
              <div className="muted small">
                One per line, such as <code>/api/orders/{'{id}'}</code>: each <code>{'{name}'}</code> is a segment of the identifier.
                Empty means any segment shaped like one: a number, a UUID, an ObjectId, a ULID.
              </div>
            </div>
            <LinesInput value={preset.objects_paths || []} onChange={(v) => set({ objects_paths: v })} rows={3} disabled={!writable} />
          </div>
          <div className="setting-row">
            <div>
              <b>Budget per hour</b>
              <div className="muted small">
                Distinct objects of one kind a consumer may read in an hour, across the cluster. Past it a new object gets a 429, what was
                already read stays readable. 0 is no budget.
              </div>
            </div>
            <NumberInput
              value={preset.objects_budget || 0}
              allowEmpty={false}
              min={0}
              style={{ width: 120 }}
              onChange={(v) => set({ objects_budget: Math.max(0, Math.floor(v || 0)) })}
              disabled={!writable}
            />
          </div>
        </Card>
      )}

      {preset.sensitive_data && (
        <Card
          style={{ marginTop: 18 }}
          title="Sensitive data detectors"
          description={
            preset.sensitive_data_mode === 'monitor'
              ? 'Monitor mode: every detector only reports what it finds, whatever its action below.'
              : 'Mask rewrites the value in place and keeps the response valid. Block refuses the response, or cuts it when the value comes late.'
          }
        >
          {SENSITIVE_DETECTORS.map((d) => {
            const action = (preset.sensitive_data_detectors || {})[d.id] || d.default;
            const actions = d.volume ? ['off', 'log', 'block'] : ['off', 'log', 'mask', 'block'];
            return (
              <div className="setting-row" key={d.id}>
                <div>
                  <b>{d.label}</b> <span className="faint small">{d.family}</span>
                  <div className="muted small">{d.help}</div>
                </div>
                <div className="row" style={{ gap: 8 }}>
                  {action !== d.default && <Badge kind="info">default: {d.default}</Badge>}
                  <Select
                    value={action}
                    onChange={(v) => {
                      const next = { ...(preset.sensitive_data_detectors || {}) };
                      if (v === d.default) delete next[d.id];
                      else next[d.id] = v;
                      set({ sensitive_data_detectors: next });
                    }}
                    options={actions.map((a) => ({ value: a, label: a[0].toUpperCase() + a.slice(1) }))}
                    disabled={!writable}
                  />
                </div>
              </div>
            );
          })}
        </Card>
      )}

      <Card style={{ marginTop: 18 }} title="Entities" description="The configuration each section reads. They are ordinary entities of the extension, shared by every workspace that points at them.">
        <div className="setting-row top">
          <div>
            <b>Threat policy</b>
            <div className="muted small">
              Shared by the gate and the response. Empty means the built-in dry-run policy: everything is recorded,
              nothing is enforced.
            </div>
          </div>
          <div>
            <Select
              value={preset.threat_policy || ''}
              onChange={(v) => set({ threat_policy: v || null })}
              options={options(refs.data.policies, 'Built-in (dry run)')}
              disabled={!writable}
            />
            <Link className="small" to={`/workspaces/${workspace.id}/policy`} style={{ marginTop: 6, display: 'inline-block' }}>
              Manage policies
            </Link>
          </div>
        </div>
        <div className="setting-row top">
          <div>
            <b>WAF config</b>
            <div className="muted small">Required for the WAF section to expand at all.</div>
          </div>
          <div>
            <Select
              value={preset.waf_config || ''}
              onChange={(v) => set({ waf_config: v || null })}
              options={options(refs.data.configs, 'None — the WAF does not run')}
              disabled={!writable}
            />
            <Link className="small" to={`/workspaces/${workspace.id}/waf`} style={{ marginTop: 6, display: 'inline-block' }}>
              Manage WAF configs
            </Link>
          </div>
        </div>
        <div className="setting-row top">
          <div>
            <b>Bot policy</b>
            <div className="muted small">Empty means the first enabled bot policy.</div>
          </div>
          <div>
            <Select
              value={preset.bot_policy || ''}
              onChange={(v) => set({ bot_policy: v || null })}
              options={options(refs.data.bots, 'First enabled one')}
              disabled={!writable}
            />
            <Link className="small" to={`/workspaces/${workspace.id}/bots`} style={{ marginTop: 6, display: 'inline-block' }}>
              Manage bot policies
            </Link>
          </div>
        </div>
      </Card>

      <Card style={{ marginTop: 18 }} title="Path scoping" description="Applied to every plugin this workspace lays down. Leave empty to protect the whole route.">
        <div className="setting-row top">
          <div>
            <b>Only these paths</b>
            <div className="muted small">One pattern per line, for instance <code>/api/.*</code></div>
          </div>
          <LinesInput value={preset.include || []} onChange={(v) => set({ include: v })} rows={3} disabled={!writable} />
        </div>
        <div className="setting-row top">
          <div>
            <b>Except these paths</b>
            <div className="muted small">Health checks and the like</div>
          </div>
          <LinesInput value={preset.exclude || []} onChange={(v) => set({ exclude: v })} rows={3} disabled={!writable} />
        </div>
      </Card>

      {!writable && (
        <p className="faint small" style={{ marginTop: 14 }}>
          Editing the table needs a super admin: it lives on the global configuration.
        </p>
      )}
    </div>
  );
}
