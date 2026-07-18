#!/usr/bin/env node

import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { mkdtemp, mkdir, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SOURCE_EXTENSIONS = new Set(['.js', '.ts', '.tsx', '.vue']);
const SKIPPED_DIRECTORIES = new Set(['build', 'dist', 'generated', 'node_modules']);
const KNOWN_EXPOSED_TOKEN_HASHES = new Set(['b236fb1c0133fd120f3b9794ee0a2da246c974696fa773c94c297736557f00a9']);

function toRelativePath(reportRoot, filePath) {
  return path.relative(reportRoot, filePath).replaceAll('\\', '/');
}

function addFinding(findings, file, rule, line) {
  if (!findings.some(finding => finding.file === file && finding.rule === rule && finding.line === line)) {
    findings.push({ file, rule, line });
  }
}

function inspectSource(source, file, knownTokenHashes) {
  const findings = [];
  const lines = source.split(/\r?\n/u);

  lines.forEach((line, index) => {
    const lineNumber = index + 1;

    if (/\bapifoxtoken\b/iu.test(line)) {
      addFinding(findings, file, 'apifox-token-identifier', lineNumber);
    }

    const bearerConstant =
      /(?:(?:['"]?authorization['"]?)|(?:\[\s*['"]authorization['"]\s*\]))\s*(?::|=)\s*(['"`])bearer[ \t]+(?!\$\{)[^'"`\r\n$\\]+\1/giu;
    if (bearerConstant.test(line)) {
      addFinding(findings, file, 'hardcoded-authorization-bearer', lineNumber);
    }

    const stringLiteral = /(['"`])([^'"`\r\n]*)\1/gu;
    for (const match of line.matchAll(stringLiteral)) {
      const digest = createHash('sha256').update(match[2]).digest('hex');
      if (knownTokenHashes.has(digest)) {
        addFinding(findings, file, 'known-exposed-token', lineNumber);
      }
    }
  });

  return findings;
}

async function scanSourceTree(sourceRoot, options = {}) {
  const reportRoot = options.reportRoot ?? path.dirname(sourceRoot);
  const knownTokenHashes = options.knownTokenHashes ?? KNOWN_EXPOSED_TOKEN_HASHES;
  const findings = [];

  async function visit(directory) {
    let entries;

    try {
      entries = await readdir(directory, { withFileTypes: true });
    } catch {
      addFinding(findings, toRelativePath(reportRoot, directory), 'read-error', 1);
      return;
    }

    for (const entry of entries) {
      const entryPath = path.join(directory, entry.name);

      if (entry.isDirectory()) {
        if (!SKIPPED_DIRECTORIES.has(entry.name.toLowerCase())) {
          await visit(entryPath);
        }
        continue;
      }

      if (!entry.isFile() || !SOURCE_EXTENSIONS.has(path.extname(entry.name).toLowerCase())) {
        continue;
      }

      const relativeFile = toRelativePath(reportRoot, entryPath);
      try {
        const source = await readFile(entryPath, 'utf8');
        findings.push(...inspectSource(source, relativeFile, knownTokenHashes));
      } catch {
        addFinding(findings, relativeFile, 'read-error', 1);
      }
    }
  }

  await visit(sourceRoot);
  return findings.sort((left, right) =>
    left.file.localeCompare(right.file) || left.line - right.line || left.rule.localeCompare(right.rule)
  );
}

async function runSelfTest() {
  const temporaryRoot = await mkdtemp(path.join(tmpdir(), 'browser-secret-check-'));
  const sourceRoot = path.join(temporaryRoot, 'src');
  const fakeKnownSecret = 'FAKE-KNOWN-LEAKED-TOKEN';

  try {
    await mkdir(path.join(sourceRoot, 'nested'), { recursive: true });
    await writeFile(path.join(sourceRoot, 'identifier.ts'), "const headers = { APIFOXTOKEN: 'fake-value' };\n");
    await writeFile(path.join(sourceRoot, 'known.js'), `const credential = '${fakeKnownSecret}';\n`);
    await writeFile(
      path.join(sourceRoot, 'nested', 'bearer.vue'),
      "<script>const headers = { Authorization: 'Bearer FAKE-BEARER-CREDENTIAL' };</script>\n"
    );
    await writeFile(
      path.join(sourceRoot, 'dynamic.ts'),
      'const headers = { Authorization: `Bearer ${sessionToken}` };\n'
    );

    const findings = await scanSourceTree(sourceRoot, {
      knownTokenHashes: new Set([createHash('sha256').update(fakeKnownSecret).digest('hex')]),
      reportRoot: temporaryRoot
    });

    assert.deepEqual(
      findings.map(finding => finding.rule).sort(),
      ['apifox-token-identifier', 'hardcoded-authorization-bearer', 'known-exposed-token']
    );
    assert.equal(findings.some(finding => finding.file.endsWith('dynamic.ts')), false);
  } finally {
    await rm(temporaryRoot, { recursive: true, force: true });
  }
}

if (process.argv.includes('--self-test')) {
  await runSelfTest();
  console.log('Browser secret scanner self-test passed.');
} else {
  const scriptDirectory = path.dirname(fileURLToPath(import.meta.url));
  const frontendRoot = path.resolve(scriptDirectory, '..');
  const findings = await scanSourceTree(path.join(frontendRoot, 'src'), { reportRoot: frontendRoot });

  if (findings.length > 0) {
    console.error('Browser secret check failed:');
    for (const finding of findings) {
      console.error(`${finding.file}:${finding.line} [${finding.rule}]`);
    }
    process.exitCode = 1;
  } else {
    console.log('Browser secret check passed.');
  }
}
