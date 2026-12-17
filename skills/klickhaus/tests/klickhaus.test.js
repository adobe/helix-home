// Behaviour tests for scripts/klickhaus.jsh. Run from skills/klickhaus/:
//
//   node tests/klickhaus.test.js   (tst from node_modules)
//
// The script runs inside an AsyncFunction with mocked require/process/console
// and a fake ClickHouse HTTP endpoint. The fake models the one ClickHouse
// behaviour these tests depend on: the output format is the SQL's own
// `FORMAT x` clause (after `--` line comments are stripped), else the
// `default_format` URL parameter, else TabSeparated.

import test, { is, ok } from 'tst';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const target = path.resolve(__dirname, '../scripts/klickhaus.jsh');
const source = fs.readFileSync(target, 'utf8');
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;

class ExitError extends Error {
  constructor(code) {
    super('exit ' + code);
    this.exitCode = code;
  }
}

// Opaque subsystem ids as they appear in the backend table: the first token
// of a TabSeparated body is not valid JSON.
const BACKEND_ROWS = [
  { subsystem: 'SIDuP3HxleUgBDR3Gi8T24', c: 66600 },
  { subsystem: 'cHpjIl1WNRu9SFyL1eBSj3', c: 65800 },
];

function fakeClickHouse(requests, rows) {
  return async (url, init) => {
    const sql = String(init.body);
    requests.push({ url: String(url), sql, headers: { ...(init.headers || {}) } });
    const code = sql.replace(/--[^\n]*/g, '');
    const formats = code.match(/\bFORMAT\s+\w+/gi) || [];
    if (formats.length > 1) {
      return new Response('Code: 62. DB::Exception: Syntax error (FORMAT)', { status: 400 });
    }
    const format = formats.length
      ? formats[0].split(/\s+/)[1]
      : (new URL(String(url)).searchParams.get('default_format') || 'TabSeparated');
    const data = /helix\.ref/.test(sql) ? [] : rows;
    if (format === 'JSON') {
      return new Response(JSON.stringify({ meta: [], data, rows: data.length }), { status: 200 });
    }
    return new Response(data.map((r) => Object.values(r).join('\t') + '\n').join(''), { status: 200 });
  };
}

// In-memory fs with Node's shapes for what the script uses: promises.readFile
// (ENOENT when missing), mkdir, writeFile (records mode), chmod, readFileSync.
function memoryFs(files) {
  const writes = [];
  const enoent = (p) => Object.assign(new Error('ENOENT: no such file, open ' + p), { code: 'ENOENT' });
  return {
    writes,
    files,
    readFileSync: (p) => {
      if (!Object.hasOwn(files, p)) throw enoent(p);
      return files[p];
    },
    promises: {
      readFile: async (p) => {
        if (!Object.hasOwn(files, p)) throw enoent(p);
        return files[p];
      },
      mkdir: async () => {},
      writeFile: async (p, data, opts) => {
        files[p] = String(data);
        writes.push({ path: p, data: String(data), mode: opts && opts.mode });
      },
      chmod: async () => {},
    },
  };
}

const HOME = '/home/tester';
const CONFIG_FILE = HOME + '/.config/klickhaus/config.json';
const SAVED = JSON.stringify({ user: 'test-user', password: 'test-secret' });

