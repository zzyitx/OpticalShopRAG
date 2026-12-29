#!/usr/bin/env node

import assert from 'node:assert/strict';
import { Buffer } from 'node:buffer';
import { execFile } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdir, mkdtemp, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';
import { TextDecoder, promisify } from 'node:util';

const SOURCE_EXTENSIONS = new Set(['.js', '.ts', '.tsx', '.vue']);
const SKIPPED_DIRECTORIES = new Set(['build', 'dist', 'generated', 'node_modules']);
const MAX_TRACKED_FILE_SIZE = 64 * 1024 * 1024;
const ROLLING_HASH_BASE = 257;
const UINT32_MODULUS = 2 ** 32;
const KNOWN_EXPOSED_TOKENS = [
  {
    hash: 'b236fb1c0133fd120f3b9794ee0a2da246c974696fa773c94c297736557f00a9',
    length: 21,
    rollingHash: 4069370570
  }
];
const KNOWN_EXPOSED_TOKEN_HASHES = new Set(KNOWN_EXPOSED_TOKENS.map(token => token.hash));
const execFileAsync = promisify(execFile);

function toRelativePath(reportRoot, filePath) {
  return path.relative(reportRoot, filePath).replaceAll('\\', '/');
}

function addFinding(findings, { file, rule, line }) {
  if (!findings.some(finding => finding.file === file && finding.rule === rule && finding.line === line)) {
    findings.push({ file, rule, line });
  }
}

function toUnsigned32(value) {
  return ((value % UINT32_MODULUS) + UINT32_MODULUS) % UINT32_MODULUS;
}

function calculateRollingHash(buffer) {
  let hash = 0;
  for (const byte of buffer) {
    hash = toUnsigned32(Math.imul(hash, ROLLING_HASH_BASE) + byte);
  }
  return hash;
}

async function forEachSequential(items, callback) {
  await items.reduce((previous, item) => previous.then(() => callback(item)), Promise.resolve());
}

function matchesKnownToken({ buffer, token, offset, rollingHash }) {
  if (token.rollingHash !== undefined && rollingHash !== token.rollingHash) {
    return false;
  }
  const digest = createHash('sha256')
    .update(buffer.subarray(offset, offset + token.length))
    .digest('hex');
  return digest === token.hash;
}

function findRawTokenOffsets(content, knownTokens) {
  const buffer = Buffer.isBuffer(content) ? content : Buffer.from(content);
  const offsets = [];

  for (const token of knownTokens) {
    if (buffer.length >= token.length) {
      let rollingHash = calculateRollingHash(buffer.subarray(0, token.length));
      let leadingPower = 1;
      for (let index = 1; index < token.length; index += 1) {
        leadingPower = toUnsigned32(Math.imul(leadingPower, ROLLING_HASH_BASE));
      }

      for (let offset = 0; offset <= buffer.length - token.length; offset += 1) {
        if (matchesKnownToken({ buffer, token, offset, rollingHash })) {
          offsets.push(offset);
        }

        if (offset < buffer.length - token.length) {
          rollingHash = toUnsigned32(rollingHash - Math.imul(buffer[offset], leadingPower));
          rollingHash = toUnsigned32(Math.imul(rollingHash, ROLLING_HASH_BASE) + buffer[offset + token.length]);
        }
      }
    }
  }

  return [...new Set(offsets)].sort((left, right) => left - right);
}

function byteOffsetToLine(buffer, offset) {
  let line = 1;
  for (let index = 0; index < offset; index += 1) {
    if (buffer[index] === 10) {
      line += 1;
    }
  }
  return line;
}

function textOffsetToLine(source, offset) {
  let line = 1;
  for (let index = 0; index < offset; index += 1) {
    if (source[index] === '\n') {
      line += 1;
    }
  }
  return line;
}

function decodeCommonText(buffer) {
  if (buffer.includes(0)) {
    return null;
  }

  try {
    return new TextDecoder('utf-8', { fatal: true }).decode(buffer);
  } catch {
    return null;
  }
}

