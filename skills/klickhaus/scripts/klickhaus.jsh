#!/usr/bin/env jsh
// klickhaus — CDN incident investigation tool.
// Queries AEM Edge Delivery Services CDN logs in ClickHouse.
//
// Runs under jsh: in SLICC 7 (slicc-kernel) and on a host with slicc-jsh
// (https://github.com/ai-ecoverse/slicc-jsh). Only Node builtins and fetch are
// needed; sliccy:browser (@ai-ecoverse/sliccy-browser) is loaded lazily, and
// only to read credentials from an open klickhaus dashboard tab.

const fs = require('fs');
const os = require('os');
const path = require('path');

const CLICKHOUSE_URL = 'https://s2p5b8wmt5.eastus2.azure.clickhouse.cloud/';
const DATABASE = 'helix_logs_production';

// The klickhaus web dashboard (https://klickhaus.aemstatus.net) stores the
// ClickHouse credentials in localStorage under this key as
// {"user":"...","password":"..."}.
const KLICKHAUS_WEB_DOMAIN = 'klickhaus.aemstatus.net';
const CREDS_LS_KEY = 'clickhouse_credentials';

const TIME_RANGES = {
  '15m': { interval: 'INTERVAL 15 MINUTE', bucket: "toStartOfInterval(timestamp, INTERVAL 1 MINUTE)", step: 'INTERVAL 1 MINUTE' },
  '1h':  { interval: 'INTERVAL 1 HOUR', bucket: "toStartOfInterval(timestamp, INTERVAL 2 MINUTE)", step: 'INTERVAL 2 MINUTE' },
  '12h': { interval: 'INTERVAL 12 HOUR', bucket: "toStartOfInterval(timestamp, INTERVAL 15 MINUTE)", step: 'INTERVAL 15 MINUTE' },
  '24h': { interval: 'INTERVAL 24 HOUR', bucket: "toStartOfInterval(timestamp, INTERVAL 30 MINUTE)", step: 'INTERVAL 30 MINUTE' },
  '3d':  { interval: 'INTERVAL 3 DAY', bucket: "toStartOfInterval(timestamp, INTERVAL 2 HOUR)", step: 'INTERVAL 2 HOUR' },
  '7d':  { interval: 'INTERVAL 7 DAY', bucket: "toStartOfInterval(timestamp, INTERVAL 6 HOUR)", step: 'INTERVAL 6 HOUR' },
};

const DIMENSIONS = {
  host:           '`request.host`',
  status:         'toString(`response.status`)',
  path:           '`request.url`',
  content_type:   '`response.headers.content_type`',
  cache:          'upper(`cdn.cache_status`)',
  method:         '`request.method`',
  request_type:   '`helix.request_type`',
  backend_type:   '`helix.backend_type`',
  forwarded_host: '`request.headers.x_forwarded_host`',
  referer:        '`request.headers.referer`',
  user_agent:     '`request.headers.user_agent`',
  datacenter:     '`cdn.datacenter`',
  asn:            'toString(`client.asn`)',
  ip:             '`client.ip`',
};

// --- Config ---
//
// `klickhaus login` writes $KLICKHAUS_CONFIG, else
// $XDG_CONFIG_HOME/klickhaus/config.json, else ~/.config/klickhaus/config.json
// (mode 0600). It no longer writes a `.config` next to the script: an
// installed package is not writable by its user (root owns /opt/user in
// SLICC 7, and a global npm prefix on a host).

function configPath() {
  const env = process.env || {};
  if (env.KLICKHAUS_CONFIG) return env.KLICKHAUS_CONFIG;
  const base = env.XDG_CONFIG_HOME || path.join(env.HOME || os.homedir(), '.config');
  return path.join(base, 'klickhaus', 'config.json');
}

async function loadConfig() {
  let text;
  try {
    text = await fs.promises.readFile(configPath(), 'utf8');
  } catch (e) {
    if (e && e.code === 'ENOENT') return null;
    throw e;
  }
  try {
    return JSON.parse(text);
  } catch (_) {
    console.error('Ignoring ' + configPath() + ': not valid JSON.');
    return null;
  }
}

