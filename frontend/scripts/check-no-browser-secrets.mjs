#!/usr/bin/env node

import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdtemp, mkdir, readdir, readFile, rm, stat, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const SOURCE_EXTENSIONS = new Set(['.js', '.ts', '.tsx', '.vue']);
const SKIPPED_DIRECTORIES = new Set(['build', 'dist', 'generated', 'node_modules']);
const BINARY_EXTENSIONS = new Set([
  '.7z', '.avi', '.bmp', '.class', '.doc', '.docx', '.eot', '.exe', '.gif', '.gz', '.ico', '.jar', '.jpeg',
  '.jpg', '.mov', '.mp3', '.mp4', '.otf', '.pdf', '.png', '.tar', '.ttf', '.webm', '.webp', '.woff', '.woff2',
  '.xls', '.xlsx', '.zip'
]);
const MAX_TRACKED_FILE_SIZE = 5 * 1024 * 1024;
const KNOWN_EXPOSED_TOKENS = [
  { hash: 'b236fb1c0133fd120f3b9794ee0a2da246c974696fa773c94c297736557f00a9', length: 21 }
];
const KNOWN_EXPOSED_TOKEN_HASHES = new Set(KNOWN_EXPOSED_TOKENS.map(token => token.hash));
const execFileAsync = promisify(execFile);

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

function inspectKnownTokenOccurrences(source, file, knownTokens) {
  const findings = [];
  const candidatePattern = /[A-Za-z0-9._~+/=:-]+/gu;

  source.split(/\r?\n/u).forEach((line, index) => {
    for (const candidate of line.matchAll(candidatePattern)) {
      for (const token of knownTokens) {
        if (candidate[0].length < token.length) {
          continue;
        }

        for (let offset = 0; offset <= candidate[0].length - token.length; offset += 1) {
          const value = candidate[0].slice(offset, offset + token.length);
          if (createHash('sha256').update(value).digest('hex') === token.hash) {
            addFinding(findings, file, 'known-exposed-token', index + 1);
          }
        }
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

async function scanTrackedRepository(repositoryRoot, options = {}) {
  const knownTokens = options.knownTokens ?? KNOWN_EXPOSED_TOKENS;
  const findings = [];
  let trackedFiles;

  try {
    const { stdout } = await execFileAsync('git', ['ls-files', '-z'], {
      cwd: repositoryRoot,
      encoding: 'buffer',
      maxBuffer: 16 * 1024 * 1024,
      windowsHide: true
    });
    trackedFiles = stdout.toString('utf8').split('\0').filter(Boolean);
  } catch {
    return [{ file: '.', rule: 'tracked-list-error', line: 1 }];
  }

  for (const trackedFile of trackedFiles) {
    const filePath = path.join(repositoryRoot, trackedFile);

    if (BINARY_EXTENSIONS.has(path.extname(trackedFile).toLowerCase())) {
      continue;
    }

    try {
      const fileStat = await stat(filePath);
      if (!fileStat.isFile() || fileStat.size > MAX_TRACKED_FILE_SIZE) {
        continue;
      }

      const content = await readFile(filePath);
      if (content.subarray(0, 8192).includes(0)) {
        continue;
      }

      findings.push(...inspectKnownTokenOccurrences(content.toString('utf8'), trackedFile.replaceAll('\\', '/'), knownTokens));
    } catch {
      addFinding(findings, trackedFile.replaceAll('\\', '/'), 'read-error', 1);
    }
  }

  return findings.sort((left, right) =>
    left.file.localeCompare(right.file) || left.line - right.line || left.rule.localeCompare(right.rule)
  );
}

async function runSelfTest() {
  const temporaryRoot = await mkdtemp(path.join(tmpdir(), 'browser-secret-check-'));
  const sourceRoot = path.join(temporaryRoot, 'src');
  const repositoryRoot = path.join(temporaryRoot, 'repository');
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

    await mkdir(path.join(repositoryRoot, 'docs'), { recursive: true });
    await writeFile(
      path.join(repositoryRoot, 'docs', '说明.md'),
      `${fakeKnownSecret}\napifoxToken: 'documentation-example'\nAuthorization: 'Bearer DOCUMENTATION-EXAMPLE'\n`
    );
    await execFileAsync('git', ['init', '--quiet'], { cwd: repositoryRoot });
    await execFileAsync('git', ['add', '--', 'docs/说明.md'], { cwd: repositoryRoot });

    const trackedFindings = await scanTrackedRepository(repositoryRoot, {
      knownTokens: [{ hash: createHash('sha256').update(fakeKnownSecret).digest('hex'), length: fakeKnownSecret.length }]
    });
    assert.deepEqual(trackedFindings, [
      { file: 'docs/说明.md', rule: 'known-exposed-token', line: 1 }
    ]);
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
  const repositoryRoot = path.resolve(frontendRoot, '..');
  const sourceFindings = await scanSourceTree(path.join(frontendRoot, 'src'), { reportRoot: repositoryRoot });
  const trackedFindings = await scanTrackedRepository(repositoryRoot);
  const findings = [];
  for (const finding of [...sourceFindings, ...trackedFindings]) {
    addFinding(findings, finding.file, finding.rule, finding.line);
  }
  findings.sort((left, right) =>
    left.file.localeCompare(right.file) || left.line - right.line || left.rule.localeCompare(right.rule)
  );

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
