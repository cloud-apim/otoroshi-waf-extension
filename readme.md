# Cloud APIM - Threat Protection Suite for Otoroshi

A security extension for [Otoroshi](https://www.otoroshi.io/): a JVM-native web application firewall
speaking ModSecurity SecLang with the OWASP Core Rule Set embedded, ip reputation fed by threat
intelligence feeds, CrowdSec and the public routing table, bot and AI-crawler control with an
embedded proof-of-work challenge — and a decision fabric that makes those detectors feed one shared
judgement instead of each blocking on its own.

📖 **[Full documentation](https://cloud-apim.github.io/otoroshi-waf-extension/)** — start with
[Protecting a route, end to end](https://cloud-apim.github.io/otoroshi-waf-extension/docs/tutorial)

This extension is built on top of the following open-source Cloud APIM libraries:

- [seclang-engine](https://github.com/cloud-apim/seclang-engine) - A JVM-native implementation of the ModSecurity SecLang DSL
- [seclang-engine-coreruleset](https://github.com/cloud-apim/seclang-engine-coreruleset) - The OWASP Core Rule Set (CRS) packaged for seclang-engine
- [libinjection-jvm](https://github.com/cloud-apim/libinjection-jvm) - A JVM port of libinjection for SQL injection and XSS detection

## Features

### Web application firewall

- **ModSecurity SecLang support**: Native JVM implementation of the ModSecurity SecLang DSL
- **OWASP Core Rule Set (CRS)**: Embedded CRS preset for comprehensive protection against common web attacks
- **Request/Response inspection**: Inspect both incoming requests and outgoing responses
- **Configurable body inspection**: Control body inspection limits and MIME types
- **Blocking or monitoring mode**: Choose to block malicious requests or just log them
- **Upload guard**: Every uploaded file judged by its bytes — disguised scripts and executables, polyglots, archive bombs, zip slips — and optionally handed to a clamd or ICAP antivirus before the upload completes
- **Signed rule feeds**: Rule packs and virtual patches installed only once their signature verifies and the local engine has run their own tests

### IP reputation

- **Threat intelligence feeds**: Match callers against blocklists and cloud provider ranges, with a catalog of 14 curated sources
- **CrowdSec integration**: Consume decisions from a Local API, and report WAF detections back as alerts
- **ASN classification**: Resolve the caller to its network from the public routing table, shipped as a low weight and never as a block — a datacenter is not a verdict
- **Geolocation**: Any MaxMind DB file (DB-IP lite by default, free and keyless), downloaded and memory-mapped by each node, backing `@geoLookup` and the `GEO` collection in WAF rules
- **Weighted scoring**: Sources carry a weight and an action, so weak signals accumulate instead of forcing a binary judgement
- **Nothing blocking on the request path**: In-memory range index, scheduled refreshes, fail-open on every external dependency

### Decision fabric

- **One shared threat score**: Detectors contribute weighted signals rather than each blocking alone, so a request is judged on the accumulation instead of on whichever check happens to fire first
- **Graded response**: A threat policy maps score tiers to `log`, `challenge`, `throttle`, `tarpit`, `deny` or `ban` — and defaults to dry run, recording what it would have done and enforcing nothing
- **Cluster-wide bans**: A shared ban store and a cross-request ledger, so a caller banned on one node is banned on every node — with an operator console that shows what each ban is based on, an allowlist that no module can ban through, and incidents merged across nodes with a state a team can work
- **Distributed fail2ban**: Repeated failed responses ban the caller across the whole cluster — Otoroshi's own plugin keeps its counters and bans node-local, so its threshold means N times what you configured on N nodes
- **Correlated incidents**: Normalised ECS-shaped events grouped into one incident rather than nine thousand alerts
- **One preset plugin**: Lays the whole chain down on a route in the one order that makes it work, with each section switchable — and a global preset lays it over a whole fleet from a table of route selectors
- **Alerting**: One message per attacker, ban, burst or attack pattern to Slack, Teams, PagerDuty or a webhook, and OCSF findings for a SIEM

### Behaviour and abuse

- **Login guard**: Credential stuffing, password spraying and likely account takeovers scored on the login endpoints — an account is never locked out, at worst its owner is challenged
- **Traffic guard**: Learns each route's, source's, api key's and network's usual traffic, and scores a surge away from it; escalation and de-escalation are the same mechanism
- **Pattern guard**: Sees an attack spread over many addresses by what its requests have in common, and holds it with a temporary rule replayed on the past week first — proposed to a person, or put in force by itself — with an optional second opinion from a decision model or an LLM
- **Object guard**: Enumeration and walks through object identifiers seen per consumer — the BOLA pattern no single request shows — and a cluster-wide budget of distinct objects each consumer may read

### Response protection

- **Error leakage guard**: Stack traces, SQL errors and debug pages replaced by a neutral error before they leave
- **Sensitive data guard**: Card numbers, IBANs, national identifiers, keys and tokens masked in place or refused, each checked the way its issuer would, the response read as it streams

### API security

- **API contracts**: Every request checked against the route's OpenAPI 3.0 or 3.1 contract — paths, methods, parameters, bodies — monitored or enforced, with responses reported
- **API reports**: Shadow endpoints the backend answers but nobody documented, zombie operations nobody calls, drift from the contract with sensitive fields flagged, and the credential each endpoint actually checks — in the studio, and served to a CI

### Bots and automated traffic

- **Embedded proof-of-work challenge**: Self-contained, no third party and no external call, with the difficulty scaled by the caller's score
- **Pluggable CAPTCHA backends**: Friendly Captcha and captcha.eu for a European deployment, Turnstile and hCaptcha otherwise, all behind one mechanism
- **Verified crawlers**: Forward-confirmed reverse DNS over 27 known signatures, which turns a forged `Googlebot` from a suspicion into a demonstrated lie
- **AI crawler policy**: Per-category rules, actually enforced, with a matching `robots.txt` and `llms.txt` generated from them
- **Honeypots**: Decoy paths and canary tokens, evaluated before routing

### Threat Studio and console

- **Threat Studio**: One console organised by workspace — what each set of routes runs, what it is armed to do, its traffic, its incidents and its APIs

- **Route posture**: Which routes are protected, in which mode — and which ones nobody remembered to protect. Reads live state, needs no analytics backend
- **Covered is not enforcing**: A route with the whole suite attached in dry run stops nothing, and the page counts the two separately
- **Thirty-five analytics queries**: Attack volume, blocked versus observed, top sources, top signals, top triggered WAF rules, and what a monitoring WAF *would* have blocked
- **A dashboard on first boot**: Seeded once, then yours — rearrange or delete it, it is an ordinary user dashboard

### Tuning

- **False-positive assistant**: One observed match becomes a set of candidate exclusions, ordered from surgical to blunt, with what each one gives up written out
- **Nothing unproven is saved**: Every option is run against your configuration before it is offered and again before it is written — an exclusion the engine would ignore is refused, not stored
- **Blast radius, measured**: Known attacks are replayed through the same input, and anything that stops being caught is reported before you commit to it
- **Written where it works**: The runtime and declarative forms go to separate rulesets, ordered so each one's mechanism can actually take effect, with the reason and the author recorded next to the rule
- **Learning mode**: Run a configuration in monitoring for a window, then read what arming it would actually cost — how much traffic breaks, which exclusions account for it, and how much residue is left
- **A verdict, not a dashboard**: One sentence up front, and usually an honest "not yet" — a window under a day refuses to conclude, and an engine mode that cannot measure the cost of arming withholds the number instead of printing zero
- **Paranoia and threshold, from evidence**: If most of the noise sits above the level you run, that is one line instead of forty exclusions; the anomaly threshold is offered as a curve, not a magic number

### Everywhere

- **Analytics events**: Every detection is an Otoroshi analytic event, routable through any data exporter
- **Backwards compatible**: Entities and plugins that predate the threat protection suite are unchanged, and keep working without being edited

## Requirements

- Otoroshi 18.0.0 or later
- Java 17 or later

A single node needs nothing else. A complete deployment needs two things, and both fail quietly
rather than loudly:

- **a redis** (`security.redis-uri`) for shared state — bans, the allowlist, incidents, fail2ban and login counters, throttle
  quotas, object budgets, challenges, the API inventory, tuning candidates and learning windows. On a leader/worker cluster this is not optional: a worker never
  reaches your storage backend, so without it the workers record what they see and the leader that
  serves the admin UI never sees any of it
- **a postgres** for analytics — the console's dashboards and queries read events back through
  Otoroshi's user-analytics exporter

Detection itself never depends on either: everything that decides about a request is local and
synchronous, and both dependencies fail open.

## Installation

1. Download the latest jar from the [releases page](https://github.com/cloud-apim/otoroshi-waf-extension/releases/latest) — the asset is named `otoroshi-waf-extension_3-<version>.jar`.

2. Start Otoroshi with it on the classpath:

```bash
java -cp "./otoroshi-waf-extension.jar:./otoroshi.jar" \
  -Dotoroshi.storage=file \
  play.core.server.ProdServerStart
```

or mount it into the Otoroshi plugins directory with Docker. See the
[install documentation](https://cloud-apim.github.io/otoroshi-waf-extension/docs/install) for the
full instructions, checksums included.

To build from source instead — only needed for an unreleased change — run `mise run assembly`
([mise](https://mise.jdx.dev) brings the JDK, sbt and node the build needs: `mise install`). It
builds Threat Studio, which is not committed, then the jar; `sbt assembly` alone refuses to run
until the studio is built. The artifact lands in
`target/scala-3.8.4/otoroshi-waf-extension-assembly_3-dev.jar`. `mise tasks` lists the other tasks
of the project (tests, studio dev server, documentation, release).

3. Enable the extension in Otoroshi configuration:

```hocon
otoroshi.admin-extensions.configurations.cloud-apim_extensions_waf {
  enabled = true
  integration {
     max-cache-items = 10000
     log = true
  } 
}
```

## Getting started

The fastest correct path is the **preset plugin**: one slot on a route that expands into the whole
detection fabric, in the one order that makes it work.

1. Create a **threat policy** — it starts in dry run, recording everything and enforcing nothing.
2. Create a **WAF config** whose rules are `@import_preset crs` and `SecRuleEngine On`.
3. Create a **threat feed** from the catalog (FireHOL level 1 is the usual first one).
4. Add **Cloud APIM Threat Protection - Preset** to the route, referencing those three.
5. Read the events for a week, then arm the four switches one at a time.

→ **[Protecting a route, end to end](https://cloud-apim.github.io/otoroshi-waf-extension/docs/tutorial)**
walks through every step, including what to look at before arming anything.

## Entities

Fourteen, all with full CRUD, admin API, import/export and Kubernetes CRDs, under the API group
`waf.extensions.cloud-apim.com/v1`:

| Entity | Collection | What it holds |
|---|---|---|
| `WafConfig` | `waf-configs` | Which rulesets to run, blocking mode, body inspection limits |
| `WafRuleset` | `waf-rulesets` | A named body of SecLang, shared across configs |
| `ThreatPolicy` | `threat-policies` | Score tiers and the action at each, dry run, exemptions |
| `ThreatFeed` | `threat-feeds` | A reputation source: url, format, refresh interval, weight, action |
| `AsnDatabase` | `asn-databases` | Address-to-network table and its ordered categories |
| `GeoDatabase` | `geo-databases` | A geolocation database (`.mmdb`): source, credentials, attribution |
| `CrowdSecBouncer` | `crowdsec-bouncers` | A CrowdSec Local API connection, in both directions |
| `BotPolicy` | `bot-policies` | Crawler signatures, per-category rules, `robots.txt` generation |
| `ChallengeProvider` | `challenge-providers` | Proof of work settings, or a vendor widget |
| `HoneypotPolicy` | `honeypot-policies` | Decoy paths and canary tokens |
| `AlertRule` | `alert-rules` | What is worth a message, and to which channel |
| `MalwareScanner` | `malware-scanners` | A clamd or ICAP antivirus uploads are handed to |
| `RuleFeed` | `rule-feeds` | A signed source of rule packs and virtual patches, and the keys it is signed with |
| `ApiContract` | `api-contracts` | An API's OpenAPI contract, what its requests are checked against |

Standard Otoroshi entity endpoints, authenticated with an admin apikey:

```
GET    /apis/waf.extensions.cloud-apim.com/v1/waf-configs
POST   /apis/waf.extensions.cloud-apim.com/v1/waf-configs
GET    /apis/waf.extensions.cloud-apim.com/v1/waf-configs/{id}
PUT    /apis/waf.extensions.cloud-apim.com/v1/waf-configs/{id}
PATCH  /apis/waf.extensions.cloud-apim.com/v1/waf-configs/{id}
DELETE /apis/waf.extensions.cloud-apim.com/v1/waf-configs/{id}
```

Same shape for every collection above. Field-by-field reference:
[Entity reference](https://cloud-apim.github.io/otoroshi-waf-extension/docs/reference/entities).

## Plugins

All under the **Threat Protection** category in the route designer.

| Plugin | Kind | Runs |
|---|---|---|
| Threat Protection - Preset | `NgPresetPlugin` | Expands into the ones below, correctly ordered |
| Threat gate | `NgAccessValidator` | Refuses callers already banned, before any inspection |
| Bot guard | `NgAccessValidator` | Identifies crawlers and verifies the ones that publish a method |
| IP reputation | `NgAccessValidator` | Scores against feeds, CrowdSec and ASN |
| Pattern guard | `NgAccessValidator` + `NgRequestTransformer` | Counts requests by what they have in common, scores those a temporary rule matches |
| Fail2ban | `NgAccessValidator` + `NgRequestTransformer` | Counts failed responses, bans cluster-wide |
| Traffic guard | `NgAccessValidator` | Scores a surge away from the learned traffic |
| API contract | `NgRequestTransformer` | Checks the request against the route's OpenAPI contract; the response too, when asked |
| Cloud APIM WAF | `NgRequestTransformer` | The rule engine, over the request and optionally the response |
| Upload guard | `NgRequestTransformer` | Judges every uploaded file by what it is, and hands it to a scanner |
| Login guard | `NgRequestTransformer` | Scores stuffing, spraying and attacks on an account; counts failures on the way back |
| Object guard | `NgRequestTransformer` | Counts each consumer's objects, holds it to its budget |
| Threat response | `NgRequestTransformer` | Reads the accumulated score and applies one graded action |
| Error leakage guard | `NgRequestTransformer` | Replaces what leaks in an error response with a neutral error |
| Sensitive data guard | `NgRequestTransformer` | Masks card numbers, IBANs, identifiers and secrets in responses |

Most of the guards are off by default in the preset: each is switched on where it has something to
watch.

Three more are **incoming request validators**, configured on the global configuration rather than
on a route — they run before routing, so they also cover traffic matching no route at all: the
honeypot, and validator variants of the WAF and IP reputation.

The order of the route plugins matters: the threat response must run after everything that
contributes to the score. That is exactly why the preset exists — it emits the chain with explicit
`plugin_index` values, so the ordering is enforced by the engine rather than by a paragraph in a
document.

## SecLang rules

Standard ModSecurity SecLang directives. The embedded CRS is one import away:

```
@import_preset crs
SecRuleEngine On
```

Custom rules work the same way:

```
SecRule REQUEST_URI "@contains /admin" "id:1001,phase:1,deny,status:403,msg:'Admin access denied'"
SecRule ARGS "@rx <script>" "id:1002,phase:2,deny,status:403,msg:'XSS detected'"
```

and the two combine:

```
@import_preset crs

SecRule REQUEST_URI "@contains /admin" "id:1001,phase:1,deny,status:403,msg:'Admin access denied'"

SecRuleEngine On
```

## Analytics events

Each an Otoroshi `AnalyticEvent`, so they flow through any data exporter with no extra wiring. The
main ones:

| Event | Emitted by |
|---|---|
| `CloudApimSecurityEvent` | Every component of the fabric — normalised, ECS-shaped, correlated into incidents. **The one to wire up first** |
| `CloudApimWafTrailEvent` | The WAF, once per request where a rule matched |
| `CloudApimWafReputationEvent` | IP reputation, with the verdict and its sources |
| `CloudApimWafAuditEvent` | SecLang `auditlog` actions — verbose, for debugging a specific rule |
| `CloudApimSecurityAlert` | An alert rule that fired, as it was sent |
| `CloudApimSecurityOcsf` | The security event as an OCSF Detection Finding, for a SIEM, when switched on |

The operator actions — bans, tuning, learning — each have an audit event too. Full list:
[events reference](https://cloud-apim.github.io/otoroshi-waf-extension/docs/reference/events).

## Distributed state

Bans, the ledger, fail2ban and login counters, attack patterns and their rules, throttle quotas, object budgets and the API inventory
are shared. On a cluster, point them at a redis so they actually are:

```hocon
otoroshi.admin-extensions.configurations.cloud-apim_extensions_waf {
  security {
    redis-uri = "redis://localhost:6379/3"
  }
}
```

Without it they fall back to Otoroshi's storage, which is genuinely distributed only when that
storage is. The *Bans & incidents* page reports which mode is running.

## Running the tests

```bash
mise run test                                   # or sbt test
mise run test:suite WafBodyIT '*multipart*'     # one suite, optionally filtered
```

Three kinds, all in one run:

| Kind | What it needs | Example |
|---|---|---|
| Unit | nothing | Range matching, body reading, config parsing, policy arithmetic |
| Integration, in-process | nothing — a real Otoroshi boots in the test JVM on a free port, in-memory storage | `WafBodyIT` drives the WAF through the gateway against a local backend |
| Integration, containers | a reachable Docker daemon; skips itself otherwise | `CrowdSecIntegrationSuite` drives a real CrowdSec Local API |

The in-process gateway lives in [`src/test/.../it/Harness.scala`](./src/test/scala/com/cloud/apim/otoroshi/extensions/waf/it/Harness.scala).
Otoroshi's own functional harness is in its test sources and is not published, so rather than copy
three thousand lines, this boots the gateway through `otoroshi.api.Otoroshi` — a public API of the
released jar — and adds only what the tests here need: admin-API helpers, route creation, and a
backend that counts the bytes it actually received.

Two things are needed to make that work, and both are in `build.sbt`:

- **`java-jq` as a test dependency.** Otoroshi's `JqPlugin` loads it at class-init time and the
  published pom does not declare it. It is irrelevant for a plugin jar dropped next to a real
  Otoroshi; it is required to boot one in-process.
- **`ClassLoaderLayeringStrategy.Flat`.** Otoroshi finds extensions and plugins by scanning the
  classpath reflectively, which sbt's layered test class loader defeats — the extension's own
  classes end up in a layer the scan cannot see.

## License

This project is licensed under the Apache License 2.0 - see the [LICENSE](LICENSE) file for details.

## About Cloud APIM

This extension is developed and maintained by [Cloud APIM](https://www.cloud-apim.com/).

## Documentation

The full documentation lives at
**[cloud-apim.github.io/otoroshi-waf-extension](https://cloud-apim.github.io/otoroshi-waf-extension/)**
and its source is in [`documentation/`](./documentation).

```bash
mise run doc:dev        # or: cd documentation && npm install && npm start
```

The built site is not committed. Pushing to `main` with changes under `documentation/` triggers
[`.github/workflows/documentation.yaml`](./.github/workflows/documentation.yaml), which builds it and
publishes it to GitHub Pages as an artifact.