async function runKlickhaus(args, {
  rows = BACKEND_ROWS, files = { [CONFIG_FILE]: SAVED }, stdin = null, env = {}, tab = null,
} = {}) {
  const requests = [];
  const stdout = [];
  const stderr = [];
  const required = [];
  const memfs = memoryFs({ ...files });
  const browser = {
    findTab: async (q) => (tab && q.domain === 'klickhaus.aemstatus.net' ? { id: 'tab-1' } : null),
    localStorage: async (_t, key) => (tab && key === 'clickhouse_credentials' ? JSON.stringify(tab) : null),
  };
  const mocks = {
    fs: memfs,
    os: { homedir: () => HOME },
    path,
    'sliccy:browser': browser,
  };
  const mockRequire = (id) => {
    required.push(id);
    if (Object.hasOwn(mocks, id)) return mocks[id];
    throw new Error('module not available in test: ' + id);
  };
  const mockStdin = {
    isTTY: stdin === null,
    setEncoding: () => {},
    on: (event, fn) => {
      if (event === 'data' && stdin) setTimeout(() => fn(stdin), 0);
      if (event === 'end') setTimeout(fn, 1);
    },
  };
  const mockProcess = {
    argv: ['node', target, ...args],
    env: { HOME, ...env },
    stdin: mockStdin,
    exit: (code) => { throw new ExitError(code); },
  };
  const mockConsole = {
    log: (m) => stdout.push(String(m)),
    error: (m) => stderr.push(String(m)),
    warn: (m) => stderr.push(String(m)),
  };
  let error = null;
  try {
    await new AsyncFunction('require', 'process', 'console', 'fetch', source.replace(/^#!.*\n/, ''))(
      mockRequire, mockProcess, mockConsole, fakeClickHouse(requests, rows),
    );
  } catch (e) {
    error = e;
  }
  let output = null;
  try { output = JSON.parse(stdout.join('\n')); } catch (_) { /* leave null */ }
  return { error, requests, stdout, stderr, output, writes: memfs.writes, files: memfs.files, required };
}

const BACKEND_SQL = 'SELECT subsystem, sum(weight) c FROM backend WHERE timestamp >= now() - INTERVAL 10 MINUTE GROUP BY subsystem ORDER BY c DESC LIMIT 10';

test('query --table=backend returns rows whose first value is an opaque id', async () => {
  const r = await runKlickhaus(['query', BACKEND_SQL, '--table=backend']);
  is(r.error, null, 'query threw: ' + (r.error && r.error.message));
  ok(r.output, 'stdout is not JSON: ' + r.stdout.join('\n').slice(0, 80));
  is(r.output.data.length, 2);
  is(r.output.data[0].subsystem, 'SIDuP3HxleUgBDR3Gi8T24');
  is(r.output.data[0].c, 66600);
});

test('query flags are not sent to ClickHouse as SQL', async () => {
  const r = await runKlickhaus(['query', BACKEND_SQL, '--table=backend', '--range=1h']);
  is(r.requests.length, 1);
  ok(!r.requests[0].sql.includes('--table'), 'flag leaked into SQL: ' + r.requests[0].sql);
  ok(!r.requests[0].sql.includes('--range'), 'flag leaked into SQL: ' + r.requests[0].sql);
});

test('query with an empty result on a non-delivery table returns an empty data array', async () => {
  const sql = "SELECT `helix.ref` ref, subsystem, sum(weight) c FROM backend WHERE timestamp >= now() - INTERVAL 1 HOUR AND `helix.repo` = 'nope' GROUP BY ref, subsystem";
  const r = await runKlickhaus(['query', sql, '--table=backend']);
  is(r.error, null, 'query threw: ' + (r.error && r.error.message));
  ok(r.output, 'stdout is not JSON');
  is(r.output.data.length, 0);
});

test('query --file SQL ending in a -- comment still returns JSON', async () => {
  const sql = BACKEND_SQL + '\n-- top subsystems';
  const r = await runKlickhaus(['query', '--file=/q.sql'], { files: { [CONFIG_FILE]: SAVED, '/q.sql': sql } });
  is(r.error, null, 'query threw: ' + (r.error && r.error.message));
  ok(r.output, 'stdout is not JSON');
  is(r.output.data[0].subsystem, 'SIDuP3HxleUgBDR3Gi8T24');
});

test('piped SQL is used when only flags are passed', async () => {
  const r = await runKlickhaus(['query', '--table=backend'], { stdin: BACKEND_SQL });
  is(r.error, null, 'query threw: ' + (r.error && r.error.message));
  is(r.requests.length, 1);
  ok(r.requests[0].sql.startsWith('SELECT subsystem'), 'sent: ' + r.requests[0].sql);
});

test('every table returns JSON through query --table=', async () => {
  const tables = ['delivery', 'admin', 'backend', 'da', 'lambda_logs', 'lambda_facet_minutes', 'site_configs', 'profile_configs', 'releases'];
  for (const table of tables) {
    const rows = [{ id: 'unquoted-' + table + '-id', c: 1 }];
    const sql = 'SELECT id, count() c FROM ' + table + ' GROUP BY id LIMIT 1';
    const r = await runKlickhaus(['query', sql, '--table=' + table], { rows });
    is(r.error, null, table + ': ' + (r.error && r.error.message));
    ok(r.output, table + ': stdout is not JSON');
    is(r.output && r.output.data[0].id, 'unquoted-' + table + '-id', table);
  }
});

test('built-in commands still receive JSON', async () => {
  const rows = [{ host: 'example.com', total: '10', errors_5xx: '1', error_rate: '10' }];
  const r = await runKlickhaus(['errors', '--table=backend', '--range=15m'], { rows });
  is(r.error, null, 'errors threw: ' + (r.error && r.error.message));
  ok(r.output, 'stdout is not JSON');
  is(r.output.table, 'backend');
  is(r.output.by_host[0].host, 'example.com');
});

const STATUS_SQL = 'SELECT 1';

test('queries authenticate with X-ClickHouse-User/Key headers, not Basic auth', async () => {
  const r = await runKlickhaus(['query', STATUS_SQL]);
  is(r.error, null, 'query threw: ' + (r.error && r.error.message));
  const h = r.requests[0].headers;
  is(h['X-ClickHouse-User'], 'test-user');
  is(h['X-ClickHouse-Key'], 'test-secret');
  is(h.Authorization, undefined, 'a base64 Authorization header hides a vault placeholder');
});

test('KLICKHAUS_USER and KLICKHAUS_PASSWORD win over the config file', async () => {
  const env = { KLICKHAUS_USER: 'env-user', KLICKHAUS_PASSWORD: 'fnox_proxy_000000000000000000000000' };
  const r = await runKlickhaus(['query', STATUS_SQL], { env });
  is(r.error, null);
  is(r.requests[0].headers['X-ClickHouse-User'], 'env-user');
  is(r.requests[0].headers['X-ClickHouse-Key'], 'fnox_proxy_000000000000000000000000');
});

test('the config file is read from XDG_CONFIG_HOME when set', async () => {
  const files = { '/xdg/klickhaus/config.json': JSON.stringify({ user: 'xdg-user', password: 'p' }) };
  const r = await runKlickhaus(['query', STATUS_SQL], { files, env: { XDG_CONFIG_HOME: '/xdg' } });
  is(r.error, null, r.stderr.join('\n'));
  is(r.requests[0].headers['X-ClickHouse-User'], 'xdg-user');
});

test('tab credentials are used for the run and not written to disk', async () => {
  const r = await runKlickhaus(['status'], { files: {}, tab: { user: 'tab-user', password: 'tab-pw' }, rows: [{ total_requests: '1', cnt_4xx: '0', cnt_5xx: '0', rate_4xx: '0', rate_5xx: '0' }] });
  is(r.error, null, 'status threw: ' + (r.error && r.error.message));
  is(r.requests.length, 2);
  for (const q of r.requests) is(q.headers['X-ClickHouse-User'], 'tab-user');
  is(r.writes.length, 0, 'tab password persisted');
  is(r.stderr.filter((l) => l.includes('open klickhaus.aemstatus.net tab')).length, 1, 'source reported once');
});

test('no credentials anywhere exits 1 and sends nothing', async () => {
  const r = await runKlickhaus(['status'], { files: {} });
  is(r.error && r.error.exitCode, 1);
  is(r.requests.length, 0);
  ok(r.stderr.join('\n').includes('Not logged in'));
});

test('login --from-tab saves the config file with mode 0600', async () => {
  const r = await runKlickhaus(['login', '--from-tab'], { files: {}, tab: { user: 'tab-user', password: 'tab-pw' } });
  is(r.error, null, 'login threw: ' + (r.error && r.error.message));
  is(r.writes.length, 1);
  is(r.writes[0].path, CONFIG_FILE);
  is(r.writes[0].mode, 0o600);
  const saved = JSON.parse(r.writes[0].data);
  is(saved.user, 'tab-user');
  is(saved.password, 'tab-pw');
  is(saved.source, 'tab');
});

test('login --user with KLICKHAUS_PASSWORD saves the user and never the password', async () => {
  const env = { KLICKHAUS_PASSWORD: 'fnox_proxy_111111111111111111111111' };
  const r = await runKlickhaus(['login', '--user=sealed-user'], { files: {}, env });
  is(r.error, null, 'login threw: ' + (r.error && r.error.message));
  is(r.requests[0].headers['X-ClickHouse-Key'], 'fnox_proxy_111111111111111111111111');
  is(r.writes.length, 1);
  const saved = JSON.parse(r.writes[0].data);
  is(saved.user, 'sealed-user');
  is(Object.hasOwn(saved, 'password'), false, 'placeholder written to disk');
});

test('login with only --user and no KLICKHAUS_PASSWORD is a partial credential', async () => {
  const r = await runKlickhaus(['login', '--user=someone'], { files: {}, tab: { user: 'tab-user', password: 'tab-pw' } });
  is(r.error && r.error.exitCode, 1);
  is(r.requests.length, 0);
  is(r.writes.length, 0);
});

test('--help exits 0 without loading sliccy:browser', async () => {
  const r = await runKlickhaus(['--help']);
  is(r.error && r.error.exitCode, 0);
  ok(r.stdout.join('\n').includes('klickhaus — CDN incident investigation tool'));
  ok(!r.required.includes('sliccy:browser'), 'browser required for --help');
});
