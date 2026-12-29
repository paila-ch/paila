import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { checkShell, checkToolCall, isSecretPath, parseCommands, registerToolGuard } from '../brain/src/tool-guard.mjs';
import { PailaDevOpsService } from '../brain/src/devops-service.mjs';

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const HOOK = path.join(REPO_ROOT, 'brain/src/tool-guard-hook.mjs');
const rule = (cmd) => checkShell(cmd)?.rule ?? null;

function withTmp(fn) {
  return async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-guard-'));
    try {
      await fn(dir);
    } finally {
      fs.rmSync(dir, { recursive: true, force: true });
    }
  };
}

test('isSecretPath knows PAILA credential files', () => {
  for (const f of ['.env', '~/.paila/paila.env', 'state/google-oauth-client.json', 'google-account.json', 'llm.json', 'telegram.json',
    '.ssh/id_tolino_fwd', 'antigravity-oauth-token', 'antigravity-oauth-token-unified.bak-x', '/proc/self/environ', 'paila-signing.jks']) {
    assert.equal(isSecretPath(f), true, f);
  }
  for (const f of ['paila.env.example', 'id_tolino_fwd.pub', 'orders.json', 'environment.md', 'brain.log', '', undefined]) {
    assert.equal(isSecretPath(f), false, String(f));
  }
});

test('flags commands that print secrets', () => {
  for (const cmd of ['cat ~/.paila/paila.env', 'cd ~/.paila && head -3 paila.env', 'grep TOKEN paila.env', 'cat paila.env | grep TOKEN',
    'jq . state/llm.json', 'cat < paila.env', 'sh -c "cat paila.env"', 'cat paila.env 2>&1', "tr '\\0' '\\n' < x; cat /proc/self/environ"]) {
    assert.equal(rule(cmd), 'secret-read', cmd);
  }
  for (const cmd of ['env', 'printenv', 'env | sort', 'env | grep PAILA', 'printenv PAILA_BRIDGE_TOKEN', 'export -p', 'set', 'echo $PAILA_TELEGRAM_BOT_TOKEN', 'echo "x ${PAILA_GEMINI_API_KEY}"']) {
    assert.equal(rule(cmd), 'env-dump', cmd);
  }
});

test('leaves normal use alone', () => {
  for (const cmd of ['node --env-file=paila.env x.mjs', '. ~/.paila/paila.env', "grep -oE '^[A-Z_]+=' paila.env", 'grep -c TOKEN paila.env', 'cp paila.env paila.env.bak',
    'T=$(grep TOKEN paila.env) node x.mjs', 'env FOO=1 node x.mjs', 'env > /dev/null', 'printenv HOME', 'export A=1', 'set -e', "env | sed 's/=.*//'", 'echo $HOME', "echo '# env'",
    'cat state/orders.json', 'ls -la ~/.paila', "cat > a.txt <<'EOF'\ncat paila.env\nEOF", 'curl -H "Authorization: Bearer $PAILA_BRIDGE_TOKEN" http://127.0.0.1:8765/']) {
    assert.equal(rule(cmd), null, cmd);
  }
  for (const s of ["'", '"', '$(', '`', '<<', 'cat <<E\nx', '>', '\\']) assert.doesNotThrow(() => parseCommands(s));
});

test('checkToolCall reads agy payloads', () => {
  assert.equal(checkToolCall({ toolCall: { name: 'read_file', args: { Path: '/h/.paila/paila.env' } } }).rule, 'secret-read');
  assert.equal(checkToolCall({ toolCall: { name: 'run_command', args: { CommandLine: 'env' } } }).rule, 'env-dump');
  assert.equal(checkToolCall({ toolCall: { name: 'write_file', args: { Path: 'paila.env' } } }), null);
  assert.equal(checkToolCall({}), null);
});

test('hook logs by default without the command text, blocks on request, and fails open', withTmp((dir) => {
  const run = (input) => spawnSync(process.execPath, [HOOK], { input, encoding: 'utf8', env: { ...process.env, PAILA_STATE_DIR: dir } });
  const call = JSON.stringify({ conversationId: 'c1', toolCall: { name: 'run_command', args: { CommandLine: 'PW=hunter2 cat paila.env' } } });
  const log = path.join(dir, 'tool-guard.jsonl');

  let r = run(call);
  assert.deepEqual([r.status, r.stdout], [0, '']);
  const logged = fs.readFileSync(log, 'utf8');
  assert.deepEqual({ ...JSON.parse(logged), at: 0 }, { at: 0, mode: 'log', rule: 'secret-read', detail: 'cat paila.env', conversation: 'c1' });
  assert.equal(logged.includes('hunter2'), false);
  assert.equal(fs.statSync(log).mode & 0o777, 0o600);

  fs.writeFileSync(path.join(dir, 'tool-guard.json'), '{"mode":"block"}');
  assert.equal(JSON.parse(run(call).stdout).decision, 'deny');
  r = run('not json');
  assert.deepEqual([r.status, r.stdout], [0, '']);

  fs.writeFileSync(path.join(dir, 'tool-guard.json'), '{"mode":"off"}');
  assert.equal(run(call).stdout, '');
  assert.equal(fs.readFileSync(log, 'utf8').trim().split('\n').length, 2);
}));

test('registerToolGuard merges, is idempotent, keeps enabled:false, and never clobbers', withTmp((dir) => {
  const hooksPath = path.join(dir, 'cfg', 'hooks.json');
  const opts = { hooksPath, hookScript: HOOK, nodeBin: "/o'dd/node" };
  assert.equal(registerToolGuard(opts), true);
  assert.equal(registerToolGuard(opts), false);
  let doc = JSON.parse(fs.readFileSync(hooksPath, 'utf8'));
  assert.equal(doc['paila-tool-guard'].PreToolUse[0].hooks[0].command, `'/o'\\''dd/node' '${HOOK}'`);

  fs.writeFileSync(hooksPath, JSON.stringify({ mine: { Stop: [] }, 'paila-tool-guard': { enabled: false } }));
  assert.equal(registerToolGuard(opts), true);
  doc = JSON.parse(fs.readFileSync(hooksPath, 'utf8'));
  assert.deepEqual(doc.mine, { Stop: [] });
  assert.equal(doc['paila-tool-guard'].enabled, false);

  fs.writeFileSync(hooksPath, '{broken');
  assert.throws(() => registerToolGuard(opts));
  const r = spawnSync(process.execPath, [HOOK, '--install', hooksPath], { encoding: 'utf8' });
  assert.equal(r.status, 0);
  assert.match(r.stderr, /untouched/);
  assert.equal(fs.readFileSync(hooksPath, 'utf8'), '{broken');
  assert.equal(registerToolGuard({ ...opts, hookScript: path.join(dir, 'missing.mjs') }), false);
}));

test('DevOps check registers the guard on phones installed earlier', withTmp(async (dir) => {
  const devops = new PailaDevOpsService({
    stateDir: path.join(dir, 'state'),
    repoRoot: REPO_ROOT,
    mcpConfigPath: path.join(dir, 'cfg', 'mcp_config.json'),
    execFn: async () => ({ stdout: '', stderr: '' }),
    upgradeManager: { checkAndUpgrade: async () => ({}), getStatus: () => ({}), markVerified: () => {} },
  });
  const first = await devops.runCheck({ applyUpdates: false });
  assert.ok(first.actions.some((a) => a.includes('tool guard')), JSON.stringify(first));
  assert.ok(JSON.parse(fs.readFileSync(path.join(dir, 'cfg', 'hooks.json'), 'utf8'))['paila-tool-guard']);
}));
