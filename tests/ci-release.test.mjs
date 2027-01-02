import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';

const execFileAsync = promisify(execFile);
const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

test('ci.yml gates publish-latest behind node-tests, compat, and android-build-and-test with single contents:write', () => {
  const ciPath = path.join(REPO_ROOT, '.github/workflows/ci.yml');
  const yml = fs.readFileSync(ciPath, 'utf8');

  // Top-level read-only permissions and single contents: write across the whole workflow
  assert.match(yml, /^permissions:\s*\n\s+contents:\s*read\b/m);
  const writeMatches = yml.match(/contents:\s*write\b/g) || [];
  assert.equal(writeMatches.length, 1, 'expected exactly one contents: write permission block');

  // compat job checks out full history and runs check-compat.mjs
  assert.match(yml, /^  compat:\s*$/m);
  assert.match(yml, /fetch-depth:\s*0/);
  assert.match(yml, /node scripts\/check-compat\.mjs/);

  // gh release appears only inside publish-latest
  const publishIdx = yml.indexOf('\n  publish-latest:');
  assert.ok(publishIdx > 0, 'publish-latest job must exist');
  const beforePublish = yml.slice(0, publishIdx);
  const publishBlock = yml.slice(publishIdx);
  assert.equal(/gh release\b/.test(beforePublish), false, 'gh release must not run outside publish-latest');
  assert.match(publishBlock, /gh release create latest\b/);
  assert.match(publishBlock, /needs:\s*\[node-tests,\s*compat,\s*android-build-and-test\]/);
  assert.match(publishBlock, /permissions:\s*\n\s+contents:\s*write\b/);
  assert.equal(/always\(\)/.test(publishBlock), false, 'publish-latest must not use always()');
  assert.match(publishBlock, /GH_REPO:\s*\$\{\{\s*github\.repository\s*\}\}/);
  assert.match(publishBlock, /gh api "repos\/\$GITHUB_REPOSITORY\/commits\/main"/);
  assert.match(publishBlock, /--target "\$GITHUB_SHA"/);

  // P0 signed release APK + apksigner + aapt2 + paila-bridge.apk/app-debug.apk assets preserved
  assert.match(beforePublish, /PAILA_SIGNING_KEYSTORE_B64/);
  assert.match(beforePublish, /apksigner" verify/);
  assert.match(beforePublish, /aapt2" dump badging/);
  assert.match(publishBlock, /paila-bridge\.apk/);
  assert.match(publishBlock, /app-debug\.apk/);
});

test('scripts/release.sh --dry-run does not invoke gh or network even with failing gh in PATH', async (t) => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'paila-release-dry-'));
  t.after(() => fs.rmSync(tmpDir, { recursive: true, force: true }));

  const fakeBin = path.join(tmpDir, 'bin');
  fs.mkdirSync(fakeBin, { recursive: true });
  const fakeGh = path.join(fakeBin, 'gh');
  fs.writeFileSync(fakeGh, '#!/bin/sh\necho "gh should not be called during --dry-run" >&2\nexit 99\n', { mode: 0o755 });

  // Build an isolated clean git repo on main containing release.sh, compat.json, Compat.kt, and check-compat.mjs
  const repoDir = path.join(tmpDir, 'repo');
  fs.mkdirSync(path.join(repoDir, 'scripts'), { recursive: true });
  fs.mkdirSync(path.join(repoDir, 'brain', 'src'), { recursive: true });
  fs.mkdirSync(path.join(repoDir, 'android', 'bridge-core', 'src', 'main', 'kotlin', 'io', 'paila', 'bridge'), { recursive: true });

  fs.copyFileSync(path.join(REPO_ROOT, 'scripts', 'release.sh'), path.join(repoDir, 'scripts', 'release.sh'));
  fs.copyFileSync(path.join(REPO_ROOT, 'scripts', 'check-compat.mjs'), path.join(repoDir, 'scripts', 'check-compat.mjs'));
  fs.copyFileSync(path.join(REPO_ROOT, 'brain', 'src', 'compat.mjs'), path.join(repoDir, 'brain', 'src', 'compat.mjs'));
  fs.copyFileSync(path.join(REPO_ROOT, 'compat.json'), path.join(repoDir, 'compat.json'));
  fs.copyFileSync(
    path.join(REPO_ROOT, 'android/bridge-core/src/main/kotlin/io/paila/bridge/Compat.kt'),
    path.join(repoDir, 'android/bridge-core/src/main/kotlin/io/paila/bridge/Compat.kt')
  );
  fs.chmodSync(path.join(repoDir, 'scripts', 'release.sh'), 0o755);

  await execFileAsync('git', ['init', '-b', 'main', repoDir]);
  await execFileAsync('git', ['-C', repoDir, 'config', 'user.email', 'test@paila.ch']);
  await execFileAsync('git', ['-C', repoDir, 'config', 'user.name', 'PAILA Test']);
  await execFileAsync('git', ['-C', repoDir, 'add', '.']);
  await execFileAsync('git', ['-C', repoDir, 'commit', '-m', 'init']);

  const { stdout } = await execFileAsync(
    'bash',
    [path.join(repoDir, 'scripts', 'release.sh'), '--dry-run', '--skip-tests'],
    {
      cwd: repoDir,
      env: { ...process.env, PATH: `${fakeBin}:${process.env.PATH}` },
    }
  );
  assert.match(stdout, /DRY-RUN/);
  assert.match(stdout, /git push --atomic origin "HEAD:refs\/heads\/stable" "refs\/tags\/v0\.1\.1"/);
});