async function saveConfig(config) {
  const file = configPath();
  await fs.promises.mkdir(path.dirname(file), { recursive: true, mode: 0o700 });
  await fs.promises.writeFile(file, JSON.stringify(config, null, 2) + '\n', { mode: 0o600 });
  await fs.promises.chmod(file, 0o600);
  return file;
}

// Credentials from the environment. In SLICC 7, KLICKHAUS_PASSWORD is a
// vault placeholder (`sealed ask KLICKHAUS_PASSWORD` plus a proxy rule for
// the x-clickhouse-key header); the vault puts the real value in that header
// on the way out, so no password is on disk or in the process.
function credsFromEnv() {
  const env = process.env || {};
  return {
    user: env.KLICKHAUS_USER || null,
    password: env.KLICKHAUS_PASSWORD || null,
  };
}

// Read ClickHouse credentials from a logged-in klickhaus web tab, over
// sliccy:browser (SLICC_CDP_URL in SLICC, a Chrome DevTools port on a host).
// Returns { user, password } or null; never throws, so callers fall back.
async function credsFromTab() {
  let browser;
  try {
    browser = require('sliccy:browser');
  } catch (_) {
    return null;
  }
  try {
    const tab = await browser.findTab({ domain: KLICKHAUS_WEB_DOMAIN });
    if (!tab) return null;
    const raw = await browser.localStorage(tab, CREDS_LS_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw);
    if (parsed && parsed.user && parsed.password) {
      return { user: parsed.user, password: parsed.password };
    }
  } catch (_) { /* fall through to null */ }
  return null;
}

// Resolve credentials, first match wins for each of user and password:
// environment, then the config file, then an open dashboard tab. Tab
// credentials are used for this run only; `klickhaus login --from-tab`
// saves them.
let authPromise = null;
function ensureAuth() {
  // Commands run queries in parallel: resolve (and report the source) once.
  if (!authPromise) authPromise = resolveAuth();
  return authPromise;
}

async function resolveAuth() {
  const env = credsFromEnv();
  let user = env.user;
  let password = env.password;
  if (!user || !password) {
    const config = await loadConfig();
    if (config) {
      user = user || config.user || null;
      password = password || config.password || null;
    }
  }
  if (user && password) return { user, password };

  const fromTab = await credsFromTab();
  if (fromTab) {
    console.error('Using credentials from an open ' + KLICKHAUS_WEB_DOMAIN + ' tab.');
    return { user: user || fromTab.user, password: password || fromTab.password };
  }

  console.error('Not logged in. Set KLICKHAUS_USER and KLICKHAUS_PASSWORD, run `klickhaus login`,');
  console.error('or open ' + KLICKHAUS_WEB_DOMAIN + ' in a logged-in tab and re-run.');
  process.exit(1);
}

// ClickHouse's HTTP interface takes the user and password as headers.
// A header the vault can fill is the reason not to use Basic auth: the vault
// cannot replace a placeholder inside a base64 `Authorization` value.
function authHeaders(creds) {
  return {
    'X-ClickHouse-User': creds.user,
    'X-ClickHouse-Key': creds.password,
  };
}

function isAuthError(status, text) {
  return status === 401 || status === 403 || /AUTHENTICATION_FAILED|Authentication failed|REQUIRED_PASSWORD/.test(text);
}

// --- Query engine ---

async function runQuery(sql) {
  const creds = await ensureAuth();
  // Request JSON via default_format instead of appending ` FORMAT JSON` to
  // the SQL: an appended clause is silently swallowed when the SQL ends in a
  // `-- comment` line, and ClickHouse then answers in TabSeparated, which
  // response.json() cannot parse.
  const url = CLICKHOUSE_URL + '?database=' + DATABASE + '&default_format=JSON';

  const response = await fetch(url, {
    method: 'POST',
    headers: authHeaders(creds),
    body: sql,
  });

  if (!response.ok) {
    const text = await response.text();
    if (isAuthError(response.status, text)) {
      console.error('Authentication failed for ClickHouse user ' + creds.user + '. Check KLICKHAUS_USER/KLICKHAUS_PASSWORD or run `klickhaus login`.');
      process.exit(1);
    }
    console.error('Query error (' + response.status + '): ' + text.split('\n')[0]);
    process.exit(1);
  }

  return response.json();
}

