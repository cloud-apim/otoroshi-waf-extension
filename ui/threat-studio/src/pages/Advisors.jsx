import { EntitySection } from '../components/entities';
import { Icon } from '../components/icons';
import { Card, PageHeader, useAsync, useToast } from '../components/ui';
import { fmtPercent } from '../lib/format';
import { Resources } from '../lib/entities';
import { Security } from '../lib/security';

const TYPES = {
  'decision-model': 'Decision model, LLM extension',
  'llm-provider': 'LLM provider, LLM extension',
  'decision-http': 'Decision endpoint',
  'chat-http': 'Chat completions endpoint',
};

/**
 * The models asked for an opinion on a detected attack (OPS-8).
 *
 * They never see a request and never sit in front of one: the guard detects and builds its rules
 * without them. What they add is a second opinion, which can hold an autonomous rule back.
 */
export function AdvisorsPage() {
  const toast = useToast();
  const advisors = useAsync(() => Resources.threatAdvisors.list(), []);
  const targets = useAsync(() => Security.advisorTargets(), []);
  const available = (targets.data && targets.data.available) || {};

  const test = (advisor) =>
    Security.advisorTest({ id: advisor.id })
      .then((r) => {
        const p = r.advice && fmtPercent(r.advice.probability || 0, 0);
        if (r.error) toast.error(r.error);
        else if (r.done) toast.success(`Working: it puts a plain vulnerability scan at ${p} to be an attack`);
        else toast.error(`It answers, and puts a plain vulnerability scan at only ${p} to be an attack`);
      })
      .catch(toast.error);

  return (
    <div className="content wide">
      <PageHeader
        title="Threat advisors"
        description="A decision model or an LLM asked for its opinion on the attack patterns the guard detects."
      />
      <Card style={{ marginBottom: 18 }}>
        <p className="muted">
          A workspace points its pattern guard at one of these in Protection. The advisor is given counts and what the
          requests have in common, never a request, a body or an address. The detection works without one.
        </p>
        {targets.data && (
          <p className="muted">
            {available.decision_model || available.llm_provider
              ? 'The LLM extension is installed here: its decision models and providers are called directly, with no network call to this gateway.'
              : 'The LLM extension is not installed here: an advisor can still be a decision endpoint or a chat completions endpoint, by url.'}
          </p>
        )}
      </Card>
      <EntitySection
        plural="threat-advisors"
        title="Advisors"
        state={advisors}
        createLabel="New advisor"
        emptyTitle="No threat advisor"
        emptyBody={<p className="muted">A decision model or a provider of the LLM extension, or any endpoint that speaks one of the two formats.</p>}
        columns={[
          { key: 'type', label: 'Type', render: (e) => TYPES[e.type] || e.type },
          { key: 'at', label: 'Asks', render: (e) => (e.type.endsWith('-http') ? e.url : e.ref) || '—' },
          { key: 'threshold', label: 'Attack from', render: (e) => fmtPercent(e.threshold, 0) },
          {
            key: 'test',
            label: '',
            render: (e) => (
              <button className="copy-btn" title="Ask it about a made up attack" onClick={() => test(e)}>
                <Icon name="check" />
              </button>
            ),
          },
        ]}
      />
    </div>
  );
}
