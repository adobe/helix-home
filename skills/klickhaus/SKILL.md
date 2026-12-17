---
name: klickhaus
description: >-
  Use this when investigating CDN incidents, checking error rates, or drilling into AEM Edge Delivery Services logs via ClickHouse. Covers error breakdowns, time series, log inspection, and automated incident investigation. Triggers on requests like "check CDN errors", "what's failing", "investigate 5xx", "error rate", "klickhaus status", or when on-call and needing to understand traffic anomalies.
allowed-tools: bash
---

# Klickhaus — CDN Incident Investigation

CLI tool for querying AEM Edge Delivery Services CDN logs in ClickHouse. Designed for on-call engineers who need to quickly understand what's happening during an incident.

## Install

The skill is an npm package: `package.json` `bin` maps `klickhaus` to
`scripts/klickhaus.jsh`, a `#!/usr/bin/env jsh` script.

```bash
# SLICC 7: as root, for every user
cd /opt/user && pnpm add <this skill's folder>
# or for yourself
pnpm add -g <this skill's folder>
which klickhaus
```

Outside SLICC, on macOS or Linux, install [slicc-jsh](https://github.com/ai-ecoverse/slicc-jsh)
once, then the package:

```bash
curl -fsSL https://raw.githubusercontent.com/ai-ecoverse/slicc-jsh/main/install.sh | sh
npm install -g ./skills/klickhaus          # from a helix-home checkout
klickhaus --help
```

Queries need only Node 22 and `fetch`. Reading credentials from a dashboard tab
uses `@ai-ecoverse/sliccy-browser` (a dependency, Node 24 or later): in SLICC it
drives the browser behind `SLICC_CDP_URL`; on a host it needs Chrome with a
DevTools port (`--remote-debugging-port=9222`, or `SLICC_CDP_URL`).

## Credentials

`klickhaus` sends the ClickHouse user and password as the `X-ClickHouse-User`
and `X-ClickHouse-Key` headers. For each of the two, the first source that has
it wins:

1. `KLICKHAUS_USER` and `KLICKHAUS_PASSWORD` in the environment.
2. `~/.config/klickhaus/config.json` (or `$XDG_CONFIG_HOME/klickhaus/config.json`,
   or the path in `KLICKHAUS_CONFIG`), mode 600, written by `klickhaus login`.
3. An open, logged-in `klickhaus.aemstatus.net` tab (localStorage key
   `clickhouse_credentials`). These are used for that run only; `klickhaus login
   --from-tab` saves them.

**SLICC 7: keep the password in the vault.** Seal it and let the vault fill the
header, so no password sits on disk:

```bash
sealed ask KLICKHAUS_PASSWORD --prompt "ClickHouse password for klickhaus"
sealed placeholder KLICKHAUS_PASSWORD
```

Then add the secret, with that placeholder, and a proxy rule to
`/etc/fnox/config.toml` (with sudo; the user approves the edit):

```toml
[secrets.KLICKHAUS_PASSWORD]
provider = "seven"
value = "<placeholder from sealed placeholder>"

[[proxy.rules]]
secret = "KLICKHAUS_PASSWORD"
domain = "s2p5b8wmt5.eastus2.azure.clickhouse.cloud"
header = "x-clickhouse-key"
```

`KLICKHAUS_PASSWORD` then holds the placeholder. `klickhaus login --user=NAME`
checks the login and saves the user name only; with a password in the
environment it never writes one to the file.

## Quick start

```bash
# First time: store credentials (or set KLICKHAUS_USER / KLICKHAUS_PASSWORD)
klickhaus login --user=USERNAME --password=PASSWORD

# Or reuse an open, logged-in klickhaus dashboard tab (no manual creds):
klickhaus login --from-tab

# Is something wrong right now?
klickhaus status

# Drill into errors
klickhaus errors --range=1h --host=example.com

# See traffic shape
klickhaus timeseries --range=1h

# Break down by any dimension
klickhaus breakdown host --range=1h
klickhaus breakdown status --range=1h --host=example.com

# View individual log entries
klickhaus logs --status=5xx --limit=20

# Automatic investigation — finds top error contributors
klickhaus investigate --range=1h

# Monday protocol — summary for handoff
klickhaus monday --range=24h

# Run arbitrary SQL
klickhaus query "SELECT count() FROM delivery WHERE timestamp >= now() - INTERVAL 1 HOUR"
klickhaus query --file=query.sql
cat query.sql | klickhaus query
```

## Available commands

| Command | Purpose |
|---------|---------|
| `login` | Check and store ClickHouse credentials (`--user`/`--password`, `--user` with `KLICKHAUS_PASSWORD` set, or `--from-tab` to reuse a logged-in dashboard tab) |
| `status` | Quick health check: total requests, error rates, top error hosts (last hour) |
| `errors` | Error breakdown by host, path, status code |
| `timeseries` | Time series of ok/4xx/5xx traffic |
| `breakdown <dim>` | Top N values for any dimension with ok/4xx/5xx counts |
| `logs` | Individual log entries matching filters |
| `investigate` | Automatic multi-dimension error analysis |
| `monday` | Monday protocol output for handoff |
| `query` | Run arbitrary SQL — pass as argument or pipe through stdin. Name the table in the SQL; `--table` and other flags are ignored |

## Common flags

- `--table=delivery` — Table to query: `delivery`, `admin`, `backend`, `da` (default: `delivery`)
- `--range=1h` — Time range: `15m`, `1h`, `12h`, `24h`, `3d`, `7d` (default: `1h`)
- `--host=example.com` — Filter to specific host
- `--status=5xx` — Filter by status range (`4xx`, `5xx`) or exact code (`503`)
- `--limit=20` — Number of results

## Dimensions for breakdown

`host`, `status`, `path`, `content_type`, `cache`, `method`, `request_type`, `backend_type`, `forwarded_host`, `referer`, `user_agent`, `datacenter`, `asn`, `ip`

## Incident RCA playbook

Fast root-cause routine for a "More than 100 5xx on aem.(page|live) in 10m" style alert:

1. **Find the burst, not the average.** The alert is about a ~10-minute window; the `1h` rollup hides a short spike. Bucket per-minute to locate the exact minute(s) and to confirm recovery:
   `klickhaus query "SELECT toStartOfMinute(timestamp) m, sum(weight) c FROM delivery WHERE timestamp >= now()-INTERVAL 30 MINUTE AND intDiv(\`response.status\`,100)=5 GROUP BY m ORDER BY m"`
2. **`x_error` is the #1 discriminator.** Break down `response.headers.x_error` for the 5xx — it maps almost 1:1 to a subsystem:
   - `first byte timeout` / `[pipeline: html] first byte timeout` → rendering **pipeline** slow/unresponsive.
   - `All backends failed or unhealthy (chash)` → **Fastly** director found all backends unhealthy → usually a **PoP-level network/reachability** problem (confirm it's localized — see below).
   - `[media] Service Unavailable` / `[media] [IO] Error transforming image` → **media/image** backend.
   - `Worker: x-error: failed to load … from content-bus: 500` → **content-bus**.
   - `[static: …] R2: …` → **R2** storage.
   - `Worker: Service Unavailable` on `main--project-elmo-ui-data--adobe.aem.live` → known **Project Elmo** huge-JSON worker OOM (already excluded from the trigger).
3. **Localize by datacenter.** `breakdown datacenter` (or group by `cdn.datacenter`) on the 5xx. All errors in ONE PoP while others are clean = a **PoP/network** issue, not a backend outage. `KUL, KNU, VNS, IXD, BOM, SIN, FRA, IAD…` are **Fastly** PoP codes.
4. **Scope by tenant.** `breakdown host`: many unrelated tenants → **infrastructure**; a single host → **customer/app**.
5. **Confirm recovery / recurrence.** Re-poll per-minute (mind the ingest lag, below); check the last 24h by `datacenter`+hour to see whether the exact `x_error` is a known recurring regional pattern.

**CDN layering (don't conflate):** the `delivery` edge is **Fastly** (note the `cdn.fastly_error` column, and the Fastly PoP codes in `cdn.datacenter`). `helix.backend_type` (`aws`/`cloudflare`) is the **origin type behind** Fastly, NOT the CDN. So a `backends failed (chash)` error with `backend_type=aws` is a **Fastly-edge→origin** reachability failure, not an AWS outage.

**Known non-incidents already excluded from the alert trigger:** Project Elmo huge-JSON worker OOM (503 `Worker: Service Unavailable`), and Cloudflare `530`s from the `websiphon-x2` scanner (UA blocked at the edge).

### RCA reasoning principles

Signature-matching finds *symptoms*; these keep you honest about *cause*:

- **Attribute the failure to the layer that *emitted* the error, not the nearest labeled field.** Every field has a role — edge / origin / client / subsystem. Identify which component produced the error, then read each field relative to that emitter. Example trap: `backends failed (chash)` with `helix.backend_type=aws` is a **Fastly-edge→origin** reachability failure; `aws` names the *destination*, not the culprit. Don't let the most id-like value in the row become the defendant.
- **Pivot on the invariant, not the vivid.** To correlate anomalies, group by the dimension that stays *constant* across them, not the flashiest attribute. Surface signatures diverge: **different `x_error`/status ≠ different root cause**, and **the same `x_error` ≠ the same root cause**. (One regional Fastly egress fault showed up as `chash` for pipeline→AWS *and* `[media] Service Unavailable` for media→Cloudflare — same cause, different dialects.)
- **Differences are weak evidence of separateness.** Before declaring two incidents unrelated, test whether one upstream factor explains both. Being precise about *how* they differ is not the same as being right about *whether they share a cause*.
- **Mandatory second pivot / cross-tabulate to falsify.** Never conclude from one breakdown. Re-slice by an orthogonal dimension (`datacenter` × `backend_type` × `x_error` × `host` × time) and keep the pivot where your hypothesized cause explains the variance *and the leading alternative does not*. Litmus used here: region predicts failure, backend provider does not (it spans both AWS and Cloudflare) → regional/Fastly, not a provider outage.
- **Separate description from causation in the writeup.** "It involved AWS origins" (descriptive) is not "the AWS backend failed" (causal). Conflating the two is the classic misattribution.

## Architecture

- **Database**: ClickHouse Cloud (`helix_logs_production`)
- **Auth**: HTTPS POST with `X-ClickHouse-User` / `X-ClickHouse-Key` headers (not Basic auth: the vault cannot fill a placeholder inside base64). See [Credentials](#credentials).
- **Sampling**: Rows are sampled — always uses `sum(weight)` not `count(*)`
- **Tables**: `delivery` (CDN edge), `admin` (admin service), `backend` (backend services), `da` (Document Authoring)
- **Key columns**: `timestamp`, `response.status`, `request.host`, `request.url`, `weight`

## Don't

- Don't use `count(*)` — always `sum(weight)` for accurate counts (data is sampled)
- Don't forget backticks around dotted column names in ClickHouse
- Don't query without a time filter — tables have 2-week TTL but are large
- Don't add a `FORMAT` clause to `klickhaus query` SQL — the command requests JSON via the `default_format=JSON` URL parameter, and any other format cannot be parsed
- Don't read the freshest 1–2 minutes as gospel — ingestion lags ~1–2 min, so the latest minute(s) may be empty or partial; confirm recovery against minutes a couple back
- Don't conflate `helix.backend_type` (origin behind Fastly) with the CDN edge (Fastly) — see the RCA playbook
