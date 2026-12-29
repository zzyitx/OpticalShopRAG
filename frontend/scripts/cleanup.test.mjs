import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import process from 'node:process';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

const tsx = createRequire(import.meta.url).resolve('tsx/cli');
const cli = fileURLToPath(new URL('../packages/scripts/bin.ts', import.meta.url));

function runCleanup(t, ...args) {
  // 仅在独立临时目录执行真实 CLI。默认目标也放入样本，避免参数失效时误删工作区依赖。
  const cwd = mkdtempSync(join(tmpdir(), 'paismart-cleanup-'));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  for (const dir of ['first', 'second', 'dist']) mkdirSync(join(cwd, dir));
  writeFileSync(join(cwd, 'pnpm-lock.yaml'), 'fixture');
  const result = spawnSync(process.execPath, [tsx, cli, 'cleanup', ...args], { cwd, encoding: 'utf8' });
  const exists = name => existsSync(join(cwd, name));
  return { exists, result };
}

test('长选项只清理指定目录', t => {
  const { exists, result } = runCleanup(t, '--cleanupDir', 'first');
  assert.equal(result.status, 0, result.stderr);
  assert.equal(exists('first'), false);
  assert.ok(exists('second') && exists('dist') && exists('pnpm-lock.yaml'));
});

test('短选项支持以逗号分隔的多个目标', t => {
  const { exists, result } = runCleanup(t, '-c', 'first, second');
  assert.equal(result.status, 0, result.stderr);
  assert.equal(exists('first') || exists('second'), false);
  assert.ok(exists('dist') && exists('pnpm-lock.yaml'));
});

test('显式空参数必须失败并保留默认清理目标', t => {
  const { exists, result } = runCleanup(t, '--cleanupDir', ' , ');
  assert.notEqual(result.status, 0);
  assert.ok(exists('dist') && exists('pnpm-lock.yaml'));
});