function decodeJsString(raw) {
  return raw
    .replace(/\\(?:\r?\n)/gu, '')
    .replace(/\\x([0-9a-f]{2})/giu, (_, hex) => String.fromCharCode(Number.parseInt(hex, 16)))
    .replace(/\\u([0-9a-f]{4})/giu, (_, hex) => String.fromCharCode(Number.parseInt(hex, 16)))
    .replace(/\\n/gu, '\n')
    .replace(/\\r/gu, '\r')
    .replace(/\\t/gu, '\t')
    .replace(/\\(['"\\])/gu, '$1');
}

function inspectEncodedTokenOccurrences(source, file, knownTokens) {
  const findings = [];

  for (const match of source.matchAll(/[A-Za-z0-9+/]{16,}={0,2}/gu)) {
    if (findRawTokenOffsets(Buffer.from(match[0], 'base64'), knownTokens).length > 0) {
      addFinding(findings, { file, rule: 'known-exposed-token', line: textOffsetToLine(source, match.index) });
    }
  }

  for (const match of source.matchAll(/(?:%[0-9a-f]{2}){4,}/giu)) {
    const decoded = Buffer.from(match[0].match(/[0-9a-f]{2}/giu).map(hex => Number.parseInt(hex, 16)));
    if (findRawTokenOffsets(decoded, knownTokens).length > 0) {
      addFinding(findings, { file, rule: 'known-exposed-token', line: textOffsetToLine(source, match.index) });
    }
  }

  const literals = [...source.matchAll(/(['"])((?:\\.|(?!\1)[^\\\r\n])*)\1/gu)];
  let sequence = '';
  let sequenceStart = 0;
  let sequenceLength = 0;
  let previousEnd = -1;

  for (const literal of literals) {
    const separator = previousEnd < 0 ? '' : source.slice(previousEnd, literal.index);
    if (previousEnd >= 0 && /^\s*(?:\+\s*)?$/u.test(separator)) {
      sequence += decodeJsString(literal[2]);
      sequenceLength += 1;
    } else {
      sequence = decodeJsString(literal[2]);
      sequenceStart = literal.index;
      sequenceLength = 1;
    }

    if (sequenceLength >= 2 && findRawTokenOffsets(Buffer.from(sequence), knownTokens).length > 0) {
      addFinding(findings, { file, rule: 'known-exposed-token', line: textOffsetToLine(source, sequenceStart) });
    }
    previousEnd = literal.index + literal[0].length;
  }

  return findings;
}

function pathContainsKnownToken(file, knownTokens) {
  const buffer = Buffer.from(file);
  if (findRawTokenOffsets(buffer, knownTokens).length > 0) {
    return true;
  }
  return inspectEncodedTokenOccurrences(file, file, knownTokens).length > 0;
}

function formatFinding(finding, knownTokens = KNOWN_EXPOSED_TOKENS) {
  const hasControlCharacter = [...finding.file].some(character => {
    const codePoint = character.codePointAt(0);
    return codePoint !== undefined && (codePoint <= 0x1f || codePoint === 0x7f);
  });
  const unsafePath = hasControlCharacter || pathContainsKnownToken(finding.file, knownTokens);
  const safeFile = unsafePath
    ? `[redacted-path:${createHash('sha256').update(finding.file).digest('hex').slice(0, 12)}]`
    : finding.file;
  return `${safeFile}:${finding.line} [${finding.rule}]`;
}

function inspectSource(source, file, knownTokenHashes) {
  const findings = [];
  const lines = source.split(/\r?\n/u);

  lines.forEach((line, index) => {
    const lineNumber = index + 1;

    if (/\bapifoxtoken\b/iu.test(line)) {
      addFinding(findings, { file, rule: 'apifox-token-identifier', line: lineNumber });
    }

    const bearerConstant =
      /(?:(?:['"]?authorization['"]?)|(?:\[\s*['"]authorization['"]\s*\]))\s*(?::|=)\s*(['"`])bearer[ \t]+(?!\$\{)[^'"`\r\n$\\]+\1/giu;
    if (bearerConstant.test(line)) {
      addFinding(findings, { file, rule: 'hardcoded-authorization-bearer', line: lineNumber });
    }

    const stringLiteral = /(['"`])([^'"`\r\n]*)\1/gu;
    for (const match of line.matchAll(stringLiteral)) {
      const digest = createHash('sha256').update(match[2]).digest('hex');
      if (knownTokenHashes.has(digest)) {
        addFinding(findings, { file, rule: 'known-exposed-token', line: lineNumber });
      }
    }
  });

  return findings;
}

function inspectKnownTokenOccurrences(content, file, knownTokens) {
  const findings = [];
  const buffer = Buffer.isBuffer(content) ? content : Buffer.from(content);

  for (const offset of findRawTokenOffsets(buffer, knownTokens)) {
    addFinding(findings, { file, rule: 'known-exposed-token', line: byteOffsetToLine(buffer, offset) });
  }

  const source = decodeCommonText(buffer);
  if (source !== null) {
    findings.push(...inspectEncodedTokenOccurrences(source, file, knownTokens));
  }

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
      addFinding(findings, { file: toRelativePath(reportRoot, directory), rule: 'read-error', line: 1 });
      return;
    }

    await forEachSequential(entries, async entry => {
      const entryPath = path.join(directory, entry.name);

      if (entry.isDirectory()) {
        if (!SKIPPED_DIRECTORIES.has(entry.name.toLowerCase())) {
          await visit(entryPath);
        }
      } else if (entry.isFile() && SOURCE_EXTENSIONS.has(path.extname(entry.name).toLowerCase())) {
        const relativeFile = toRelativePath(reportRoot, entryPath);
        try {
          const source = await readFile(entryPath, 'utf8');
          findings.push(...inspectSource(source, relativeFile, knownTokenHashes));
        } catch {
          addFinding(findings, { file: relativeFile, rule: 'read-error', line: 1 });
        }
      }
    });
  }

  await visit(sourceRoot);
  return findings.sort(
    (left, right) =>
      left.file.localeCompare(right.file) || left.line - right.line || left.rule.localeCompare(right.rule)
  );
}

async function listGitTrackedFiles(repositoryRoot) {
  const { stdout } = await execFileAsync('git', ['ls-files', '-z'], {
    cwd: repositoryRoot,
    encoding: 'buffer',
    maxBuffer: 16 * 1024 * 1024,
    windowsHide: true
  });
  return stdout.toString('utf8').split('\0').filter(Boolean);
}

async function readIndexBlob(repositoryRoot, trackedFile, maxBuffer) {
  // 工作树删除尚未暂存时，检查 Git 索引原文。读取失败或超出大小限制仍然阻断检查。
  const { stdout } = await execFileAsync('git', ['cat-file', 'blob', `:${trackedFile}`], {
    cwd: repositoryRoot,
    encoding: 'buffer',
    windowsHide: true,
    maxBuffer
  });
  return stdout;
}

async function scanTrackedRepository(repositoryRoot, options = {}) {
  const knownTokens = options.knownTokens ?? KNOWN_EXPOSED_TOKENS;
  const listTrackedFiles = options.listTrackedFiles ?? listGitTrackedFiles;
  const statTrackedFile = options.statTrackedFile ?? stat;
  const readTrackedFile = options.readTrackedFile ?? readFile;
  const maxTrackedFileSize = options.maxTrackedFileSize ?? MAX_TRACKED_FILE_SIZE;
  const findings = [];
  let trackedFiles;

  try {
    trackedFiles = await listTrackedFiles(repositoryRoot);
  } catch {
    return [{ file: '.', rule: 'tracked-list-error', line: 1 }];
  }

  await forEachSequential(trackedFiles, async trackedFile => {
    const filePath = path.join(repositoryRoot, trackedFile);
    const reportFile = trackedFile.replaceAll('\\', '/');

    if (pathContainsKnownToken(trackedFile, knownTokens)) {
      addFinding(findings, { file: reportFile, rule: 'known-exposed-token', line: 1 });
    }

    try {
      const fileStat = await statTrackedFile(filePath).catch(error => {
        if (error.code === 'ENOENT') return null;
        throw error;
      });
      if (!fileStat) {
        const indexed = await readIndexBlob(repositoryRoot, trackedFile, maxTrackedFileSize);
        findings.push(...inspectKnownTokenOccurrences(indexed, reportFile, knownTokens));
      } else if (!fileStat.isFile() || fileStat.size > maxTrackedFileSize) {
        addFinding(findings, { file: reportFile, rule: 'scan-error', line: 1 });
      } else {
        const content = await readTrackedFile(filePath);
        findings.push(...inspectKnownTokenOccurrences(content, reportFile, knownTokens));
      }
    } catch {
      addFinding(findings, { file: reportFile, rule: 'read-error', line: 1 });
    }
  });

  return findings.sort(
    (left, right) =>
      left.file.localeCompare(right.file) || left.line - right.line || left.rule.localeCompare(right.rule)
  );
}

async function runSelfTest() {
  const temporaryRoot = await mkdtemp(path.join(tmpdir(), 'browser-secret-check-'));
  const sourceRoot = path.join(temporaryRoot, 'src');
  const repositoryRoot = path.join(temporaryRoot, 'repository');
  const fakeKnownSecret = 'FAKE-KNOWN-LEAKED-TOKEN';
  const fakeKnownHash = createHash('sha256').update(fakeKnownSecret).digest('hex');
  const fakeKnownToken = {
    hash: fakeKnownHash,
    length: Buffer.byteLength(fakeKnownSecret),
    rollingHash: calculateRollingHash(Buffer.from(fakeKnownSecret))
  };
  const percentEncodedSecret = [...Buffer.from(fakeKnownSecret)]
    .map(byte => `%${byte.toString(16).padStart(2, '0')}`)
    .join('');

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
      ['const headers = { Authorization: `Bearer $', '{sessionToken}` };\n'].join('')
    );

    const findings = await scanSourceTree(sourceRoot, {
      knownTokenHashes: new Set([createHash('sha256').update(fakeKnownSecret).digest('hex')]),
      reportRoot: temporaryRoot
    });

    assert.deepEqual(findings.map(finding => finding.rule).sort(), [
      'apifox-token-identifier',
      'hardcoded-authorization-bearer',
      'known-exposed-token'
    ]);
    assert.equal(
      findings.some(finding => finding.file.endsWith('dynamic.ts')),
      false
    );

    await mkdir(path.join(repositoryRoot, 'docs'), { recursive: true });
    await writeFile(
      path.join(repositoryRoot, 'docs', '说明.md'),
      `${fakeKnownSecret}\napifoxToken: 'documentation-example'\nAuthorization: 'Bearer DOCUMENTATION-EXAMPLE'\n`
    );
    await writeFile(path.join(repositoryRoot, 'docs', 'base64.md'), Buffer.from(fakeKnownSecret).toString('base64'));
    await writeFile(path.join(repositoryRoot, 'docs', 'percent.md'), percentEncodedSecret);
    await writeFile(path.join(repositoryRoot, 'docs', 'concat.js'), "'FAKE-KNOWN-' +\n  'LEAKED-TOKEN'\n");
    await writeFile(path.join(repositoryRoot, 'docs', 'adjacent.js'), "'FAKE-KNOWN-'\n  'LEAKED-TOKEN'\n");
    await writeFile(
      path.join(repositoryRoot, 'docs', 'binary.bin'),
      Buffer.concat([Buffer.from([0, 1, 2]), Buffer.from(fakeKnownSecret), Buffer.from([0, 3])])
    );
    await execFileAsync('git', ['init', '--quiet'], { cwd: repositoryRoot });
    await execFileAsync('git', ['add', '--', 'docs'], { cwd: repositoryRoot });

    // 尚未暂存删除时，索引中的文件仍会进入下一次提交，必须能检出其中的敏感内容。
    await rm(path.join(repositoryRoot, 'docs', 'binary.bin'));
    const trackedFindings = await scanTrackedRepository(repositoryRoot, {
      knownTokens: [fakeKnownToken]
    });
    assert.equal(
      trackedFindings.every(finding => finding.rule === 'known-exposed-token'),
      true
    );
    assert.deepEqual(
      trackedFindings.map(finding => finding.file).sort(),
      [
        'docs/adjacent.js',
        'docs/base64.md',
        'docs/binary.bin',
        'docs/concat.js',
        'docs/percent.md',
        'docs/说明.md'
      ].sort()
    );

    const largeFileFindings = await scanTrackedRepository(repositoryRoot, {
      knownTokens: [fakeKnownToken],
      listTrackedFiles: async () => ['oversized.bin'],
      statTrackedFile: async () => ({ isFile: () => true, size: 5 }),
      readTrackedFile: async () => Buffer.alloc(5),
      maxTrackedFileSize: 4
    });
    assert.deepEqual(largeFileFindings, [{ file: 'oversized.bin', rule: 'scan-error', line: 1 }]);

    const readFailureFindings = await scanTrackedRepository(repositoryRoot, {
      listTrackedFiles: async () => ['unreadable.bin'],
      statTrackedFile: async () => ({ isFile: () => true, size: 1 }),
      readTrackedFile: async () => {
        throw new Error('simulated read failure');
      }
    });
    assert.deepEqual(readFailureFindings, [{ file: 'unreadable.bin', rule: 'read-error', line: 1 }]);

    const missingFindings = await scanTrackedRepository(repositoryRoot, {
      listTrackedFiles: async () => ['absent.bin']
    });
    assert.deepEqual(missingFindings, [{ file: 'absent.bin', rule: 'read-error', line: 1 }]);

    const gitFailureFindings = await scanTrackedRepository(repositoryRoot, {
      listTrackedFiles: async () => {
        throw new Error('simulated git failure');
      }
    });
    assert.deepEqual(gitFailureFindings, [{ file: '.', rule: 'tracked-list-error', line: 1 }]);

    const rawPathOutput = formatFinding({ file: `docs/${fakeKnownSecret}.md`, rule: 'read-error', line: 1 }, [
      fakeKnownToken
    ]);
    assert.equal(rawPathOutput.includes(fakeKnownSecret), false);
    const encodedPathOutput = formatFinding({ file: `docs/${percentEncodedSecret}.md`, rule: 'read-error', line: 1 }, [
      fakeKnownToken
    ]);
    assert.equal(encodedPathOutput.includes(percentEncodedSecret), false);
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
    addFinding(findings, finding);
  }
  findings.sort(
    (left, right) =>
      left.file.localeCompare(right.file) || left.line - right.line || left.rule.localeCompare(right.rule)
  );

  if (findings.length > 0) {
    console.error('Browser secret check failed:');
    for (const finding of findings) {
      console.error(formatFinding(finding));
    }
    process.exitCode = 1;
  } else {
    console.log('Browser secret check passed.');
  }
}