// --- Argument parsing ---

function parseArgs(args) {
  const opts = {
    table: 'delivery',
    range: '1h',
    host: null,
    status: null,
    limit: 20,
  };
  const positional = [];

  for (let i = 0; i < args.length; i++) {
    const arg = args[i];
    if (arg.startsWith('--table=')) opts.table = arg.split('=')[1];
    else if (arg.startsWith('--range=')) opts.range = arg.split('=')[1];
    else if (arg.startsWith('--host=')) opts.host = arg.split('=')[1];
    else if (arg.startsWith('--status=')) opts.status = arg.split('=')[1];
    else if (arg.startsWith('--limit=')) opts.limit = parseInt(arg.split('=')[1]);
    else positional.push(arg);
  }

  if (!TIME_RANGES[opts.range]) {
    console.error('Invalid range: ' + opts.range + '. Valid: ' + Object.keys(TIME_RANGES).join(', '));
    process.exit(1);
  }

  return { opts, positional };
}

function buildWhereClause(opts) {
  const tr = TIME_RANGES[opts.range];
  let where = 'timestamp >= now() - ' + tr.interval;
  if (opts.host) {
    where += " AND `request.host` = '" + opts.host.replace(/'/g, "\\'") + "'";
  }
  if (opts.status) {
    if (opts.status === '5xx') {
      where += ' AND `response.status` >= 500';
    } else if (opts.status === '4xx') {
      where += ' AND `response.status` >= 400 AND `response.status` < 500';
    } else {
      where += ' AND `response.status` = ' + parseInt(opts.status);
    }
  }
  return where;
}

// --- Commands ---

async function cmdLogin(args) {
  let user = null;
  let password = null;
  let fromTabFlag = false;
  for (let i = 0; i < args.length; i++) {
    if (args[i].startsWith('--user=')) user = args[i].split('=').slice(1).join('=');
    else if (args[i].startsWith('--password=')) password = args[i].split('=').slice(1).join('=');
    else if (args[i] === '--from-tab' || args[i] === '--tab') fromTabFlag = true;
    else if (!user) user = args[i];
    else if (!password) password = args[i];
  }

  // A password in the environment (a vault placeholder in SLICC 7) is never
  // written to the config file: `login --user=NAME` then stores the name only.
  const env = credsFromEnv();
  const passwordFromEnv = !password && !fromTabFlag && Boolean(user) && Boolean(env.password);

  // With no explicit credentials (or with --from-tab), take them from a
  // logged-in klickhaus web tab. A partial credential never falls back to
  // tab credentials; that case is rejected below.
  let source = 'manual';
  if (fromTabFlag || (!user && !password)) {
    const fromTab = await credsFromTab();
    if (fromTab) {
      user = fromTab.user;
      password = fromTab.password;
      source = 'tab';
      console.error('Using credentials from an open ' + KLICKHAUS_WEB_DOMAIN + ' tab.');
    } else if (fromTabFlag) {
      console.error('No logged-in ' + KLICKHAUS_WEB_DOMAIN + ' tab found.');
      console.error('Open the klickhaus dashboard in the browser and log in, then retry, or pass --user/--password.');
      process.exit(1);
    }
  }

  const testPassword = passwordFromEnv ? env.password : password;

  if ((user && !testPassword) || (!user && testPassword)) {
    console.error('Partial credential given: both --user and --password are required');
    console.error('(or --user with KLICKHAUS_PASSWORD set). Or use --from-tab to reuse a logged-in ' + KLICKHAUS_WEB_DOMAIN + ' tab.');
    process.exit(1);
  }

  if (!user || !testPassword) {
    console.error('Usage: klickhaus login --user=USERNAME --password=PASSWORD');
    console.error('   or: klickhaus login --user=USERNAME   (password in KLICKHAUS_PASSWORD)');
    console.error('   or: klickhaus login --from-tab   (reuse an open, logged-in ' + KLICKHAUS_WEB_DOMAIN + ' tab)');
    console.error('');
    console.error('URL: ' + CLICKHOUSE_URL);
    console.error('Database: ' + DATABASE);
    process.exit(1);
  }

  // Test the connection
  const resp = await fetch(CLICKHOUSE_URL + '?database=' + DATABASE + '&default_format=JSON', {
    method: 'POST',
    headers: authHeaders({ user, password: testPassword }),
    body: 'SELECT 1',
  });

  if (!resp.ok) {
    const text = await resp.text();
    console.error('Authentication failed: ' + text.split('\n')[0]);
    process.exit(1);
  }

  const saved = { user, logged_in_at: new Date().toISOString(), source };
  if (!passwordFromEnv) saved.password = password;
  const file = await saveConfig(saved);
  console.log('Login successful. ' + (passwordFromEnv
    ? 'User saved to ' + file + '; the password stays in KLICKHAUS_PASSWORD.'
    : 'Credentials saved to ' + file + ' (mode 600).'));
  console.log('');
  console.log('Try:');
  console.log('  klickhaus status');
  console.log('  klickhaus errors');
}

async function cmdStatus() {
  const where = 'timestamp >= now() - INTERVAL 1 HOUR';
  const sql = `
SELECT
  sum(weight) as total_requests,
  sumIf(weight, \`response.status\` >= 400 AND \`response.status\` < 500) as cnt_4xx,
  sumIf(weight, \`response.status\` >= 500) as cnt_5xx,
  round(sumIf(weight, \`response.status\` >= 400 AND \`response.status\` < 500) * 100.0 / sum(weight), 2) as rate_4xx,
  round(sumIf(weight, \`response.status\` >= 500) * 100.0 / sum(weight), 2) as rate_5xx
FROM ${DATABASE}.delivery
WHERE ${where}`;

  const topErrorsSql = `
SELECT
  \`request.host\` as host,
  sum(weight) as total,
  sumIf(weight, \`response.status\` >= 500) as errors_5xx,
  round(sumIf(weight, \`response.status\` >= 500) * 100.0 / sum(weight), 2) as error_rate
FROM ${DATABASE}.delivery
WHERE ${where}
GROUP BY host
HAVING errors_5xx > 0
ORDER BY errors_5xx DESC
LIMIT 10`;

  const [overview, topErrors] = await Promise.all([
    runQuery(sql),
    runQuery(topErrorsSql),
  ]);

  const row = overview.data[0];
  const result = {
    period: 'last 1 hour',
    total_requests: parseInt(row.total_requests),
    errors_4xx: parseInt(row.cnt_4xx),
    errors_5xx: parseInt(row.cnt_5xx),
    rate_4xx_pct: parseFloat(row.rate_4xx),
    rate_5xx_pct: parseFloat(row.rate_5xx),
    top_error_hosts: topErrors.data.map(r => ({
      host: r.host,
      total: parseInt(r.total),
      errors_5xx: parseInt(r.errors_5xx),
      error_rate_pct: parseFloat(r.error_rate),
    })),
  };

  console.log(JSON.stringify(result, null, 2));
}

async function cmdErrors(args) {
  const { opts } = parseArgs(args);
  // Default to all errors (4xx + 5xx) when no status filter is given.
  // Honor --status=4xx, --status=5xx, or a specific code.
  let errorFilter;
  let errorMetricExpr;
  if (!opts.status) {
    errorFilter = '`response.status` >= 400';
    errorMetricExpr = '`response.status` >= 500';
  } else if (opts.status === '5xx') {
    errorFilter = '`response.status` >= 500';
    errorMetricExpr = '`response.status` >= 500';
  } else if (opts.status === '4xx') {
    errorFilter = '`response.status` >= 400 AND `response.status` < 500';
    errorMetricExpr = '`response.status` >= 400 AND `response.status` < 500';
  } else {
    const code = parseInt(opts.status);
    if (isNaN(code)) {
      console.error('Invalid --status value: ' + opts.status + '. Use 4xx, 5xx, or an exact code.');
      process.exit(1);
    }
    errorFilter = '`response.status` = ' + code;
    errorMetricExpr = '`response.status` = ' + code;
  }
  // Build base WHERE without status filter so the denominator is total traffic.
  const baseWhere = buildWhereClause({ ...opts, status: null });

  const sql = `
SELECT
  \`request.host\` as host,
  toString(\`response.status\`) as status,
  \`request.url\` as path,
  sum(weight) as cnt
FROM ${DATABASE}.${opts.table}
WHERE ${baseWhere} AND ${errorFilter}
GROUP BY host, status, path
ORDER BY cnt DESC
LIMIT ${opts.limit}`;

  const hostSql = `
SELECT
  \`request.host\` as host,
  sum(weight) as total,
  sumIf(weight, ${errorMetricExpr}) as errors,
  round(sumIf(weight, ${errorMetricExpr}) * 100.0 / sum(weight), 2) as error_rate
FROM ${DATABASE}.${opts.table}
WHERE ${baseWhere}
GROUP BY host
HAVING errors > 0
ORDER BY errors DESC
LIMIT 10`;

  const statusSql = `
SELECT
  toString(\`response.status\`) as status,
  sum(weight) as cnt
FROM ${DATABASE}.${opts.table}
WHERE ${baseWhere} AND ${errorFilter}
GROUP BY status
ORDER BY cnt DESC
LIMIT 20`;

  const [details, byHost, byStatus] = await Promise.all([
    runQuery(sql),
    runQuery(hostSql),
    runQuery(statusSql),
  ]);

  const result = {
    table: opts.table,
    range: opts.range,
    host_filter: opts.host || '(all)',
    status_filter: opts.status || '(4xx+5xx)',
    by_host: byHost.data.map(r => ({
      host: r.host,
      total: parseInt(r.total),
      errors: parseInt(r.errors),
      error_rate_pct: parseFloat(r.error_rate),
    })),
    by_status: byStatus.data.map(r => ({
      status: r.status,
      count: parseInt(r.cnt),
    })),
    top_error_paths: details.data.map(r => ({
      host: r.host,
      status: r.status,
      path: r.path,
      count: parseInt(r.cnt),
    })),
  };

  console.log(JSON.stringify(result, null, 2));
}

async function cmdTimeseries(args) {
  const { opts } = parseArgs(args);
  const tr = TIME_RANGES[opts.range];
  const where = buildWhereClause(opts);

  const sql = `
SELECT
  ${tr.bucket} as t,
  sumIf(weight, \`response.status\` < 400) as cnt_ok,
  sumIf(weight, \`response.status\` >= 400 AND \`response.status\` < 500) as cnt_4xx,
  sumIf(weight, \`response.status\` >= 500) as cnt_5xx
FROM ${DATABASE}.${opts.table}
WHERE ${where}
GROUP BY t
ORDER BY t`;

  const data = await runQuery(sql);

  const result = {
    table: opts.table,
    range: opts.range,
    host_filter: opts.host || '(all)',
    points: data.data.map(r => ({
      time: r.t,
      ok: parseInt(r.cnt_ok),
      '4xx': parseInt(r.cnt_4xx),
      '5xx': parseInt(r.cnt_5xx),
    })),
  };

  console.log(JSON.stringify(result, null, 2));
}

async function cmdBreakdown(args) {
  const { opts, positional } = parseArgs(args);
  const dimension = positional[0];

  if (!dimension) {
    console.error('Usage: klickhaus breakdown <dimension> [--table=...] [--range=...] [--host=...]');
    console.error('Dimensions: ' + Object.keys(DIMENSIONS).join(', '));
    process.exit(1);
  }

  if (!DIMENSIONS[dimension]) {
    console.error('Unknown dimension: ' + dimension);
    console.error('Valid dimensions: ' + Object.keys(DIMENSIONS).join(', '));
    process.exit(1);
  }

  const col = DIMENSIONS[dimension];
  const where = buildWhereClause(opts);

  const sql = `
SELECT
  ${col} as dim,
  sum(weight) as cnt,
  sumIf(weight, \`response.status\` < 400) as cnt_ok,
  sumIf(weight, \`response.status\` >= 400 AND \`response.status\` < 500) as cnt_4xx,
  sumIf(weight, \`response.status\` >= 500) as cnt_5xx
FROM ${DATABASE}.${opts.table}
WHERE ${where}
GROUP BY dim
ORDER BY cnt DESC
LIMIT ${opts.limit}`;

  const data = await runQuery(sql);

  const result = {
    table: opts.table,
    range: opts.range,
    dimension: dimension,
    host_filter: opts.host || '(all)',
    rows: data.data.map(r => ({
      value: r.dim,
      total: parseInt(r.cnt),
      ok: parseInt(r.cnt_ok),
      '4xx': parseInt(r.cnt_4xx),
      '5xx': parseInt(r.cnt_5xx),
    })),
  };

  console.log(JSON.stringify(result, null, 2));
}

async function cmdLogs(args) {
  const { opts } = parseArgs(args);
  const where = buildWhereClause(opts);

  const columns = [
    'timestamp',
    '`response.status`',
    '`request.method`',
    '`request.host`',
    '`request.url`',
    '`cdn.cache_status`',
    '`response.headers.content_type`',
    '`helix.request_type`',
    '`helix.backend_type`',
    '`request.headers.x_forwarded_host`',
    '`response.headers.x_error`',
    '`client.ip`',
    '`cdn.datacenter`',
    'weight',
  ];

  const sql = `
SELECT ${columns.join(', ')}
FROM ${DATABASE}.${opts.table}
WHERE ${where}
ORDER BY timestamp DESC
LIMIT ${opts.limit}`;

  const data = await runQuery(sql);

  const result = {
    table: opts.table,
    range: opts.range,
    host_filter: opts.host || '(all)',
    status_filter: opts.status || '(all)',
    count: data.data.length,
    logs: data.data,
  };

  console.log(JSON.stringify(result, null, 2));
}

async function cmdInvestigate(args) {
  const { opts } = parseArgs(args);
  const where = buildWhereClause(opts);

  // First get an overview
  const overviewSql = `
SELECT
  sum(weight) as total,
  sumIf(weight, \`response.status\` >= 500) as errors_5xx,
  sumIf(weight, \`response.status\` >= 400 AND \`response.status\` < 500) as errors_4xx,
  round(sumIf(weight, \`response.status\` >= 500) * 100.0 / sum(weight), 2) as rate_5xx
FROM ${DATABASE}.${opts.table}
WHERE ${where}`;

  const overview = await runQuery(overviewSql);
  const ov = overview.data[0];

  // Run breakdowns on key dimensions to find error contributors
  const investigateDimensions = ['host', 'status', 'path', 'cache', 'datacenter', 'request_type', 'backend_type'];
  const findings = {};

  for (const dim of investigateDimensions) {
    const col = DIMENSIONS[dim];
    const sql = `
SELECT
  ${col} as dim,
  sum(weight) as cnt,
  sumIf(weight, \`response.status\` >= 500) as cnt_5xx,
  round(sumIf(weight, \`response.status\` >= 500) * 100.0 / sum(weight), 2) as error_rate
FROM ${DATABASE}.${opts.table}
WHERE ${where}
GROUP BY dim
HAVING cnt_5xx > 0
ORDER BY cnt_5xx DESC
LIMIT 5`;

    const data = await runQuery(sql);
    if (data.data.length > 0) {
      findings[dim] = data.data.map(r => ({
        value: r.dim,
        total: parseInt(r.cnt),
        errors_5xx: parseInt(r.cnt_5xx),
        error_rate_pct: parseFloat(r.error_rate),
      }));
    }
  }

  const result = {
    table: opts.table,
    range: opts.range,
    host_filter: opts.host || '(all)',
    overview: {
      total_requests: parseInt(ov.total),
      errors_5xx: parseInt(ov.errors_5xx),
      errors_4xx: parseInt(ov.errors_4xx),
      rate_5xx_pct: parseFloat(ov.rate_5xx),
    },
    findings: findings,
  };

  console.log(JSON.stringify(result, null, 2));
}

async function cmdMonday(args) {
  // Default to 24h for monday (parseArgs default of 1h doesn't fit here),
  // unless the user passed --range= explicitly.
  const hasRangeFlag = args.some(a => a.startsWith('--range='));
  const argsWithRange = hasRangeFlag ? args : args.concat(['--range=24h']);
  const { opts } = parseArgs(argsWithRange);
  const range = opts.range;
  const tr = TIME_RANGES[range];
  const where = 'timestamp >= now() - ' + tr.interval;

  // Overview
  const overviewSql = `
SELECT
  sum(weight) as total,
  sumIf(weight, \`response.status\` >= 500) as errors_5xx,
  sumIf(weight, \`response.status\` >= 400 AND \`response.status\` < 500) as errors_4xx,
  round(sumIf(weight, \`response.status\` >= 500) * 100.0 / sum(weight), 2) as rate_5xx,
  round(sumIf(weight, \`response.status\` >= 400 AND \`response.status\` < 500) * 100.0 / sum(weight), 2) as rate_4xx
FROM ${DATABASE}.delivery
WHERE ${where}`;

  // Top error hosts (denominator is total host traffic, not just 5xx)
  const errorHostsSql = `
SELECT
  \`request.host\` as host,
  sum(weight) as total,
  sumIf(weight, \`response.status\` >= 500) as errors_5xx,
  round(sumIf(weight, \`response.status\` >= 500) * 100.0 / sum(weight), 2) as error_rate
FROM ${DATABASE}.delivery
WHERE ${where}
GROUP BY host
HAVING errors_5xx > 0
ORDER BY errors_5xx DESC
LIMIT 10`;

  // Top error status codes
  const statusSql = `
SELECT
  toString(\`response.status\`) as status,
  sum(weight) as cnt
FROM ${DATABASE}.delivery
WHERE ${where} AND \`response.status\` >= 400
GROUP BY status
ORDER BY cnt DESC
LIMIT 10`;

  const [overview, errorHosts, statusBreakdown] = await Promise.all([
    runQuery(overviewSql),
    runQuery(errorHostsSql),
    runQuery(statusSql),
  ]);

  const ov = overview.data[0];

  const result = {
    source: 'klickhaus',
    period: range,
    summary: {
      total_requests: parseInt(ov.total),
      errors_5xx: parseInt(ov.errors_5xx),
      errors_4xx: parseInt(ov.errors_4xx),
      rate_5xx_pct: parseFloat(ov.rate_5xx),
      rate_4xx_pct: parseFloat(ov.rate_4xx),
    },
    top_error_hosts: errorHosts.data.map(r => ({
      host: r.host,
      total: parseInt(r.total),
      errors_5xx: parseInt(r.errors_5xx),
      error_rate_pct: parseFloat(r.error_rate),
    })),
    status_breakdown: statusBreakdown.data.map(r => ({
      status: r.status,
      count: parseInt(r.cnt),
    })),
  };

  console.log(JSON.stringify(result, null, 2));
}

async function readStdin() {
  return new Promise(function(resolve, reject) {
    if (process.stdin.isTTY) { resolve(''); return; }
    let data = '';
    process.stdin.setEncoding('utf8');
    process.stdin.on('data', function(chunk) { data += chunk; });
    process.stdin.on('end', function() { resolve(data); });
    process.stdin.on('error', reject);
  });
}

async function cmdQuery(args) {
  let sql = '';
  // Flags such as --table= must not become part of the SQL: `--` starts a
  // ClickHouse line comment. The SQL names its own table, so they are ignored.
  const sqlArgs = args.filter(a => !/^--[a-z][\w-]*(=.*)?$/i.test(a));
  const fileArg = args.find(a => a.startsWith('--file='));
  if (fileArg) {
    const filePath = fileArg.split('=').slice(1).join('=');
    sql = fs.readFileSync(filePath, 'utf8');
  } else if (sqlArgs.length > 0) {
    sql = sqlArgs.join(' ');
  } else if (!process.stdin.isTTY) {
    sql = await readStdin();
  }
  sql = sql.trim();
  if (!sql) {
    console.error('Usage: klickhaus query <SQL>');
    console.error('       klickhaus query --file=query.sql');
    console.error('       cat query.sql | klickhaus query');
    process.exit(1);
  }

  const data = await runQuery(sql);
  console.log(JSON.stringify(data, null, 2));
}

function showHelp() {
  console.log('klickhaus — CDN incident investigation tool\n');
  console.log('Setup:');
  console.log('  login                        Store ClickHouse credentials (--user/--password, or --from-tab)\n');
  console.log('Credentials, first match wins:');
  console.log('  KLICKHAUS_USER, KLICKHAUS_PASSWORD   environment (in SLICC 7, a vault placeholder)');
  console.log('  ' + configPath().replace(os.homedir(), '~') + '   written by login');
  console.log('  an open, logged-in ' + KLICKHAUS_WEB_DOMAIN + ' tab\n');
  console.log('Commands:');
  console.log('  status                       Quick health check (last hour)');
  console.log('  errors [FLAGS]               Error breakdown by host, path, status');
  console.log('  timeseries [FLAGS]           Time series of ok/4xx/5xx traffic');
  console.log('  breakdown <DIM> [FLAGS]      Top N values for a dimension');
  console.log('  logs [FLAGS]                 Individual log entries');
  console.log('  investigate [FLAGS]          Automatic multi-dimension error analysis');
  console.log('  monday [FLAGS]               Monday protocol summary');
  console.log('  query <SQL>                  Run arbitrary SQL (also accepts --file= or stdin)\n');
  console.log('Flags:');
  console.log('  --table=TABLE                delivery, admin, backend, da (default: delivery)');
  console.log('  --range=RANGE                15m, 1h, 12h, 24h, 3d, 7d (default: 1h)');
  console.log('  --host=HOST                  Filter to specific host');
  console.log('  --status=STATUS              Filter: 4xx, 5xx, or exact code (e.g. 503)');
  console.log('  --limit=N                    Number of results (default: 20)\n');
  console.log('Dimensions:');
  console.log('  ' + Object.keys(DIMENSIONS).join(', ') + '\n');
  console.log('Examples:');
  console.log('  klickhaus status');
  console.log('  klickhaus errors --range=1h --host=www.example.com');
  console.log('  klickhaus timeseries --range=24h');
  console.log('  klickhaus breakdown host --range=1h');
  console.log('  klickhaus breakdown status --host=www.example.com');
  console.log('  klickhaus logs --status=5xx --limit=10');
  console.log('  klickhaus investigate --range=1h --host=www.example.com');
  console.log('  klickhaus monday --range=24h');
  console.log('  klickhaus query "SELECT count() FROM delivery WHERE timestamp >= now() - INTERVAL 1 HOUR"');
  console.log('  klickhaus query --file=query.sql');
}

// --- Main ---

const rawArgs = process.argv.slice(2);
const cmd = rawArgs[0];
const args = rawArgs.slice(1);

if (!cmd || cmd === 'help' || cmd === '--help') {
  showHelp();
  process.exit(cmd ? 0 : 1);
}

switch (cmd) {
  case 'login':
    await cmdLogin(args);
    break;
  case 'status':
    await cmdStatus();
    break;
  case 'errors':
    await cmdErrors(args);
    break;
  case 'timeseries':
    await cmdTimeseries(args);
    break;
  case 'breakdown':
    await cmdBreakdown(args);
    break;
  case 'logs':
    await cmdLogs(args);
    break;
  case 'investigate':
    await cmdInvestigate(args);
    break;
  case 'monday':
    await cmdMonday(args);
    break;
  case 'query':
    await cmdQuery(args);
    break;
  default:
    console.error('Unknown command: ' + cmd);
    showHelp();
    process.exit(1);
}
