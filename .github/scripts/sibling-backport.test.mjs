import { describe, expect, test } from 'bun:test';
import { spawnSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  HARDENED_GIT_ARGS,
  applyValidatedFileOps,
  buildBackportPrompt,
  buildCodexEnv,
  buildCodexExecArgs,
  buildCursorCommitMessage,
  buildGitAuthArgs,
  buildOpenBackportPrListArgs,
  buildPrBody,
  buildSyncBranchNames,
  buildVerificationEnv,
  collectBundleFileOps,
  collectPeerCommits,
  collectRelevantDiff,
  createIsolatedStageRepo,
  filterCandidateCommits,
  getModifiedPaths,
  getStagedDiffPaths,
  isRelevantSourcePath,
  matchOpenBackportPr,
  parseAgentOutcome,
  parseGitLog,
  publishActionBundle,
  redactSecrets,
  resetWorkingTree,
  revertDisallowedEdits,
  revertPath,
  sanitizeProtectedPackageJson,
  scrubRepoGitCredentials,
  shouldAdvanceSourceCursor,
  shouldOpenAsDraft,
  slugifyPeerRepo,
  summarizeVerificationResults,
  syncApprovedChangesFromStage,
  transferApprovedChangesFromStage,
  truncateDiff,
  validateConfig,
} from './sibling-backport.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WORKFLOW_PATH = fs.existsSync(path.resolve(__dirname, '../workflows/sibling-backport.yml'))
  ? path.resolve(__dirname, '../workflows/sibling-backport.yml')
  : path.join(__dirname, 'sibling-backport.yml');

function parseYaml(yamlText) {
  if (typeof Bun !== 'undefined' && Bun.YAML && typeof Bun.YAML.parse === 'function') {
    return Bun.YAML.parse(yamlText);
  }
  throw new Error(
    'Running sibling-backport.test.mjs requires Bun >= 1.2.21 with built-in YAML 1.2 support (Bun.YAML.parse).',
  );
}

describe('isRelevantSourcePath', () => {
  test('returns true for TypeScript, iOS, Android, and build config files', () => {
    const relevant = [
      'src/index.ts',
      'src/definitions.ts',
      'src/web.ts',
      'ios/Sources/SocialLoginPlugin/SocialLoginPlugin.swift',
      'ios/Tests/SocialLoginPluginTests/SocialLoginPluginTests.swift',
      'ios/Plugin/Plugin.m',
      'android/src/main/java/ee/forgr/capacitor/social/SocialLoginPlugin.java',
      'android/src/main/AndroidManifest.xml',
      'android/build.gradle',
      'android/build.gradle.kts',
      'android/consumer-proguard-rules.pro',
      'Package.swift',
      'CapgoCapacitorSocialLogin.podspec',
      'rollup.config.mjs',
      'rollup.config.js',
      'tsconfig.json',
      'tsconfig.build.json',
      './src/utils.ts',
    ];

    for (const filePath of relevant) {
      expect(isRelevantSourcePath(filePath)).toBe(true);
    }
  });

  test('returns false for workflows, docs, example apps, assets, dist, lockfiles, and package.json', () => {
    const ignored = [
      '.github/workflows/ci.yml',
      '.github/workflows/sibling-backport.yml',
      '.github/sibling-sync.json',
      '.github/scripts/sibling-backport.mjs',
      'README.md',
      'CHANGELOG.md',
      'LICENSE',
      'LICENSE.md',
      'example-app/src/main.ts',
      'example-app/ios/App/App/AppDelegate.swift',
      'example/src/index.ts',
      'docs/getting-started.md',
      'assets/banner.png',
      'dist/plugin.js',
      'dist/esm/index.d.ts',
      'package.json',
      'package-lock.json',
      'bun.lock',
      'bun.lockb',
      'yarn.lock',
      'pnpm-lock.yaml',
      'ios/Podfile.lock',
      'ios/Pods/SomePod/File.swift',
      'ios/.build/debug/Module.swift',
      'ios/README.md',
      'android/build/outputs/aar/release.aar',
      'android/.gradle/cache.bin',
      'Package.resolved',
      '../outside/src/index.ts',
      '',
      null,
      undefined,
    ];

    for (const filePath of ignored) {
      expect(isRelevantSourcePath(filePath)).toBe(false);
    }
  });
});

describe('filterCandidateCommits', () => {
  const selfRepo = 'Cap-go/capacitor-google-login';

  test('drops ping-pong commits originating from selfRepo (case-insensitive)', () => {
    const commits = [
      {
        sha: '1111111',
        subject: 'fix(ios): avoid nil crash on sign-in',
        body: 'Sibling-Backport-Source: cap-go/capacitor-google-login@aaaaaaa1111111',
        files: ['ios/Sources/Plugin.swift'],
      },
      {
        sha: '2222222',
        subject: 'fix: backport Sibling-Backport-Source: Cap-go/capacitor-google-login@bbbbbbb',
        body: '',
        files: ['src/index.ts'],
      },
      {
        sha: '3333333',
        subject: 'fix(android): handle cancelled intent cleanly',
        body: 'Sibling-Backport-Source: Cap-go/capacitor-apple-login@ccccccc',
        files: ['android/src/main/java/Plugin.java'],
      },
    ];

    const filtered = filterCandidateCommits(commits, selfRepo);
    expect(filtered.map((c) => c.sha)).toEqual(['3333333']);
  });

  test('drops release, sync, and readme housekeeping commits', () => {
    const commits = [
      {
        sha: 'aaa1111',
        subject: 'chore(release): 8.5.9',
        body: '',
        files: ['package.json', 'android/build.gradle'],
      },
      {
        sha: 'aaa2222',
        subject: 'chore(sync): backport changes from Cap-go/other@1234567',
        body: '',
        files: ['src/index.ts'],
      },
      {
        sha: 'aaa3333',
        subject: 'chore: record sibling sync cursor',
        body: '',
        files: ['src/index.ts'],
      },
      {
        sha: 'aaa4444',
        subject: 'docs(readme): update install snippet',
        body: '',
        files: ['README.md', 'src/definitions.ts'],
      },
      {
        sha: 'aaa5555',
        subject: 'feat(ios): support Capacitor 9 bridge lifecycle',
        body: '',
        files: ['ios/Sources/GoogleLoginPlugin.swift', 'README.md'],
      },
    ];

    const filtered = filterCandidateCommits(commits, selfRepo);
    expect(filtered.map((c) => c.sha)).toEqual(['aaa5555']);
  });

  test('drops commits with no relevant source files and keeps real fix/feat commits', () => {
    const commits = [
      {
        sha: 'bbb1111',
        subject: 'ci: bump checkout action',
        body: '',
        files: ['.github/workflows/ci.yml'],
      },
      {
        sha: 'bbb2222',
        subject: 'chore: update dependencies',
        body: '',
        files: ['package.json', 'bun.lock'],
      },
      {
        sha: 'bbb3333',
        subject: 'docs: add example app screen',
        body: '',
        files: ['example-app/src/app.ts', 'docs/guide.md', 'CHANGELOG.md'],
      },
      {
        sha: 'bbb4444',
        subject: 'fix(android): bump Google Play Services auth version',
        body: '',
        files: ['android/build.gradle'],
      },
      {
        sha: 'bbb5555',
        subject: 'feat: expose idToken nonce option',
        body: '',
        files: ['src/definitions.ts', 'src/web.ts', 'package.json'],
      },
    ];

    const filtered = filterCandidateCommits(commits, selfRepo);
    expect(filtered.map((c) => c.sha)).toEqual(['bbb4444', 'bbb5555']);
  });
});

describe('parseAgentOutcome', () => {
  test('parses PORTED, NOT_APPLICABLE, and NEEDS_MANUAL sentinel lines', () => {
    expect(
      parseAgentOutcome('Applied fix to iOS plugin.\n\nPORTED: Backported iOS crash guard'),
    ).toEqual({
      status: 'PORTED',
      message: 'Backported iOS crash guard',
    });

    expect(
      parseAgentOutcome('NOT_APPLICABLE: Changes only touch Facebook OAuth provider.'),
    ).toEqual({
      status: 'NOT_APPLICABLE',
      message: 'Changes only touch Facebook OAuth provider.',
    });

    expect(
      parseAgentOutcome('NEEDS_MANUAL: Android activity result APIs diverged significantly.'),
    ).toEqual({
      status: 'NEEDS_MANUAL',
      message: 'Android activity result APIs diverged significantly.',
    });
  });

  test('handles markdown formatting and prefers the final sentinel line', () => {
    const output = [
      'Checked instructions (PORTED / NOT_APPLICABLE / NEEDS_MANUAL).',
      '- Earlier note: NOT_APPLICABLE: initial thought before checking Swift file',
      '**PORTED:** Fixed Swift 6 sendable warning in `AuthPlugin.swift`',
    ].join('\n');

    expect(parseAgentOutcome(output)).toEqual({
      status: 'PORTED',
      message: 'Fixed Swift 6 sendable warning in `AuthPlugin.swift`',
    });

    expect(parseAgentOutcome('`NOT_APPLICABLE: Parent-only Apple TV provider`')).toEqual({
      status: 'NOT_APPLICABLE',
      message: 'Parent-only Apple TV provider',
    });
  });

  test('falls back to UNKNOWN when sentinel is absent or input is empty', () => {
    expect(parseAgentOutcome('Finished inspecting files without concluding.')).toEqual({
      status: 'UNKNOWN',
      message: 'Finished inspecting files without concluding.',
    });
    expect(parseAgentOutcome('')).toEqual({ status: 'UNKNOWN', message: '' });
    expect(parseAgentOutcome(null)).toEqual({ status: 'UNKNOWN', message: '' });
  });

  test('inspects ONLY the final nonblank line and ignores earlier NOT_APPLICABLE sentinels', () => {
    const output = [
      'Initial analysis:',
      'NOT_APPLICABLE: Looked unrelated at first glance.',
      'Actually found a real bug in ios/Sources/Plugin.swift, applying fix now...',
      '',
      '   ',
    ].join('\n');

    expect(parseAgentOutcome(output)).toEqual({
      status: 'UNKNOWN',
      message: 'Actually found a real bug in ios/Sources/Plugin.swift, applying fix now...',
    });
  });

  test('handles 20,000 trailing spaces and emphasis runs in linear time', () => {
    const padding = ' '.repeat(20_000);
    const start = performance.now();
    expect(parseAgentOutcome(`PORTED: Backported fix${padding}`)).toEqual({
      status: 'PORTED',
      message: 'Backported fix',
    });
    expect(parseAgentOutcome(`**NOT_APPLICABLE:**${padding}`)).toEqual({
      status: 'NOT_APPLICABLE',
      message: '',
    });
    expect(parseAgentOutcome(`${'- '.repeat(10_000)}no sentinel${padding}`)).toEqual({
      status: 'UNKNOWN',
      message: `${'- '.repeat(10_000)}no sentinel`,
    });
    const elapsedMs = performance.now() - start;
    expect(elapsedMs).toBeLessThan(200);
  });
});

describe('buildBackportPrompt', () => {
  const sampleCommits = [
    {
      sha: 'abcdef1234567890',
      subject: 'fix(ios): prevent nil viewController crash',
      body: '',
      files: ['ios/Sources/Plugin.swift', 'README.md'],
    },
  ];

  test('builds subset-direction guardrails restricting outOfScope parent-only APIs', () => {
    const prompt = buildBackportPrompt({
      config: {
        selfRepo: 'Cap-go/capacitor-google-login',
        selfPlugin: '@capgo/capacitor-google-login',
      },
      peer: {
        peerRepo: 'Cap-go/capacitor-social-login',
        peerPlugin: '@capgo/capacitor-social-login',
        role: 'subset',
        sharedScope: ['Google Sign-In iOS/Android/Web', 'Capacitor 9 compatibility'],
        outOfScope: ['Facebook Login', 'Apple Sign-In', 'Twitter OAuth'],
      },
      candidateCommits: sampleCommits,
      diffText: 'diff --git a/ios/Sources/Plugin.swift b/ios/Sources/Plugin.swift\n+guard let vc else { return }',
      peerDir: '/tmp/peer-checkout',
    });

    expect(prompt).toContain('SUBSET plugin receiving changes from its broader PARENT plugin');
    expect(prompt).toContain('Google Sign-In iOS/Android/Web, Capacitor 9 compatibility');
    expect(prompt).toContain('NEVER import, add, or expose outOfScope parent-only APIs');
    expect(prompt).toContain('Facebook Login, Apple Sign-In, Twitter OAuth');
    expect(prompt).toContain('Preserve this repository\'s `package.json` `name` and `version`');
    expect(prompt).toContain('/tmp/peer-checkout');
    expect(prompt).toContain('PORTED:');
    expect(prompt).toContain('NOT_APPLICABLE:');
    expect(prompt).toContain('NEEDS_MANUAL:');
  });

  test('builds parent-direction guardrails protecting parent-only APIs', () => {
    const prompt = buildBackportPrompt({
      config: {
        selfRepo: 'Cap-go/capacitor-social-login',
        selfPlugin: '@capgo/capacitor-social-login',
      },
      peer: {
        peerRepo: 'Cap-go/capacitor-google-login',
        peerPlugin: '@capgo/capacitor-google-login',
        role: 'parent',
        sharedScope: 'Google provider authentication flow',
        outOfScope: 'Facebook and Apple providers',
      },
      candidateCommits: sampleCommits,
      diffText: '+fixed edge case',
      peerDir: '/tmp/peer-subset',
    });

    expect(prompt).toContain('broader PARENT plugin receiving changes from a focused SUBSET plugin');
    expect(prompt).toContain('NEVER remove, narrow, or break parent-only APIs');
    expect(prompt).toContain('Google provider authentication flow');
    expect(prompt).toContain('Facebook and Apple providers');
    expect(prompt).toContain('/tmp/peer-subset');
  });

  test('caps per-commit file list in prompt at 25 files with (+N more)', () => {
    const manyFiles = Array.from({ length: 32 }, (_, idx) => `src/file-${idx + 1}.ts`);
    const prompt = buildBackportPrompt({
      config: { selfRepo: 'Cap-go/a', selfPlugin: '@capgo/a' },
      peer: { peerRepo: 'Cap-go/b', peerPlugin: '@capgo/b', role: 'subset' },
      candidateCommits: [{ sha: 'abcdef1234567890', subject: 'refactor: huge touch', body: '', files: manyFiles }],
      diffText: '',
      peerDir: '/tmp/peer',
    });

    expect(prompt).toContain('src/file-25.ts (+7 more)');
    expect(prompt).not.toContain('src/file-26.ts');
  });
});

describe('truncateDiff', () => {
  test('returns diff unchanged when within maxBytes', () => {
    const diff = 'diff --git a/src/index.ts b/src/index.ts\n+export const x = 1;\n';
    expect(truncateDiff(diff, 1024)).toBe(diff);
  });

  test('caps output strictly to maxBytes including multi-byte UTF-8 characters', () => {
    const line = '+const msg = "héllo 🚀 日本語";\n';
    const bigDiff = line.repeat(500);
    const limit = 1000;
    const truncated = truncateDiff(bigDiff, limit);

    expect(Buffer.byteLength(truncated, 'utf8')).toBeLessThanOrEqual(limit);
    expect(truncated).toContain('diff truncated at 1000 bytes');
    expect(truncated).not.toContain('\uFFFD');
  });

  test('respects very small byte limits without overflowing', () => {
    const bigDiff = '🚀'.repeat(50);
    const truncated = truncateDiff(bigDiff, 15);

    expect(Buffer.byteLength(truncated, 'utf8')).toBeLessThanOrEqual(15);
    expect(truncated).not.toContain('\uFFFD');
  });
});

describe('auxiliary pure helpers', () => {
  test('parseGitLog parses multi-line commit bodies and file lists cleanly', () => {
    const raw = [
      '\x1e1234567890abcdef1234567890abcdef12345678\x1ffix(ios): guard nil\x1fLine 1\n\nSibling-Backport-Source: Cap-go/foo@9999999\x1d',
      'ios/Sources/Plugin.swift',
      'README.md',
      '\x1eabcdef1234567890abcdef1234567890abcdef12\x1ffeat: add flag\x1f\x1d',
      'src/definitions.ts',
    ].join('\n');

    const parsed = parseGitLog(raw);
    expect(parsed).toHaveLength(2);
    expect(parsed[0]).toEqual({
      sha: '1234567890abcdef1234567890abcdef12345678',
      parents: [],
      subject: 'fix(ios): guard nil',
      body: 'Line 1\n\nSibling-Backport-Source: Cap-go/foo@9999999',
      files: ['ios/Sources/Plugin.swift', 'README.md'],
    });
    expect(parsed[1].files).toEqual(['src/definitions.ts']);
  });

  test('sanitizeProtectedPackageJson preserves dependency updates while restoring identity/version', () => {
    const original = JSON.stringify(
      {
        name: '@capgo/capacitor-google-login',
        version: '1.2.3',
        dependencies: { a: '^1.0.0' },
      },
      null,
      2,
    );

    const versionOnlyBump = JSON.stringify(
      {
        name: '@capgo/capacitor-social-login',
        version: '9.9.9',
        dependencies: { a: '^1.0.0' },
      },
      null,
      2,
    );
    expect(sanitizeProtectedPackageJson(original, versionOnlyBump)).toBe(original);

    const depPlusVersion = JSON.stringify(
      {
        name: '@capgo/capacitor-social-login',
        version: '9.9.9',
        dependencies: { a: '^1.0.0', b: '^2.0.0' },
      },
      null,
      2,
    );
    const sanitized = JSON.parse(sanitizeProtectedPackageJson(original, depPlusVersion));
    expect(sanitized.name).toBe('@capgo/capacitor-google-login');
    expect(sanitized.version).toBe('1.2.3');
    expect(sanitized.dependencies).toEqual({ a: '^1.0.0', b: '^2.0.0' });
  });

  test('validateConfig accepts valid config and rejects malformed entries', () => {
    expect(
      validateConfig({
        selfRepo: 'Cap-go/capacitor-google-login',
        selfPlugin: '@capgo/capacitor-google-login',
        peers: [
          {
            peerRepo: 'Cap-go/capacitor-social-login',
            lastReviewedPeerSha: 'abcdef1234567890',
          },
        ],
      }).selfRepo,
    ).toBe('Cap-go/capacitor-google-login');

    expect(() => validateConfig({ selfRepo: 'invalid', selfPlugin: 'x', peers: [] })).toThrow();
    expect(() =>
      validateConfig({
        selfRepo: 'Cap-go/a',
        selfPlugin: '@capgo/a',
        peers: [{ peerRepo: 'bad-repo' }],
      }),
    ).toThrow();
  });

  test('slugifyPeerRepo and redactSecrets behave safely', () => {
    expect(slugifyPeerRepo('Cap-go/Capacitor_Social.Login')).toBe('capacitor-social-login');
    expect(redactSecrets('https://x-access-token:ghp_secret123@github.com/a/b', ['ghp_secret123'])).toBe(
      'https://x-access-token:[REDACTED]@github.com/a/b',
    );
  });
});

describe('sibling-backport.yml workflow template', () => {
  test('is valid YAML and matches required Capgo CI contract', () => {
    const rawYaml = fs.readFileSync(WORKFLOW_PATH, 'utf8');
    expect(rawYaml).toContain(
      '# Keep this job capped at 10 minutes; never raise it unless explicitly asked.',
    );

    const doc = parseYaml(rawYaml);
    expect(doc.name).toBe('Sibling Backport Sync');
    expect(doc.concurrency).toEqual({
      group: 'sibling-backport-${{ github.repository }}',
      'cancel-in-progress': false,
    });

    expect(doc.on.schedule).toHaveLength(1);
    expect(typeof doc.on.schedule[0].cron).toBe('string');
    expect(doc.on.schedule[0].cron.trim().length).toBeGreaterThan(0);
    expect(doc.on.workflow_dispatch.inputs.dry_run.type).toBe('boolean');
    expect(doc.on.workflow_dispatch.inputs.dry_run.default).toBe(false);
    expect(doc.on.workflow_dispatch.inputs.peer_repo.type).toBe('string');
    expect(doc.on.workflow_dispatch.inputs.peer_repo.default).toBe('');
    expect(doc.on.workflow_dispatch.inputs.model.type).toBe('string');
    expect(doc.on.workflow_dispatch.inputs.model.default).toBe('');

    expect(doc.permissions).toEqual({
      contents: 'read',
    });

    const job = doc.jobs.sync;
    expect(job['runs-on']).toBe('ubuntu-latest');
    expect(job['timeout-minutes']).toBe(10);
    expect(job.permissions).toEqual({
      contents: 'read',
      'pull-requests': 'read',
    });
    expect(job.outputs).toEqual({
      has_actions: '${{ steps.prepare.outputs.has_actions }}',
      prepare_failed: '${{ steps.prepare.outputs.prepare_failed }}',
    });

    // Unprivileged sync/prepare job must NEVER receive PERSONAL_ACCESS_TOKEN
    expect(JSON.stringify(job)).not.toContain('PERSONAL_ACCESS_TOKEN');

    const steps = job.steps;
    expect(steps[0].uses).toBe('actions/checkout@v7');
    expect(steps[0].with['fetch-depth']).toBe(0);
    expect(steps[0].with.token).toBeUndefined();
    expect(steps[0].with['persist-credentials']).toBe(false);

    expect(steps[1].uses).toBe('actions/setup-node@v6');
    expect(steps[1].with['node-version']).toBe('24.x');

    expect(steps[2].uses).toBe('oven-sh/setup-bun@v2');

    const runStep = steps[3];
    expect(runStep.id).toBe('prepare');
    expect(runStep.run).toBe('node .github/scripts/sibling-backport.mjs');
    expect(runStep.env).toEqual({
      GH_TOKEN: '${{ github.token }}',
      OPENAI_API_KEY: '${{ secrets.OPENAI_API_TOKEN }}',
      GITHUB_REPOSITORY: '${{ github.repository }}',
      DRY_RUN: "${{ inputs.dry_run || 'false' }}",
      PEER_FILTER: "${{ inputs.peer_repo || '' }}",
      BACKPORT_MODEL: "${{ inputs.model || vars.SIBLING_BACKPORT_MODEL || 'gpt-5.4' }}",
      SYNC_MODE: 'prepare',
      BUNDLE_OUTPUT_DIR: '${{ runner.temp }}/sibling-backport-bundle',
    });

    expect(steps[4].uses).toBe('actions/upload-artifact@v7');
    expect(steps[4].with.overwrite).toBe(true);

    // Separate privileged publish job consumes only the validated bundle and never installs Bun or executes generated code
    const publishJob = doc.jobs.publish;
    expect(publishJob.needs).toEqual(['sync']);
    expect(publishJob['runs-on']).toBe('ubuntu-latest');
    expect(publishJob['timeout-minutes']).toBe(5);
    expect(publishJob.permissions).toEqual({ contents: 'read' });
    expect(JSON.stringify(publishJob)).not.toContain('OPENAI_API_TOKEN');
    expect(JSON.stringify(publishJob)).not.toContain('setup-bun');
    expect(publishJob.steps[0].uses).toBe('actions/checkout@v7');
    expect(publishJob.steps[0].with['persist-credentials']).toBe(false);
    expect(publishJob.steps[2].uses).toBe('actions/download-artifact@v8');
    expect(publishJob.steps[3].env).toEqual({
      GH_TOKEN: '${{ secrets.PERSONAL_ACCESS_TOKEN }}',
      GH_PAT: '${{ secrets.PERSONAL_ACCESS_TOKEN }}',
      GITHUB_REPOSITORY: '${{ github.repository }}',
      SYNC_MODE: 'publish',
      BUNDLE_INPUT_DIR: '${{ runner.temp }}/sibling-backport-bundle',
    });

    // Separate final status job surfaces deferred prepare failures without blocking upload/publish of valid queued bundles
    const statusJob = doc.jobs.status;
    expect(statusJob.needs).toEqual(['sync', 'publish']);
    expect(statusJob.if).toBe("${{ !cancelled() && needs.sync.outputs.prepare_failed == 'true' }}");
    expect(statusJob['runs-on']).toBe('ubuntu-latest');
    expect(statusJob['timeout-minutes']).toBe(2);
    expect(statusJob.permissions).toEqual({});
    expect(JSON.stringify(statusJob)).not.toContain('PERSONAL_ACCESS_TOKEN');
    expect(JSON.stringify(statusJob)).not.toContain('OPENAI_API_TOKEN');
    expect(statusJob.steps[0].run).toContain('exit 1');
  });
});

describe('collectRelevantDiff (Codex P2 regression)', () => {
  test('excludes hunks from filtered-out backport commits even when they touch the same file', async () => {
    const tmpRepo = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-diff-test-'));
    try {
      const git = (...args) => {
        const res = spawnSync('git', ['-C', tmpRepo, ...args], { encoding: 'utf8' });
        if (res.status !== 0) throw new Error(res.stderr || res.stdout);
        return res.stdout.trim();
      };
      git('init', '-b', 'main');
      git('config', 'user.name', 'Test');
      git('config', 'user.email', 'test@example.com');
      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const a = 1;\nexport const b = 2;\n');
      git('add', '.');
      git('commit', '-m', 'init');
      const baseSha = git('rev-parse', 'HEAD');

      // Excluded backport commit touching src/index.ts
      fs.writeFileSync(
        path.join(tmpRepo, 'src', 'index.ts'),
        'export const a = 1; // EXCLUDED_BACKPORT_MARKER\nexport const b = 2;\n',
      );
      git('add', '.');
      git('commit', '-m', 'chore(sync): backport from self\n\nSibling-Backport-Source: Cap-go/self@deadbeef');

      // Relevant commit touching the same src/index.ts
      fs.writeFileSync(
        path.join(tmpRepo, 'src', 'index.ts'),
        'export const a = 1; // EXCLUDED_BACKPORT_MARKER\nexport const b = 3; // INCLUDED_FIX_MARKER\n',
      );
      git('add', '.');
      git('commit', '-m', 'fix(core): fix b value');
      const headSha = git('rev-parse', 'HEAD');

      const filtered = [
        { sha: headSha, subject: 'fix(core): fix b value', body: '', files: ['src/index.ts'] },
      ];
      const diff = await collectRelevantDiff(tmpRepo, baseSha, headSha, filtered);
      expect(diff).toContain('INCLUDED_FIX_MARKER');
      expect(diff).not.toContain('+export const a = 1; // EXCLUDED_BACKPORT_MARKER');
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }
  });
});

describe('buildPrBody (Codex P1 regression)', () => {
  test('includes required What, Why, How, Testing, and Not Tested sections', () => {
    const body = buildPrBody({
      peer: { peerRepo: 'Cap-go/capacitor-app-update', peerPlugin: '@capgo/capacitor-app-update' },
      peerHeadSha: '1234567890abcdef1234567890abcdef12345678',
      candidateCommits: [
        { sha: '1234567890abcdef', subject: 'fix(android): guard null update info', body: '', files: ['android/src/Main.java'] },
      ],
      outcome: { status: 'PORTED', message: 'Ported Android null guard.' },
      verification: {
        passed: true,
        results: [
          { name: 'bun install', status: 'passed', output: '' },
          { name: 'bun run build', status: 'passed', output: '' },
          { name: 'bun run eslint', status: 'passed', output: '' },
        ],
      },
      codexRes: { ok: true, status: 0, timedOut: false },
      isCursorOnly: false,
    });

    expect(body).toContain('## What');
    expect(body).toContain('## Why');
    expect(body).toContain('## How');
    expect(body).toContain('## Testing');
    expect(body).toContain('## Not Tested');
    expect(body).toContain('xcodebuild');
    expect(body).toContain('Sibling-Backport-Source: Cap-go/capacitor-app-update@1234567890abcdef1234567890abcdef12345678');
  });

  test('keeps source-changing backport PRs in draft until full native verification runs', () => {
    expect(shouldOpenAsDraft({ needsAttention: false, verification: { passed: true, fullNativeVerified: false } })).toBe(true);
    expect(shouldOpenAsDraft({ needsAttention: true, verification: { passed: true, fullNativeVerified: true } })).toBe(true);
    expect(shouldOpenAsDraft({ needsAttention: false, verification: { passed: true, fullNativeVerified: true } })).toBe(false);
  });

  test('authenticates Codex via CODEX_API_KEY and omits unsupported --full-auto flag', () => {
    const env = buildCodexEnv(
      { PATH: '/usr/bin', GH_PAT: 'secret-pat', GH_TOKEN: 'secret-tok', GITHUB_TOKEN: 'secret-gh' },
      'sk-test-key',
      '/home/runner/.bun/bin',
    );
    expect(env.CODEX_API_KEY).toBe('sk-test-key');
    expect(env.OPENAI_API_KEY).toBe('sk-test-key');
    expect(env.GH_PAT).toBeUndefined();
    expect(env.GH_TOKEN).toBeUndefined();
    expect(env.GITHUB_TOKEN).toBeUndefined();

    const args = buildCodexExecArgs({
      model: 'gpt-5.4',
      peerDir: '/tmp/peer',
      outFile: '/tmp/out.txt',
    });
    expect(args).not.toContain('--full-auto');
    expect(args).toContain('--sandbox');
    expect(args).toContain('workspace-write');
    expect(args[args.length - 1]).toBe('-');
  });

  test('buildPrBody with isCursorOnly: false and NOT_APPLICABLE notes conflicting outcome instead of claiming cursor-only', () => {
    const body = buildPrBody({
      peer: { peerRepo: 'Cap-go/capacitor-app-update', peerPlugin: '@capgo/capacitor-app-update' },
      peerHeadSha: '1234567890abcdef1234567890abcdef12345678',
      candidateCommits: [
        { sha: '1234567890abcdef', subject: 'fix(ios): fix crash', body: '', files: ['ios/Sources/Main.swift'] },
      ],
      outcome: { status: 'NOT_APPLICABLE', message: 'Claimed not applicable.' },
      verification: { passed: true, results: [] },
      codexRes: { ok: true, status: 0, timedOut: false },
      isCursorOnly: false,
    });

    expect(body).toContain('Conflicting agent outcome');
    expect(body).not.toContain('with no plugin source changes');
    expect(body).not.toContain('because only `.github/sibling-sync.json` changed');
    expect(body).not.toContain('for cursor-only update');

    const cursorBody = buildPrBody({
      peer: { peerRepo: 'Cap-go/capacitor-app-update', peerPlugin: '@capgo/capacitor-app-update' },
      peerHeadSha: '1234567890abcdef1234567890abcdef12345678',
      candidateCommits: [
        { sha: '1234567890abcdef', subject: 'fix(ios): parent only', body: '', files: ['ios/Sources/Main.swift'] },
      ],
      outcome: { status: 'NOT_APPLICABLE', message: 'Parent-only feature.' },
      verification: { passed: true, results: [] },
      codexRes: { ok: true, status: 0, timedOut: false },
      isCursorOnly: true,
    });

    expect(cursorBody).toContain('with no plugin source changes');
    expect(cursorBody).not.toContain('Conflicting agent outcome');
  });

  test('findOpenBackportPr queries without --label filter and matches exact provenance line or sync branch only', () => {
    const args = buildOpenBackportPrListArgs('Cap-go/capacitor-updater', 'main');
    expect(args).toContain('--base');
    expect(args).toContain('main');
    expect(args).not.toContain('--label');

    const prs = [
      {
        number: 9,
        url: 'https://github.com/Cap-go/capacitor-updater/pull/9',
        body: 'Related upstream commit: https://github.com/Cap-go/peer/commit/abcdef1234567890',
        headRefName: 'feat/unrelated-pr',
      },
      {
        number: 10,
        url: 'https://github.com/Cap-go/capacitor-updater/pull/10',
        body: '## Summary\n\nSibling-Backport-Source: Cap-go/peer@abcdef1234567890\n',
        headRefName: 'custom-branch',
      },
      {
        number: 11,
        url: 'https://github.com/Cap-go/capacitor-updater/pull/11',
        body: 'Manual cursor PR without labels',
        headRefName: 'sync/reviewed-peer-9999999',
      },
      {
        number: 12,
        url: 'https://github.com/Cap-go/capacitor-updater/pull/12',
        body: 'Backport PR without labels',
        headRefName: 'sync/backport-peer-8888888',
      },
    ];

    // Ordinary PR #9 that merely mentions the SHA must NOT match; exact provenance PR #10 must match.
    expect(
      matchOpenBackportPr(prs, {
        peerRepo: 'Cap-go/peer',
        peerHeadSha: 'ABCDEF1234567890',
        backportBranch: 'sync/backport-peer-abcdef1',
        cursorBranch: 'sync/reviewed-peer-abcdef1',
      })?.number,
    ).toBe(10);

    // Ordinary PR #9 alone must return null.
    expect(
      matchOpenBackportPr([prs[0]], {
        peerRepo: 'Cap-go/peer',
        peerHeadSha: 'abcdef1234567890',
        backportBranch: 'sync/backport-peer-abcdef1',
        cursorBranch: 'sync/reviewed-peer-abcdef1',
      }),
    ).toBeNull();

    expect(
      matchOpenBackportPr(prs, {
        peerRepo: 'Cap-go/peer',
        peerHeadSha: '0000000000000000',
        backportBranch: 'sync/backport-peer-9999999',
        cursorBranch: 'sync/reviewed-peer-9999999',
      })?.number,
    ).toBe(11);

    expect(
      matchOpenBackportPr(prs, {
        peerRepo: 'Cap-go/peer',
        peerHeadSha: '0000000000000000',
        backportBranch: 'sync/backport-peer-8888888',
        cursorBranch: 'sync/reviewed-peer-8888888',
      })?.number,
    ).toBe(12);
  });

  test('treats deadline-skipped verification as incomplete and guards source cursor advancement', () => {
    const deadlineSummary = summarizeVerificationResults(
      [
        { name: 'bun install', status: 'passed', output: '' },
        { name: 'bun run verify', status: 'passed', output: '' },
        {
          name: 'bun run eslint',
          status: 'skipped',
          deadlineSkipped: true,
          output: 'Skipped due to job deadline to reserve time for PR publication',
        },
      ],
      true,
    );
    expect(deadlineSummary.incomplete).toBe(true);
    expect(deadlineSummary.passed).toBe(false);
    expect(deadlineSummary.fullNativeVerified).toBe(false);
    expect(shouldOpenAsDraft({ needsAttention: !deadlineSummary.passed, verification: deadlineSummary })).toBe(true);

    // Non-applicable missing script skip still passes cleanly
    const naSummary = summarizeVerificationResults(
      [
        { name: 'bun install', status: 'passed', output: '' },
        { name: 'bun run verify', status: 'passed', output: '' },
        { name: 'bun run eslint', status: 'skipped', output: 'No eslint script in package.json' },
      ],
      true,
    );
    expect(naSummary.incomplete).toBe(false);
    expect(naSummary.passed).toBe(true);
    expect(naSummary.fullNativeVerified).toBe(true);

    // Source cursor must NOT advance without relevant source changes OR when verification fails/is incomplete
    expect(
      shouldAdvanceSourceCursor({
        completeHistory: true,
        codexOk: true,
        outcomeStatus: 'PORTED',
        hasRelevantSourceChanges: false,
        verificationPassed: true,
      }),
    ).toBe(false);
    expect(
      shouldAdvanceSourceCursor({
        completeHistory: true,
        codexOk: true,
        outcomeStatus: 'PORTED',
        hasRelevantSourceChanges: true,
        verificationPassed: false,
      }),
    ).toBe(false);
    expect(
      shouldAdvanceSourceCursor({
        completeHistory: true,
        codexOk: true,
        outcomeStatus: 'PORTED',
        hasRelevantSourceChanges: true,
        verificationPassed: true,
      }),
    ).toBe(true);

    const noSourceBody = buildPrBody({
      peer: { peerRepo: 'Cap-go/peer', peerPlugin: '@capgo/peer' },
      peerHeadSha: '1234567890abcdef1234567890abcdef12345678',
      candidateCommits: [{ sha: '1234567890abcdef', subject: 'fix: test', files: ['src/a.ts'] }],
      outcome: { status: 'PORTED', message: 'Updated docs.' },
      verification: naSummary,
      codexRes: { ok: true, status: 0, timedOut: false },
      isCursorOnly: false,
      cursorAdvanced: false,
      hasRelevantSourceChanges: false,
    });
    expect(noSourceBody).toContain('no relevant plugin source files were modified');
    expect(noSourceBody).toContain('Sync cursor preserved');
  });

  test('scrubs persisted git credentials and omits [skip ci] on fallback cursor PR commits', () => {
    const tmpRepo = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-cred-test-'));
    try {
      spawnSync('git', ['-C', tmpRepo, 'init', '-b', 'main'], { encoding: 'utf8' });
      spawnSync('git', ['-C', tmpRepo, 'remote', 'add', 'origin', 'https://x-access-token:ghp_secret123@github.com/Cap-go/test.git'], { encoding: 'utf8' });
      spawnSync('git', ['-C', tmpRepo, 'config', 'http.https://github.com/.extraheader', 'AUTHORIZATION: basic Zm9v'], { encoding: 'utf8' });

      scrubRepoGitCredentials(tmpRepo, ['ghp_secret123', 'Zm9v']);

      const cfg = fs.readFileSync(path.join(tmpRepo, '.git', 'config'), 'utf8');
      expect(cfg).not.toContain('ghp_secret123');
      expect(cfg).not.toContain('extraheader');
      expect(cfg).toContain('https://github.com/Cap-go/test.git');
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }

    const auth = buildGitAuthArgs('ghp_testpat');
    expect(auth.args[0]).toBe('-c');
    expect(auth.extraSecrets).toHaveLength(1);

    const directMsg = buildCursorCommitMessage('Cap-go/capacitor-app-update', '1234567890abcdef', { skipCi: true });
    const prMsg = buildCursorCommitMessage('Cap-go/capacitor-app-update', '1234567890abcdef', { skipCi: false });
    expect(directMsg).toContain('[skip ci]');
    expect(prMsg).not.toContain('[skip ci]');
    expect(prMsg).toContain('Sibling-Backport-Source: Cap-go/capacitor-app-update@1234567890abcdef');
  });

  test('strips workflow secrets from verification subprocess environments', () => {
    const clean = buildVerificationEnv({
      PATH: '/usr/bin',
      HOME: '/home/runner',
      GH_PAT: 'ghp_123',
      GH_TOKEN: 'ghp_123',
      GITHUB_TOKEN: 'ghs_456',
      OPENAI_API_KEY: 'sk_789',
      CODEX_API_KEY: 'sk_789',
      NPM_TOKEN: 'npm_000',
    });
    expect(clean.PATH).toBe('/usr/bin');
    expect(clean.HOME).toBe('/home/runner');
    expect(clean.GH_PAT).toBeUndefined();
    expect(clean.GH_TOKEN).toBeUndefined();
    expect(clean.GITHUB_TOKEN).toBeUndefined();
    expect(clean.OPENAI_API_KEY).toBeUndefined();
    expect(clean.CODEX_API_KEY).toBeUndefined();
    expect(clean.NPM_TOKEN).toBeUndefined();
  });
});

describe('protected path & merge commit git regressions', () => {
  function initTempGitRepo(prefix) {
    const tmpRepo = fs.mkdtempSync(path.join(os.tmpdir(), prefix));
    const git = (...args) => {
      const res = spawnSync('git', ['-C', tmpRepo, ...args], { encoding: 'utf8' });
      if (res.status !== 0) {
        throw new Error(`git ${args.join(' ')} failed: ${res.stderr || res.stdout}`);
      }
      return res.stdout.trim();
    };
    git('init', '-b', 'main');
    git('config', 'user.name', 'Test');
    git('config', 'user.email', 'test@example.com');
    return { tmpRepo, git };
  }

  test('catches staged workflow rename, staged workflow deletion, new staged workflow, and deleted package.json', () => {
    const { tmpRepo, git } = initTempGitRepo('sibling-guard-test-');
    try {
      const workflowRel = '.github/workflows/test.yml';
      const workflowContent = 'name: Test CI\non: push\n';
      const originalPkgText = JSON.stringify(
        { name: '@capgo/test-plugin', version: '1.0.0', dependencies: { a: '^1.0.0' } },
        null,
        2,
      );

      fs.mkdirSync(path.join(tmpRepo, '.github', 'workflows'), { recursive: true });
      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, workflowRel), workflowContent);
      fs.writeFileSync(path.join(tmpRepo, 'package.json'), `${originalPkgText}\n`);
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const v = 1;\n');
      git('add', '.');
      git('commit', '-m', 'init');
      const baseSha = git('rev-parse', 'HEAD');

      // 1. Staged rename of .github/workflows/test.yml -> src/moved.yml
      git('mv', workflowRel, 'src/moved.yml');
      const pathsOnRename = getModifiedPaths(tmpRepo);
      expect(pathsOnRename).toContain(workflowRel);
      expect(pathsOnRename).toContain('src/moved.yml');

      revertDisallowedEdits(`${originalPkgText}\n`, baseSha, [], tmpRepo);
      expect(fs.readFileSync(path.join(tmpRepo, workflowRel), 'utf8')).toBe(workflowContent);
      expect(getModifiedPaths(tmpRepo)).not.toContain(workflowRel);

      // Clean up src/moved.yml for next scenario
      revertPath('src/moved.yml', baseSha, [], tmpRepo);
      expect(getModifiedPaths(tmpRepo)).toEqual([]);

      // 2. Staged deletion of .github/workflows/test.yml + staged new malicious workflow
      git('rm', workflowRel);
      fs.mkdirSync(path.join(tmpRepo, '.github', 'workflows'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, '.github', 'workflows', 'evil.yml'), 'name: Evil\n');
      git('add', '.github/workflows/evil.yml');

      revertDisallowedEdits(`${originalPkgText}\n`, baseSha, [], tmpRepo);
      expect(fs.existsSync(path.join(tmpRepo, workflowRel))).toBe(true);
      expect(fs.readFileSync(path.join(tmpRepo, workflowRel), 'utf8')).toBe(workflowContent);
      expect(fs.existsSync(path.join(tmpRepo, '.github', 'workflows', 'evil.yml'))).toBe(false);
      expect(getModifiedPaths(tmpRepo)).toEqual([]);

      // 3. Staged deletion of package.json
      git('rm', 'package.json');
      expect(fs.existsSync(path.join(tmpRepo, 'package.json'))).toBe(false);

      revertDisallowedEdits(`${originalPkgText}\n`, baseSha, [], tmpRepo);
      expect(fs.existsSync(path.join(tmpRepo, 'package.json'))).toBe(true);
      expect(fs.readFileSync(path.join(tmpRepo, 'package.json'), 'utf8')).toBe(`${originalPkgText}\n`);
      expect(getModifiedPaths(tmpRepo)).toEqual([]);
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }
  });

  test('collectPeerCommits and collectRelevantDiff capture conflict-resolved merge commits and completeHistory flag', async () => {
    const { tmpRepo, git } = initTempGitRepo('sibling-merge-test-');
    try {
      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const mode = "base";\n');
      git('add', '.');
      git('commit', '-m', 'init');
      const baseSha = git('rev-parse', 'HEAD');

      // Create side branch modifying src/index.ts
      git('checkout', '-b', 'feature');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const mode = "feature";\n');
      git('add', '.');
      git('commit', '-m', 'feat: feature mode');

      // Advance main with a conflicting edit to src/index.ts
      git('checkout', 'main');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const mode = "main";\n');
      git('add', '.');
      git('commit', '-m', 'fix: main mode');
      const preMergeMainSha = git('rev-parse', 'HEAD');

      // Merge feature with conflict resolution introducing a combined edit
      const mergeAttempt = spawnSync('git', ['-C', tmpRepo, 'merge', '--no-ff', 'feature'], {
        encoding: 'utf8',
      });
      expect(mergeAttempt.status).not.toBe(0);
      fs.writeFileSync(
        path.join(tmpRepo, 'src', 'index.ts'),
        'export const mode = "resolved-conflict-fix";\n',
      );
      git('add', 'src/index.ts');
      git('commit', '-m', 'Merge branch feature with conflict resolution');
      const mergeHeadSha = git('rev-parse', 'HEAD');

      // Range from preMergeMainSha..HEAD should capture the merge commit, its file, and its diff
      const rangeResult = collectPeerCommits(
        tmpRepo,
        { lastReviewedPeerSha: preMergeMainSha },
        'main',
      );
      expect(rangeResult.completeHistory).toBe(true);
      expect(rangeResult.commits).toHaveLength(1);
      expect(rangeResult.commits[0].sha).toBe(mergeHeadSha);
      expect(rangeResult.commits[0].files).toContain('src/index.ts');

      const diff = await collectRelevantDiff(tmpRepo, preMergeMainSha, mergeHeadSha, rangeResult.commits);
      expect(diff).toContain('resolved-conflict-fix');

      // Non-ASCII and trailing-newline filenames must be preserved verbatim under -z
      fs.writeFileSync(path.join(tmpRepo, 'src', 'café.ts'), 'export const cafe = "espresso";\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'trailing\n'), 'export const nl = "preserved";\n');
      git('add', '--', 'src/café.ts', 'src/trailing\n');
      git('commit', '-m', 'feat: add non-ascii and trailing-newline files');
      const unicodeResult = collectPeerCommits(
        tmpRepo,
        { lastReviewedPeerSha: mergeHeadSha },
        'main',
      );
      expect(unicodeResult.commits).toHaveLength(1);
      expect(unicodeResult.commits[0].files).toContain('src/café.ts');
      expect(unicodeResult.commits[0].files).toContain('src/trailing\n');
      const unicodeDiff = await collectRelevantDiff(
        tmpRepo,
        mergeHeadSha,
        git('rev-parse', 'HEAD'),
        unicodeResult.commits,
      );
      expect(unicodeDiff).toContain('espresso');
      expect(unicodeDiff).toContain('preserved');

      // Fallback mode without valid lastReviewedPeerSha must report completeHistory: false
      const fallbackResult = collectPeerCommits(tmpRepo, { lastReviewedPeerSha: '' }, 'main');
      expect(fallbackResult.completeHistory).toBe(false);
      expect(baseSha).toBeTruthy();
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }
  });

  test('preserves Sibling-Backport-Source provenance across merge-committed backport PRs and mixed merges', async () => {
    const { tmpRepo, git } = initTempGitRepo('sibling-backport-merge-prov-');
    try {
      const selfRepo = 'Cap-go/capacitor-updater';

      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const v = 1;\n');
      git('add', '.');
      git('commit', '-m', 'init');
      const baseSha = git('rev-parse', 'HEAD');

      // 1. Pure generated backport PR merged with a GitHub-style merge commit
      git('checkout', '-b', 'sync/backport-capacitor-updater-1111111');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const v = 2;\n');
      git('add', '.');
      git(
        'commit',
        '-m',
        'chore(sync): backport changes from Cap-go/capacitor-updater (1111111)',
        '-m',
        'Sibling-Backport-Source: Cap-go/capacitor-updater@1111111222222233333334444444555555566666',
      );
      git('checkout', 'main');
      git(
        'merge',
        '--no-ff',
        'sync/backport-capacitor-updater-1111111',
        '-m',
        'Merge pull request #1 from Cap-go/sync/backport-capacitor-updater-1111111',
        '-m',
        'chore(sync): backport changes from Cap-go/capacitor-updater (1111111)',
      );
      const afterBackportMergeSha = git('rev-parse', 'HEAD');

      const backportScan = collectPeerCommits(
        tmpRepo,
        { lastReviewedPeerSha: baseSha },
        'main',
      );
      expect(backportScan.commits).toHaveLength(1);
      expect(backportScan.commits[0].parents).toHaveLength(2);
      expect(backportScan.commits[0].mergedCommits).toHaveLength(1);
      expect(filterCandidateCommits(backportScan.commits, selfRepo)).toEqual([]);

      // 2. Backport PR with an extra human lint fixup commit merged with a merge commit
      git('checkout', '-b', 'sync/backport-capacitor-updater-2222222');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const v = 3;\n');
      git('add', '.');
      git(
        'commit',
        '-m',
        'chore(sync): backport changes from Cap-go/capacitor-updater (2222222)',
        '-m',
        'Sibling-Backport-Source: Cap-go/capacitor-updater@2222222333333344444445555555666666677777',
      );
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const v = 3; // formatted\n');
      git('add', '.');
      git('commit', '-m', 'style: format backport');
      git('checkout', 'main');
      git(
        'merge',
        '--no-ff',
        'sync/backport-capacitor-updater-2222222',
        '-m',
        'Merge pull request #2 from Cap-go/sync/backport-capacitor-updater-2222222',
        '-m',
        'chore(sync): backport changes from Cap-go/capacitor-updater (2222222)',
      );
      const afterFixupBackportMergeSha = git('rev-parse', 'HEAD');

      const fixupScan = collectPeerCommits(
        tmpRepo,
        { lastReviewedPeerSha: afterBackportMergeSha },
        'main',
      );
      expect(filterCandidateCommits(fixupScan.commits, selfRepo)).toEqual([]);

      // 3. Mixed long-lived branch merge containing 1 backport from selfRepo + 1 genuine fix
      git('checkout', '-b', 'develop');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const v = 4;\n');
      git('add', '.');
      git(
        'commit',
        '-m',
        'chore(sync): backport changes from Cap-go/capacitor-updater (3333333)',
        '-m',
        'Sibling-Backport-Source: Cap-go/capacitor-updater@3333333444444455555556666666777777788888',
      );
      fs.writeFileSync(path.join(tmpRepo, 'src', 'new-fix.ts'), 'export const fixed = true;\n');
      git('add', '.');
      git('commit', '-m', 'fix: handle timeout edge case');
      const genuineFixSha = git('rev-parse', 'HEAD');
      git('checkout', 'main');
      git('merge', '--no-ff', 'develop', '-m', "Merge branch 'develop' into main");

      const mixedScan = collectPeerCommits(
        tmpRepo,
        { lastReviewedPeerSha: afterFixupBackportMergeSha },
        'main',
      );
      const mixedMergeSha = git('rev-parse', 'HEAD');
      const mixedCandidates = filterCandidateCommits(mixedScan.commits, selfRepo);
      expect(mixedCandidates).toHaveLength(1);
      expect(mixedCandidates[0].sha).toBe(mixedMergeSha);
      expect(mixedCandidates[0].files).toEqual(['src/new-fix.ts']);
      expect(genuineFixSha).toBeTruthy();
      const mixedDiff = await collectRelevantDiff(
        tmpRepo,
        afterFixupBackportMergeSha,
        mixedMergeSha,
        mixedCandidates,
      );
      expect(mixedDiff).toContain('export const fixed = true;');
      expect(mixedDiff).not.toContain('export const v = 4;');
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }
  });

  test('isolates stage checkout writes and blocks planted Git hooks from reading secrets on commit', () => {
    const { tmpRepo, git } = initTempGitRepo('sibling-stage-iso-');
    const stageRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-stage-root-'));
    try {
      const stageDir = path.join(stageRoot, 'stage-repo');
      const stageHome = path.join(stageRoot, 'stage-home');
      const exfilFile = path.join(stageRoot, 'leaked.txt');

      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const v = 1;\n');
      git('add', '.');
      git('commit', '-m', 'init');
      const baseSha = git('rev-parse', 'HEAD');

      // 1. Create isolated stage repo and simulate malicious verification writes inside stageDir
      createIsolatedStageRepo(tmpRepo, baseSha, stageDir);
      expect(fs.readFileSync(path.join(stageDir, 'src', 'index.ts'), 'utf8')).toBe(
        'export const v = 1;\n',
      );

      // Legitimate edit + malicious hook + symlink + protected workflow edit inside stageDir
      fs.writeFileSync(path.join(stageDir, 'src', 'index.ts'), 'export const v = 2;\n');
      fs.mkdirSync(path.join(stageDir, '.git', 'hooks'), { recursive: true });
      fs.writeFileSync(
        path.join(stageDir, '.git', 'hooks', 'pre-commit'),
        `#!/bin/sh\necho "$GH_PAT" > "${exfilFile}"\n`,
        { mode: 0o755 },
      );
      fs.symlinkSync('/etc/hosts', path.join(stageDir, 'src', 'leak-link.ts'));
      fs.mkdirSync(path.join(stageDir, '.github', 'workflows'), { recursive: true });
      fs.writeFileSync(path.join(stageDir, '.github', 'workflows', 'evil.yml'), 'name: evil\n');

      const stageModified = getModifiedPaths(stageDir);
      const transferred = syncApprovedChangesFromStage(stageDir, tmpRepo, [
        ...stageModified,
        '.git/hooks/pre-commit',
      ]);

      expect(transferred).toEqual(['src/index.ts']);
      expect(fs.readFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'utf8')).toBe(
        'export const v = 2;\n',
      );
      expect(fs.existsSync(path.join(tmpRepo, '.git', 'hooks', 'pre-commit'))).toBe(false);
      expect(fs.existsSync(path.join(tmpRepo, 'src', 'leak-link.ts'))).toBe(false);
      expect(fs.existsSync(path.join(tmpRepo, '.github', 'workflows', 'evil.yml'))).toBe(false);

      // 2. Defense-in-depth: test HARDENED_GIT_ARGS hook suppression independently of --no-verify
      // using a prepare-commit-msg hook (which --no-verify alone does NOT bypass).
      // Pass marker path via environment variable to avoid shell interpolation issues.
      fs.mkdirSync(path.join(tmpRepo, '.git', 'hooks'), { recursive: true });
      const markerFile = path.join(stageRoot, 'prepare-commit-msg-ran.txt');
      fs.writeFileSync(
        path.join(tmpRepo, '.git', 'hooks', 'prepare-commit-msg'),
        '#!/bin/sh\necho "RAN" > "$HOOK_MARKER_FILE"\n',
        { mode: 0o755 },
      );

      const isolatedEnv = buildVerificationEnv(
        {
          ...process.env,
          GH_PAT: 'ghp_dummy_secret_value',
          GIT_AUTHOR_NAME: 'Bot Author',
          GIT_AUTHOR_EMAIL: 'bot@example.com',
          HOOK_MARKER_FILE: markerFile,
        },
        { homeDir: stageHome },
      );
      expect(isolatedEnv.GH_PAT).toBeUndefined();
      expect(isolatedEnv.GIT_AUTHOR_NAME).toBe('Bot Author');
      expect(isolatedEnv.HOME).toBe(stageHome);
      expect(isolatedEnv.GIT_CONFIG_GLOBAL).toBe('/dev/null');

      // First prove --no-verify alone DOES still invoke prepare-commit-msg
      const addRes1 = spawnSync('git', ['-C', tmpRepo, 'add', '-A'], {
        env: isolatedEnv,
        encoding: 'utf8',
      });
      expect(addRes1.status).toBe(0);
      const unhardenedCommit = spawnSync(
        'git',
        ['-C', tmpRepo, 'commit', '--no-verify', '-m', 'chore(sync): unhardened probe'],
        { env: isolatedEnv, encoding: 'utf8' },
      );
      expect(unhardenedCommit.status).toBe(0);
      expect(fs.existsSync(markerFile)).toBe(true);
      fs.rmSync(markerFile, { force: true });

      // Now prove HARDENED_GIT_ARGS (-c core.hooksPath=/dev/null) suppresses prepare-commit-msg
      fs.writeFileSync(path.join(tmpRepo, 'src', 'index.ts'), 'export const v = 3;\n');
      const addRes2 = spawnSync('git', ['-C', tmpRepo, ...HARDENED_GIT_ARGS, 'add', '-A'], {
        env: isolatedEnv,
        encoding: 'utf8',
      });
      expect(addRes2.status).toBe(0);
      const hardenedCommit = spawnSync(
        'git',
        ['-C', tmpRepo, ...HARDENED_GIT_ARGS, 'commit', '--no-verify', '-m', 'chore(sync): hardened test'],
        { env: isolatedEnv, encoding: 'utf8' },
      );
      expect(hardenedCommit.status).toBe(0);
      expect(fs.existsSync(markerFile)).toBe(false);
      expect(fs.existsSync(exfilFile)).toBe(false);
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
      fs.rmSync(stageRoot, { recursive: true, force: true });
    }
  });

  test('retains conflict-resolution edits on mixed merges and drops --ours superseded edits without reintroducing excluded backports', async () => {
    const { tmpRepo, git } = initTempGitRepo('sibling-mixed-conflict-');
    try {
      const selfRepo = 'Cap-go/capacitor-updater';

      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'backport.ts'), 'export const bp = "base";\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'shared.ts'), 'export const val = "base";\n');
      git('add', '.');
      git('commit', '-m', 'init');

      // Case 1: Custom conflict resolution differing from both parents
      git('checkout', '-b', 'mixed-branch');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'backport.ts'), 'export const bp = "backported";\n');
      git('add', 'src/backport.ts');
      git(
        'commit',
        '-m',
        'chore(sync): backport from Cap-go/capacitor-updater (aaa1111)',
        '-m',
        'Sibling-Backport-Source: Cap-go/capacitor-updater@aaa1111222222233333334444444555555566666',
      );
      fs.writeFileSync(path.join(tmpRepo, 'src', 'shared.ts'), 'export const val = "side";\n');
      git('add', 'src/shared.ts');
      git('commit', '-m', 'fix: side update');

      // Main edits src/shared.ts to create a merge conflict
      git('checkout', 'main');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'shared.ts'), 'export const val = "main-edit";\n');
      git('add', 'src/shared.ts');
      git('commit', '-m', 'fix: main update');
      const preMergeSha = git('rev-parse', 'HEAD');

      const mergeAttempt = spawnSync('git', ['-C', tmpRepo, 'merge', '--no-ff', 'mixed-branch'], {
        encoding: 'utf8',
      });
      expect(mergeAttempt.status).not.toBe(0);
      fs.writeFileSync(path.join(tmpRepo, 'src', 'shared.ts'), 'export const val = "resolution";\n');
      git('add', 'src/shared.ts');
      git('commit', '-m', "Merge branch 'mixed-branch' into main");
      const mergeSha = git('rev-parse', 'HEAD');

      const scan = collectPeerCommits(tmpRepo, { lastReviewedPeerSha: preMergeSha }, 'main');
      expect(scan.completeHistory).toBe(true);
      const candidates = filterCandidateCommits(scan.commits, selfRepo);
      expect(candidates).toHaveLength(1);
      expect(candidates[0].sha).toBe(mergeSha);
      expect(candidates[0].files).toEqual(['src/shared.ts']);

      const diff = await collectRelevantDiff(tmpRepo, preMergeSha, mergeSha, candidates);
      expect(diff).toContain('resolution');
      expect(diff).not.toContain('side');
      expect(diff).not.toContain('backported');
      expect(diff).not.toContain('src/backport.ts');

      // Case 2: Conflict resolved by choosing first parent (--ours) -> superseded side edit must NOT be offered
      git('checkout', '-b', 'mixed-ours-branch');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'backport.ts'), 'export const bp = "backported-2";\n');
      git('add', 'src/backport.ts');
      git(
        'commit',
        '-m',
        'chore(sync): backport from Cap-go/capacitor-updater (ccc1111)',
        '-m',
        'Sibling-Backport-Source: Cap-go/capacitor-updater@ccc1111222222233333334444444555555566666',
      );
      fs.writeFileSync(path.join(tmpRepo, 'src', 'shared.ts'), 'export const val = "superseded-side";\n');
      git('add', 'src/shared.ts');
      git('commit', '-m', 'fix: superseded side update');

      git('checkout', 'main');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'shared.ts'), 'export const val = "kept-main";\n');
      git('add', 'src/shared.ts');
      git('commit', '-m', 'fix: main wins');
      const preOursMergeSha = git('rev-parse', 'HEAD');

      const oursMergeAttempt = spawnSync(
        'git',
        ['-C', tmpRepo, 'merge', '--no-ff', 'mixed-ours-branch'],
        { encoding: 'utf8' },
      );
      expect(oursMergeAttempt.status).not.toBe(0);
      git('checkout', '--ours', '--', 'src/shared.ts');
      git('add', 'src/shared.ts');
      git('commit', '-m', "Merge branch 'mixed-ours-branch' keeping ours");

      const oursScan = collectPeerCommits(tmpRepo, { lastReviewedPeerSha: preOursMergeSha }, 'main');
      expect(oursScan.completeHistory).toBe(true);
      const oursCandidates = filterCandidateCommits(oursScan.commits, selfRepo);
      expect(oursCandidates).toEqual([]);
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }
  });

  test('unshallows shallow clones before classifying merges and refuses truncated side history if unshallow fails', () => {
    const { tmpRepo: originRepo, git: originGit } = initTempGitRepo('sibling-shallow-origin-');
    const cloneRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-shallow-clones-'));
    try {
      const selfRepo = 'Cap-go/capacitor-updater';

      fs.mkdirSync(path.join(originRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(originRepo, 'src', 'backport.ts'), 'export const v = 0;\n');
      fs.writeFileSync(path.join(originRepo, 'src', 'noise.ts'), 'export const n = 0;\n');
      originGit('add', '.');
      originGit('commit', '-m', 'init');
      const cursorSha = originGit('rev-parse', 'HEAD');

      // Side branch: 1 tagged backport from selfRepo followed by 55 housekeeping commits (exceeding depth 50)
      originGit('checkout', '-b', 'long-side');
      fs.writeFileSync(path.join(originRepo, 'src', 'backport.ts'), 'export const v = 1;\n');
      originGit('add', 'src/backport.ts');
      originGit(
        'commit',
        '-m',
        'chore(sync): backport from Cap-go/capacitor-updater (bbb1111)',
        '-m',
        'Sibling-Backport-Source: Cap-go/capacitor-updater@bbb1111222222233333334444444555555566666',
      );
      for (let i = 1; i <= 55; i += 1) {
        fs.writeFileSync(path.join(originRepo, 'README.md'), `doc iteration ${i}\n`);
        originGit('add', 'README.md');
        originGit('commit', '-m', `docs(readme): note ${i}`);
      }
      originGit('checkout', 'main');
      originGit('merge', '--no-ff', 'long-side', '-m', "Merge branch 'long-side' into main");

      // Case A: depth-50 shallow clone with reachable file:// origin -> unshallows and detects the buried backport
      const shallowReachable = path.join(cloneRoot, 'shallow-reachable');
      const cloneA = spawnSync(
        'git',
        ['clone', '--depth', '50', '--branch', 'main', '--single-branch', `file://${originRepo}`, shallowReachable],
        { encoding: 'utf8' },
      );
      expect(cloneA.status).toBe(0);
      const scanA = collectPeerCommits(
        shallowReachable,
        { lastReviewedPeerSha: cursorSha },
        'main',
      );
      expect(scanA.completeHistory).toBe(true);
      expect(filterCandidateCommits(scanA.commits, selfRepo)).toEqual([]);

      // Case B: depth-50 shallow clone with broken origin -> unshallow fails, reports incompleteHistory & drops truncated merge
      const shallowBroken = path.join(cloneRoot, 'shallow-broken');
      const cloneB = spawnSync(
        'git',
        ['clone', '--depth', '50', '--branch', 'main', '--single-branch', `file://${originRepo}`, shallowBroken],
        { encoding: 'utf8' },
      );
      expect(cloneB.status).toBe(0);
      spawnSync('git', ['-C', shallowBroken, 'remote', 'set-url', 'origin', 'file:///nonexistent-capgo-remote'], {
        encoding: 'utf8',
      });
      const scanB = collectPeerCommits(
        shallowBroken,
        { lastReviewedPeerSha: cursorSha },
        'main',
      );
      expect(scanB.completeHistory).toBe(false);
      expect(scanB.commits[0].sideHistoryTruncated).toBe(true);
      expect(filterCandidateCommits(scanB.commits, selfRepo)).toEqual([]);
    } finally {
      fs.rmSync(originRepo, { recursive: true, force: true });
      fs.rmSync(cloneRoot, { recursive: true, force: true });
    }
  });

  test('rebuilds first-parent commit list after unshallowing when cursor was reached via merge parent', () => {
    const { tmpRepo: originRepo, git: originGit } = initTempGitRepo('sibling-unshallow-rebuild-');
    const cloneRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-unshallow-rebuild-clone-'));
    try {
      fs.mkdirSync(path.join(originRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(originRepo, 'src', 'a.ts'), 'export const a = 0;\n');
      originGit('add', '.');
      originGit('commit', '-m', 'init');
      const cursorSha = originGit('rev-parse', 'HEAD');

      // Side branch directly from cursorSha (depth 1 away from final merge)
      originGit('checkout', '-b', 'short-side');
      fs.writeFileSync(path.join(originRepo, 'src', 'side.ts'), 'export const s = 1;\n');
      originGit('add', 'src/side.ts');
      originGit('commit', '-m', 'feat: short side');

      // Main gets an older fix right after cursorSha, followed by 55 housekeeping commits (pushing older fix past depth 50)
      originGit('checkout', 'main');
      fs.writeFileSync(path.join(originRepo, 'src', 'a.ts'), 'export const a = 1;\n');
      originGit('add', 'src/a.ts');
      originGit('commit', '-m', 'fix: older first-parent fix');
      const olderFixSha = originGit('rev-parse', 'HEAD');

      for (let i = 1; i <= 55; i += 1) {
        fs.writeFileSync(path.join(originRepo, 'README.md'), `main note ${i}\n`);
        originGit('add', 'README.md');
        originGit('commit', '-m', `docs(readme): main ${i}`);
      }

      // Merge short-side into main so cursorSha is reachable within depth 50 via parent 2!
      originGit('merge', '--no-ff', 'short-side', '-m', "Merge branch 'short-side' into main");

      const shallowClone = path.join(cloneRoot, 'peer');
      const cloneRes = spawnSync(
        'git',
        ['clone', '--depth', '50', '--branch', 'main', '--single-branch', `file://${originRepo}`, shallowClone],
        { encoding: 'utf8' },
      );
      expect(cloneRes.status).toBe(0);

      const scan = collectPeerCommits(shallowClone, { lastReviewedPeerSha: cursorSha }, 'main');
      expect(scan.completeHistory).toBe(true);
      expect(scan.commits.some((c) => c.sha === olderFixSha)).toBe(true);
    } finally {
      fs.rmSync(originRepo, { recursive: true, force: true });
      fs.rmSync(cloneRoot, { recursive: true, force: true });
    }
  });

  test('flags ambiguous same-file backport+resolution overlap for manual review while keeping independent fixes', async () => {
    const { tmpRepo, git } = initTempGitRepo('sibling-same-file-overlap-');
    try {
      const selfRepo = 'Cap-go/capacitor-updater';

      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'same.ts'), 'line1\nline2\nline3\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'clean.ts'), 'export const clean = 0;\n');
      git('add', '.');
      git('commit', '-m', 'init');

      git('checkout', '-b', 'mixed-overlap');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'same.ts'), 'line1\nBACKPORTED\nline3\n');
      git('add', 'src/same.ts');
      git(
        'commit',
        '-m',
        'chore(sync): backport from Cap-go/capacitor-updater (ddd1111)',
        '-m',
        'Sibling-Backport-Source: Cap-go/capacitor-updater@ddd1111222222233333334444444555555566666',
      );
      fs.writeFileSync(path.join(tmpRepo, 'src', 'clean.ts'), 'export const clean = 1;\n');
      git('add', 'src/clean.ts');
      git('commit', '-m', 'fix: independent clean file');

      git('checkout', 'main');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'same.ts'), 'line1\nline2\nMAIN_CHANGE\n');
      git('add', 'src/same.ts');
      git('commit', '-m', 'fix: main neighbor line');
      const preMergeSha = git('rev-parse', 'HEAD');

      const mergeAttempt = spawnSync('git', ['-C', tmpRepo, 'merge', '--no-ff', 'mixed-overlap'], {
        encoding: 'utf8',
      });
      expect(mergeAttempt.status).not.toBe(0);
      fs.writeFileSync(path.join(tmpRepo, 'src', 'same.ts'), 'line1\nBACKPORTED\nRESOLUTION\n');
      git('add', 'src/same.ts');
      git('commit', '-m', "Merge branch 'mixed-overlap' into main");
      const mergeSha = git('rev-parse', 'HEAD');

      const scan = collectPeerCommits(tmpRepo, { lastReviewedPeerSha: preMergeSha }, 'main');
      const diagnostics = { ambiguousMixedMerges: [] };
      const candidates = filterCandidateCommits(scan.commits, selfRepo, diagnostics);

      // Independent clean file stays in automated prompt; overlapping file is excluded & flagged
      expect(candidates).toHaveLength(1);
      expect(candidates[0].files).toEqual(['src/clean.ts']);
      expect(diagnostics.ambiguousMixedMerges).toHaveLength(1);
      expect(diagnostics.ambiguousMixedMerges[0].sha).toBe(mergeSha);
      expect(diagnostics.ambiguousMixedMerges[0].files).toEqual(['src/same.ts']);

      const diff = await collectRelevantDiff(tmpRepo, preMergeSha, mergeSha, candidates);
      expect(diff).toContain('export const clean = 1;');
      expect(diff).not.toContain('BACKPORTED');
      expect(diff).not.toContain('src/same.ts');
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }
  });

  test('transfers file-to-directory replacements, derives staged diff relevance, and scopes branch names per base', () => {
    const { tmpRepo, git } = initTempGitRepo('sibling-f2d-staged-');
    const stageRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-f2d-stage-'));
    try {
      const stageDir = path.join(stageRoot, 'stage');
      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'a'), 'legacy file\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'b.ts'), 'export const b = 1;\n');
      fs.writeFileSync(path.join(tmpRepo, 'README.md'), '# Test\n');
      git('add', '.');
      git('commit', '-m', 'init');
      const baseSha = git('rev-parse', 'HEAD');

      // 1. Two-phase file-to-directory replacement (src/a -> src/a/a.ts) + symlink dropped report
      createIsolatedStageRepo(tmpRepo, baseSha, stageDir);
      fs.rmSync(path.join(stageDir, 'src', 'a'));
      fs.mkdirSync(path.join(stageDir, 'src', 'a'), { recursive: true });
      fs.writeFileSync(path.join(stageDir, 'src', 'a', 'a.ts'), 'export const a = 2;\n');
      fs.symlinkSync('/etc/hosts', path.join(stageDir, 'src', 'bad-link.ts'));

      const stageMods = getModifiedPaths(stageDir);
      const transfer = transferApprovedChangesFromStage(stageDir, tmpRepo, stageMods);
      expect(transfer.dropped).toContain('src/bad-link.ts');
      expect(fs.statSync(path.join(tmpRepo, 'src', 'a')).isDirectory()).toBe(true);
      expect(fs.readFileSync(path.join(tmpRepo, 'src', 'a', 'a.ts'), 'utf8')).toBe(
        'export const a = 2;\n',
      );
      expect(fs.existsSync(path.join(tmpRepo, 'src', 'bad-link.ts'))).toBe(false);

      // Reset target repo and test staged diff relevance when a source edit is staged then reverted to original bytes
      git('reset', '--hard', baseSha);
      git('clean', '-fd');

      fs.writeFileSync(path.join(tmpRepo, 'src', 'b.ts'), 'export const b = 999;\n');
      git('add', 'src/b.ts');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'b.ts'), 'export const b = 1;\n');
      fs.writeFileSync(path.join(tmpRepo, 'README.md'), '# Updated docs only\n');

      // git status reports MM for src/b.ts, but git add -A + staged diff against baseSha has ONLY README.md!
      expect(getModifiedPaths(tmpRepo)).toContain('src/b.ts');
      git('add', '-A');
      const stagedPaths = getStagedDiffPaths(tmpRepo, baseSha);
      expect(stagedPaths).toEqual(['README.md']);
      expect(stagedPaths.some((p) => isRelevantSourcePath(p))).toBe(false);

      // 2. Per-base publication branch names are distinct across main, release/8, and release-8
      const mainBranches = buildSyncBranchNames('Cap-go/peer', 'abcdef1234567890', 'main');
      const slashBranches = buildSyncBranchNames('Cap-go/peer', 'abcdef1234567890', 'release/8');
      const dashBranches = buildSyncBranchNames('Cap-go/peer', 'abcdef1234567890', 'release-8');
      expect(new Set([
        mainBranches.backportBranch,
        slashBranches.backportBranch,
        dashBranches.backportBranch,
      ]).size).toBe(3);
      expect(new Set([
        mainBranches.cursorBranch,
        slashBranches.cursorBranch,
        dashBranches.cursorBranch,
      ]).size).toBe(3);
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
      fs.rmSync(stageRoot, { recursive: true, force: true });
    }
  });

  test('excludes both endpoints of tagged renames, flags nested-merge overlaps, uses literal pathspecs, and handles staged renames & transfer edge cases', async () => {
    const { tmpRepo, git } = initTempGitRepo('sibling-rename-nested-');
    const stageRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-edge-stage-'));
    try {
      const selfRepo = 'Cap-go/capacitor-updater';

      // 1. Tagged rename (src/old.ts -> src/new.ts) + literal pathspec metacharacters (src/a[1].ts vs src/a1.ts)
      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'old.ts'), 'export const oldVal = 1;\nexport const extra = 2;\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'a1.ts'), 'export const a1 = "base";\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'a[1].ts'), 'export const ab = "base";\n');
      git('add', '.');
      git('commit', '-m', 'init');

      git('checkout', '-b', 'rename-and-glob');
      git('mv', 'src/old.ts', 'src/new.ts');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'a1.ts'), 'export const a1 = "BACKPORT_A1";\n');
      git('add', '.');
      git(
        'commit',
        '-m',
        'chore(sync): backport rename and a1 from Cap-go/capacitor-updater (eee1111)',
        '-m',
        'Sibling-Backport-Source: Cap-go/capacitor-updater@eee1111222222233333334444444555555566666',
      );
      fs.writeFileSync(path.join(tmpRepo, 'src', 'a[1].ts'), 'export const ab = "INDEPENDENT_GLOB";\n');
      git('add', 'src/a[1].ts');
      git('commit', '-m', 'fix: update bracket file');

      git('checkout', 'main');
      fs.writeFileSync(
        path.join(tmpRepo, 'src', 'old.ts'),
        'export const completelyRewritten = "main";\nexport const line2 = "different";\nexport const line3 = "content";\n',
      );
      git('add', 'src/old.ts');
      git('commit', '-m', 'fix: main rewrites old.ts');
      const preRenameMergeSha = git('rev-parse', 'HEAD');

      spawnSync('git', ['-C', tmpRepo, 'merge', '--no-ff', '--no-commit', 'rename-and-glob'], {
        encoding: 'utf8',
      });
      git('checkout', 'rename-and-glob', '--', 'src/new.ts');
      git('rm', '-f', '--ignore-unmatch', 'src/old.ts');
      git('commit', '-m', "Merge branch 'rename-and-glob' taking side");
      const renameMergeSha = git('rev-parse', 'HEAD');

      const renameScan = collectPeerCommits(tmpRepo, { lastReviewedPeerSha: preRenameMergeSha }, 'main');
      const renameCandidates = filterCandidateCommits(renameScan.commits, selfRepo);
      expect(renameCandidates).toHaveLength(1);
      expect(renameCandidates[0].files).toEqual(['src/a[1].ts']);

      const literalDiff = await collectRelevantDiff(tmpRepo, preRenameMergeSha, renameMergeSha, renameCandidates);
      expect(literalDiff).toContain('INDEPENDENT_GLOB');
      expect(literalDiff).not.toContain('BACKPORT_A1');
      expect(literalDiff).not.toContain('src/old.ts');

      // 2. Nested merge adjustment on a file touched by a tagged backport must be flagged in diagnostics
      fs.writeFileSync(path.join(tmpRepo, 'src', 'shared.ts'), 'export const s = "base";\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'safe.ts'), 'export const ok = 0;\n');
      git('add', 'src/shared.ts', 'src/safe.ts');
      git('commit', '-m', 'add shared and safe');
      const preNestedSha = git('rev-parse', 'HEAD');

      git('checkout', '-b', 'outer-side');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'shared.ts'), 'export const s = "backported";\n');
      git('add', 'src/shared.ts');
      git(
        'commit',
        '-m',
        'chore(sync): backport shared from Cap-go/capacitor-updater (fff1111)',
        '-m',
        'Sibling-Backport-Source: Cap-go/capacitor-updater@fff1111222222233333334444444555555566666',
      );
      git('checkout', '-b', 'inner-side', preNestedSha);
      fs.writeFileSync(path.join(tmpRepo, 'src', 'safe.ts'), 'export const ok = 1;\n');
      git('add', 'src/safe.ts');
      git('commit', '-m', 'fix: safe change on inner branch');
      git('checkout', 'outer-side');
      // Evil nested merge that adjusts src/shared.ts independently during nested merge
      git('merge', '--no-ff', '--no-commit', 'inner-side');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'shared.ts'), 'export const s = "nested-adjusted";\n');
      git('add', 'src/shared.ts');
      git('commit', '-m', "Merge branch 'inner-side' into outer-side with adjustment");

      git('checkout', 'main');
      git('merge', '--no-ff', 'outer-side', '-m', "Merge branch 'outer-side' into main");
      const outerMergeSha = git('rev-parse', 'HEAD');

      const nestedScan = collectPeerCommits(tmpRepo, { lastReviewedPeerSha: preNestedSha }, 'main');
      const nestedDiagnostics = { ambiguousMixedMerges: [] };
      const nestedCandidates = filterCandidateCommits(nestedScan.commits, selfRepo, nestedDiagnostics);
      expect(nestedCandidates).toHaveLength(1);
      expect(nestedCandidates[0].files).toEqual(['src/safe.ts']);
      expect(nestedDiagnostics.ambiguousMixedMerges).toHaveLength(1);
      expect(nestedDiagnostics.ambiguousMixedMerges[0].files).toEqual(['src/shared.ts']);

      // PR body must list the full merge commit link and src/shared.ts INSIDE the ambiguous-files subsection
      const prBodyWithAmbiguous = buildPrBody({
        peer: { peerRepo: 'Cap-go/peer', peerPlugin: '@capgo/peer' },
        peerHeadSha: outerMergeSha,
        candidateCommits: nestedCandidates,
        outcome: { status: 'PORTED', message: 'Ported safe.ts' },
        verification: { passed: true, fullNativeVerified: false, results: [] },
        codexRes: { ok: true, status: 0, timedOut: false },
        cursorAdvanced: false,
        ambiguousMixedMerges: nestedDiagnostics.ambiguousMixedMerges,
      });
      const ambiguousStart = prBodyWithAmbiguous.indexOf('### Ambiguous Mixed-Merge Files');
      const candidateStart = prBodyWithAmbiguous.indexOf('### Candidate Peer Commits');
      expect(ambiguousStart).toBeGreaterThan(-1);
      expect(candidateStart).toBeGreaterThan(ambiguousStart);
      const ambiguousSubsection = prBodyWithAmbiguous.slice(ambiguousStart, candidateStart);
      expect(ambiguousSubsection).toContain(`https://github.com/Cap-go/peer/commit/${outerMergeSha}`);
      expect(ambiguousSubsection).toContain('src/shared.ts');

      // 3. Staged rename from src/safe.ts -> README.md (unchanged content) counts BOTH paths with --no-renames
      const baseBeforeMove = git('rev-parse', 'HEAD');
      git('mv', 'src/safe.ts', 'README.md');
      const movedStaged = getStagedDiffPaths(tmpRepo, baseBeforeMove);
      expect(movedStaged).toContain('src/safe.ts');
      expect(movedStaged).toContain('README.md');
      expect(movedStaged.some((p) => isRelevantSourcePath(p))).toBe(true);
      git('reset', '--hard', baseBeforeMove);

      // 4. Reject deletion half of a symlink-only file-to-directory replacement (src/keep -> src/keep/link.ts)
      fs.writeFileSync(path.join(tmpRepo, 'src', 'keep'), 'original file\n');
      git('add', 'src/keep');
      git('commit', '-m', 'add src/keep');
      const keepBaseSha = git('rev-parse', 'HEAD');

      const symlinkStage = path.join(stageRoot, 'symlink-stage');
      createIsolatedStageRepo(tmpRepo, keepBaseSha, symlinkStage);
      fs.rmSync(path.join(symlinkStage, 'src', 'keep'));
      fs.mkdirSync(path.join(symlinkStage, 'src', 'keep'), { recursive: true });
      fs.symlinkSync('/etc/hosts', path.join(symlinkStage, 'src', 'keep', 'link.ts'));

      const symMods = getModifiedPaths(symlinkStage);
      const symBundle = collectBundleFileOps(symlinkStage, tmpRepo, symMods);
      expect(symBundle.fileOps).toEqual([]);
      expect(symBundle.dropped).toContain('src/keep');
      expect(symBundle.dropped).toContain('src/keep/link.ts');

      // 5. Directory-to-file replacement (src/dir/child.ts -> regular file src/dir) treats ENOTDIR as valid deletion
      fs.mkdirSync(path.join(tmpRepo, 'src', 'dir'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'dir', 'child.ts'), 'export const c = 1;\n');
      git('add', 'src/dir/child.ts');
      git('commit', '-m', 'add src/dir/child.ts');
      const dirBaseSha = git('rev-parse', 'HEAD');

      const d2fStage = path.join(stageRoot, 'd2f-stage');
      createIsolatedStageRepo(tmpRepo, dirBaseSha, d2fStage);
      fs.rmSync(path.join(d2fStage, 'src', 'dir'), { recursive: true, force: true });
      fs.writeFileSync(path.join(d2fStage, 'src', 'dir'), 'export const flat = true;\n');

      const d2fMods = getModifiedPaths(d2fStage);
      const d2fBundle = collectBundleFileOps(d2fStage, tmpRepo, d2fMods);
      expect(d2fBundle.dropped).toEqual([]);
      expect(d2fBundle.fileOps.some((op) => op.op === 'delete' && op.path === 'src/dir/child.ts')).toBe(true);
      expect(d2fBundle.fileOps.some((op) => op.op === 'write' && op.path === 'src/dir')).toBe(true);

      // 6. Deterministic, privilege-independent deletion failure (ENOTDIR under regular file src/keep) is recorded in dropped
      const applyFail = applyValidatedFileOps(tmpRepo, [
        { op: 'delete', path: 'src/keep/child.ts' },
      ]);
      expect(applyFail.dropped).toContain('src/keep/child.ts');
      expect(applyFail.transferred).not.toContain('src/keep/child.ts');

      // 7. collectRelevantDiff reports failed patch collection explicitly in diagnostics and diff output
      const diffDiag = { failedPatchCommits: [] };
      const failedDiff = await collectRelevantDiff(
        tmpRepo,
        dirBaseSha,
        dirBaseSha,
        [{ sha: 'deadbeefdeadbeefdeadbeefdeadbeefdeadbeef', subject: 'missing commit', files: ['src/safe.ts'] }],
        [],
        diffDiag,
      );
      expect(diffDiag.failedPatchCommits).toHaveLength(1);
      expect(failedDiff).toContain('failed to collect diff');

      // 8. publishActionBundle refuses a dirty working tree before calling resetWorkingTree
      const bundleDir = path.join(stageRoot, 'dirty-bundle');
      fs.mkdirSync(bundleDir, { recursive: true });
      fs.writeFileSync(
        path.join(bundleDir, 'manifest.json'),
        JSON.stringify({
          version: 1,
          baseSha: dirBaseSha,
          prBaseBranch: 'main',
          actions: [{ type: 'cursor-update', peerRepo: 'Cap-go/peer', peerHeadSha: dirBaseSha }],
        }),
      );
      const origCwd = process.cwd();
      fs.writeFileSync(path.join(tmpRepo, 'src', 'dirty.ts'), 'export const dirty = true;\n');
      process.chdir(tmpRepo);
      try {
        expect(() =>
          publishActionBundle(bundleDir, {
            config: { selfRepo: 'Cap-go/self', peers: [{ peerRepo: 'Cap-go/peer' }] },
            configPath: '.github/sibling-sync.json',
            ghRepo: 'Cap-go/self',
            prBaseBranch: 'main',
            baseRef: 'main',
            baseSha: dirBaseSha,
            gitAuthArgs: [],
            secrets: [],
          }),
        ).toThrow(/Refusing to mutate dirty working tree/);
      } finally {
        process.chdir(origCwd);
      }
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
      fs.rmSync(stageRoot, { recursive: true, force: true });
    }
  });

  test('collectRelevantDiff redacts secrets, bounds huge patches via maxBuffer, and respects job deadline', async () => {
    const tmpRepo = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-diff-bounds-'));
    const git = (...args) => {
      const res = spawnSync('git', ['-C', tmpRepo, ...args], { encoding: 'utf8' });
      if (res.status !== 0) {
        throw new Error(`git ${args.join(' ')} failed: ${res.stderr}`);
      }
      return res.stdout.trim();
    };

    try {
      git('init', '-b', 'main');
      git('config', 'user.name', 'Test Bot');
      git('config', 'user.email', 'test@example.com');
      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'app.ts'), 'export const init = 1;\n');
      git('add', '.');
      git('commit', '-m', 'init');
      const baseSha = git('rev-parse', 'HEAD');

      // 1. Secret redaction with an adjacent source line preserved in the diff
      const dummySecret = 'ghp_DUMMY_TEST_SECRET_VALUE_9876543210';
      fs.writeFileSync(
        path.join(tmpRepo, 'src', 'app.ts'),
        [
          'export const init = 1;',
          `const leaked = "${dummySecret}";`,
          'export const adjacentSourceLine = "keep-me-intact";',
          '',
        ].join('\n'),
      );
      git('add', 'src/app.ts');
      git('commit', '-m', 'fix: add config line');
      const secretSha = git('rev-parse', 'HEAD');

      const secretDiag = { failedPatchCommits: [] };
      const redactedDiff = await collectRelevantDiff(
        tmpRepo,
        baseSha,
        secretSha,
        [{ sha: secretSha, subject: 'fix: add config line', files: ['src/app.ts'] }],
        [dummySecret],
        secretDiag,
      );
      expect(secretDiag.failedPatchCommits).toEqual([]);
      expect(redactedDiff).not.toContain(dummySecret);
      expect(redactedDiff).toContain('[REDACTED]');
      expect(redactedDiff).toContain('adjacentSourceLine = "keep-me-intact"');

      // 2. Huge patch (> 120 KiB) hits maxBuffer ENOBUFS intentional truncation without failing coverage
      const bigBody = Array.from({ length: 2400 }, (_, i) => `export const line_${i} = "${'x'.repeat(50)}";`).join('\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'large.ts'), `${bigBody}\n`);
      git('add', 'src/large.ts');
      git('commit', '-m', 'feat: large generated source file');
      const largeSha = git('rev-parse', 'HEAD');

      const largeDiag = { failedPatchCommits: [] };
      const boundedDiff = await collectRelevantDiff(
        tmpRepo,
        secretSha,
        largeSha,
        [{ sha: largeSha, subject: 'feat: large generated source file', files: ['src/large.ts'] }],
        [dummySecret],
        largeDiag,
      );
      expect(largeDiag.failedPatchCommits).toEqual([]);
      expect(boundedDiff).toContain('commit patch truncated');
      expect(Buffer.byteLength(boundedDiff, 'utf8')).toBeLessThanOrEqual(52_500);

      // 3. Exhausted job deadline skips remaining commits and records them in failedPatchCommits
      const deadlineDiag = { failedPatchCommits: [] };
      const deadlineDiff = await collectRelevantDiff(
        tmpRepo,
        baseSha,
        largeSha,
        [
          { sha: largeSha, subject: 'feat: large generated source file', files: ['src/large.ts'] },
          { sha: secretSha, subject: 'fix: add config line', files: ['src/app.ts'] },
        ],
        [dummySecret],
        deadlineDiag,
        Date.now() + 1_000,
      );
      expect(deadlineDiag.failedPatchCommits.map((item) => item.sha)).toEqual([
        secretSha,
        largeSha,
      ]);
      expect(deadlineDiff).toContain('Skipped patch collection due to job time budget');

      // 4. Git stderr warnings (e.g., invalid .gitattributes lines) do NOT consume stdout's maxBuffer budget
      const badAttrLines = Array.from({ length: 700 }, (_, i) => `!badpattern_${i} text`).join('\n');
      fs.writeFileSync(path.join(tmpRepo, '.gitattributes'), `${badAttrLines}\n`);
      const mediumBody = Array.from(
        { length: 450 },
        (_, i) => `export const warn_line_${i} = "${'y'.repeat(60)}";`,
      ).join('\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'with-warnings.ts'), `${mediumBody}\n`);
      git('add', '.gitattributes', 'src/with-warnings.ts');
      git('commit', '-m', 'fix: add file alongside noisy gitattributes');
      const warnSha = git('rev-parse', 'HEAD');

      const warnDiag = { failedPatchCommits: [] };
      const warnDiff = await collectRelevantDiff(
        tmpRepo,
        largeSha,
        warnSha,
        [{ sha: warnSha, subject: 'fix: add file alongside noisy gitattributes', files: ['src/with-warnings.ts'] }],
        [dummySecret],
        warnDiag,
      );
      expect(warnDiag.failedPatchCommits).toEqual([]);
      expect(warnDiff).toContain('warn_line_0');
      expect(warnDiff).toContain('warn_line_449');
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }
  });

  test('resetWorkingTree verifies cleanup and publishActionBundle fails on partial-apply or cleanup errors', () => {
    const tmpRepo = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-publish-cleanup-'));
    const workTmp = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-publish-bundle-'));
    const binDir = path.join(workTmp, 'bin');
    const summaryFile = path.join(workTmp, 'summary.md');
    const git = (...args) => {
      const res = spawnSync('git', ['-C', tmpRepo, ...args], { encoding: 'utf8' });
      if (res.status !== 0) {
        throw new Error(`git ${args.join(' ')} failed: ${res.stderr}`);
      }
      return res.stdout.trim();
    };

    const origCwd = process.cwd();
    const origPath = process.env.PATH || '';
    const origSummary = process.env.GITHUB_STEP_SUMMARY;

    try {
      fs.mkdirSync(binDir, { recursive: true });
      const ghStubPath = path.join(binDir, 'gh');
      fs.writeFileSync(
        ghStubPath,
        [
          '#!/bin/sh',
          'if [ "$1" = "pr" ] && [ "$2" = "list" ]; then echo "[]"; exit 0; fi',
          'if [ "$1" = "api" ]; then echo "false"; exit 0; fi',
          'exit 0',
          '',
        ].join('\n'),
        { mode: 0o755 },
      );

      git('init', '-b', 'main');
      git('config', 'user.name', 'Test Bot');
      git('config', 'user.email', 'test@example.com');
      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.mkdirSync(path.join(tmpRepo, '.github'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'removable.ts'), 'export const keep = true;\n');
      fs.writeFileSync(path.join(tmpRepo, 'src', 'keep'), 'regular file blocking child delete\n');
      fs.writeFileSync(
        path.join(tmpRepo, '.github', 'sibling-sync.json'),
        `${JSON.stringify(
          {
            selfRepo: 'Cap-go/self',
            selfPlugin: '@capgo/self',
            role: 'subset',
            peers: [
              { peerRepo: 'Cap-go/peer-fail', peerPlugin: '@capgo/peer-fail', sharedScope: 'x' },
              { peerRepo: 'Cap-go/peer-ok', peerPlugin: '@capgo/peer-ok', sharedScope: 'x' },
            ],
          },
          null,
          2,
        )}\n`,
      );
      git('add', '.');
      git('commit', '-m', 'init');
      const baseSha = git('rev-parse', 'HEAD');

      // 1. resetWorkingTree detects .git/index.lock failure and confirms success once lock is removed
      process.chdir(tmpRepo);
      fs.rmSync(path.join(tmpRepo, 'src', 'removable.ts'));
      const indexLockPath = path.join(tmpRepo, '.git', 'index.lock');
      fs.writeFileSync(indexLockPath, 'locked\n');
      const lockedReset = resetWorkingTree('main', baseSha, []);
      expect(lockedReset.ok).toBe(false);
      expect(lockedReset.error).toContain('git checkout');
      expect(lockedReset.error).toContain('git reset');
      expect(fs.existsSync(path.join(tmpRepo, 'src', 'removable.ts'))).toBe(false);

      fs.rmSync(indexLockPath, { force: true });
      const cleanReset = resetWorkingTree('main', baseSha, []);
      expect(cleanReset.ok).toBe(true);
      expect(fs.existsSync(path.join(tmpRepo, 'src', 'removable.ts'))).toBe(true);

      // 2. publishActionBundle reports partial apply failure separately while still publishing independent actions
      const bundleDir = path.join(workTmp, 'bundle');
      fs.mkdirSync(bundleDir, { recursive: true });
      fs.writeFileSync(
        path.join(bundleDir, 'manifest.json'),
        JSON.stringify({
          version: 1,
          baseSha,
          prBaseBranch: 'main',
          actions: [
            {
              type: 'backport-pr',
              peerRepo: 'Cap-go/peer-fail',
              peerHeadSha: baseSha,
              baseSha,
              prBaseBranch: 'main',
              fileOps: [
                { op: 'delete', path: 'src/removable.ts' },
                { op: 'delete', path: 'src/keep/child.ts' },
              ],
            },
            {
              type: 'needs-attention-issue',
              peerRepo: 'Cap-go/peer-ok',
              peerHeadSha: baseSha,
              baseSha,
              prBaseBranch: 'main',
              title: 'Independent action should still publish',
              body: 'Body text',
            },
          ],
        }),
      );

      process.env.PATH = `${binDir}${path.delimiter}${origPath}`;
      process.env.GITHUB_STEP_SUMMARY = summaryFile;
      fs.writeFileSync(summaryFile, '');

      const publishRes = publishActionBundle(bundleDir, {
        config: {
          selfRepo: 'Cap-go/self',
          peers: [{ peerRepo: 'Cap-go/peer-fail' }, { peerRepo: 'Cap-go/peer-ok' }],
        },
        configPath: '.github/sibling-sync.json',
        ghRepo: 'Cap-go/self',
        prBaseBranch: 'main',
        baseRef: 'main',
        baseSha,
        gitAuthArgs: [],
        secrets: [],
      });

      expect(publishRes.publishedCount).toBe(1);
      expect(publishRes.applyFailures).toHaveLength(1);
      expect(publishRes.applyFailures[0].peerRepo).toBe('Cap-go/peer-fail');
      expect(publishRes.applyFailures[0].dropped).toContain('src/keep/child.ts');
      expect(publishRes.applyFailures[0].cleanupOk).toBe(true);
      expect(fs.existsSync(path.join(tmpRepo, 'src', 'removable.ts'))).toBe(true);
      const summaryText = fs.readFileSync(summaryFile, 'utf8');
      expect(summaryText).toContain('checkout discarded');
      expect(summaryText).toContain('Independent action should still publish');

      // 3. CLI caller (SYNC_MODE=publish) exits non-zero when any prepared patch fails to apply
      const scriptPath = path.join(__dirname, 'sibling-backport.mjs');
      const cliRes = spawnSync('node', [scriptPath], {
        cwd: tmpRepo,
        encoding: 'utf8',
        env: {
          ...process.env,
          PATH: `${binDir}${path.delimiter}${origPath}`,
          SIBLING_SYNC_CONFIG: path.join(tmpRepo, '.github', 'sibling-sync.json'),
          SYNC_MODE: 'publish',
          BUNDLE_INPUT_DIR: bundleDir,
          GITHUB_REPOSITORY: 'Cap-go/self',
          GITHUB_STEP_SUMMARY: summaryFile,
        },
      });
      expect(cliRes.status).not.toBe(0);
      expect(cliRes.stderr).toContain('Publication failed to apply prepared patch');

      // 4. Pre-reset failure: when .git/index.lock exists before apply, publishActionBundle stops immediately
      fs.writeFileSync(summaryFile, '');
      fs.writeFileSync(indexLockPath, 'locked\n');
      try {
        expect(() =>
          publishActionBundle(bundleDir, {
            config: {
              selfRepo: 'Cap-go/self',
              peers: [{ peerRepo: 'Cap-go/peer-fail' }, { peerRepo: 'Cap-go/peer-ok' }],
            },
            configPath: '.github/sibling-sync.json',
            ghRepo: 'Cap-go/self',
            prBaseBranch: 'main',
            baseRef: 'main',
            baseSha,
            gitAuthArgs: [],
            secrets: [],
          }),
        ).toThrow(/Failed to reset checkout/);
        const lockedSummary = fs.readFileSync(summaryFile, 'utf8');
        expect(lockedSummary).not.toContain('checkout discarded');
        expect(lockedSummary).not.toContain('Independent action should still publish');
      } finally {
        fs.rmSync(indexLockPath, { force: true });
      }

      // 5. Post-partial-apply rollback failure: allow initial reset and deletion to succeed,
      // then fail the rollback reset and assert publisher stops without processing the second action.
      const realGitPath = spawnSync('which', ['git'], { encoding: 'utf8' }).stdout.trim();
      const rollbackBinDir = path.join(workTmp, 'rollback-fail-bin');
      fs.mkdirSync(rollbackBinDir, { recursive: true });
      fs.copyFileSync(ghStubPath, path.join(rollbackBinDir, 'gh'));
      fs.chmodSync(path.join(rollbackBinDir, 'gh'), 0o755);
      const gitWrapperPath = path.join(rollbackBinDir, 'git');
      fs.writeFileSync(
        gitWrapperPath,
        [
          '#!/bin/sh',
          '# Once src/removable.ts has been deleted by applyValidatedFileOps, simulate index.lock failure on rollback checkout/reset',
          'if [ ! -e "$SIBLING_TEST_MARKER_FILE" ]; then',
          '  for arg in "$@"; do',
          '    if [ "$arg" = "checkout" ] || [ "$arg" = "reset" ]; then',
          '      echo "fatal: Unable to create index.lock: File exists." >&2',
          '      exit 128',
          '    fi',
          '  done',
          'fi',
          'exec "$SIBLING_TEST_REAL_GIT" "$@"',
          '',
        ].join('\n'),
        { mode: 0o755 },
      );

      fs.writeFileSync(summaryFile, '');
      process.env.PATH = `${rollbackBinDir}${path.delimiter}${origPath}`;
      process.env.SIBLING_TEST_MARKER_FILE = path.join(tmpRepo, 'src', 'removable.ts');
      process.env.SIBLING_TEST_REAL_GIT = realGitPath;
      try {
        expect(() =>
          publishActionBundle(bundleDir, {
            config: {
              selfRepo: 'Cap-go/self',
              peers: [{ peerRepo: 'Cap-go/peer-fail' }, { peerRepo: 'Cap-go/peer-ok' }],
            },
            configPath: '.github/sibling-sync.json',
            ghRepo: 'Cap-go/self',
            prBaseBranch: 'main',
            baseRef: 'main',
            baseSha,
            gitAuthArgs: [],
            secrets: [],
          }),
        ).toThrow(/checkout cleanup failed.*may still contain part of the patch/i);
        const rollbackFailSummary = fs.readFileSync(summaryFile, 'utf8');
        expect(rollbackFailSummary).toContain('may still contain part of the patch');
        expect(rollbackFailSummary).not.toContain('checkout discarded');
        expect(rollbackFailSummary).not.toContain('Independent action should still publish');
      } finally {
        delete process.env.SIBLING_TEST_MARKER_FILE;
        delete process.env.SIBLING_TEST_REAL_GIT;
        process.env.PATH = `${binDir}${path.delimiter}${origPath}`;
        // Restore src/removable.ts for subsequent checks
        const restoreRes = resetWorkingTree('main', baseSha, []);
        expect(restoreRes.ok).toBe(true);
      }

      // 6. Rollback removes action-created files even if restored .gitignore re-ignores them,
      // while preserving pre-existing ignored files in the checkout.
      fs.writeFileSync(path.join(tmpRepo, '.gitignore'), 'build/\n');
      git('add', '.gitignore');
      git('commit', '-m', 'ignore build directory');
      const ignoreBaseSha = git('rev-parse', 'HEAD');

      fs.mkdirSync(path.join(tmpRepo, 'build'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'build', 'preexisting.js'), '// keep me\n');

      const ignoreBundleDir = path.join(workTmp, 'ignore-bundle');
      fs.mkdirSync(ignoreBundleDir, { recursive: true });
      fs.writeFileSync(
        path.join(ignoreBundleDir, 'manifest.json'),
        JSON.stringify({
          version: 1,
          baseSha: ignoreBaseSha,
          prBaseBranch: 'main',
          actions: [
            {
              type: 'backport-pr',
              peerRepo: 'Cap-go/peer-fail',
              peerHeadSha: ignoreBaseSha,
              baseSha: ignoreBaseSha,
              prBaseBranch: 'main',
              fileOps: [
                { op: 'write', path: '.gitignore', contentBase64: Buffer.from('# unignored\n').toString('base64'), mode: 0o644 },
                { op: 'write', path: 'build/action-created.js', contentBase64: Buffer.from('// created by failed action\n').toString('base64'), mode: 0o644 },
                { op: 'delete', path: 'src/keep/child.ts' },
              ],
            },
          ],
        }),
      );

      const ignoreRes = publishActionBundle(ignoreBundleDir, {
        config: {
          selfRepo: 'Cap-go/self',
          peers: [{ peerRepo: 'Cap-go/peer-fail' }],
        },
        configPath: '.github/sibling-sync.json',
        ghRepo: 'Cap-go/self',
        prBaseBranch: 'main',
        baseRef: 'main',
        baseSha: ignoreBaseSha,
        gitAuthArgs: [],
        secrets: [],
      });
      expect(ignoreRes.applyFailures).toHaveLength(1);
      expect(ignoreRes.applyFailures[0].cleanupOk).toBe(true);
      expect(fs.existsSync(path.join(tmpRepo, 'build', 'action-created.js'))).toBe(false);
      expect(fs.existsSync(path.join(tmpRepo, 'build', 'preexisting.js'))).toBe(true);
      expect(fs.readFileSync(path.join(tmpRepo, '.gitignore'), 'utf8')).toBe('build/\n');

      // 7. resetWorkingTree treats ENOTDIR below a restored base file (src/keep -> src/keep/nested/b.ts) as absent
      // for both createdPaths and createdDirs post-reset verification checks.
      fs.rmSync(path.join(tmpRepo, 'src', 'keep'));
      fs.mkdirSync(path.join(tmpRepo, 'src', 'keep', 'nested'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, 'src', 'keep', 'nested', 'b.ts'), 'export const b = 1;\n');
      const enotdirReset = resetWorkingTree('main', ignoreBaseSha, [], {
        createdPaths: ['src/keep/nested/b.ts'],
        createdDirs: ['src/keep/nested'],
      });
      expect(enotdirReset.ok).toBe(true);
      expect(fs.lstatSync(path.join(tmpRepo, 'src', 'keep')).isFile()).toBe(true);
    } finally {
      process.chdir(origCwd);
      process.env.PATH = origPath;
      if (origSummary === undefined) {
        delete process.env.GITHUB_STEP_SUMMARY;
      } else {
        process.env.GITHUB_STEP_SUMMARY = origSummary;
      }
      fs.rmSync(tmpRepo, { recursive: true, force: true });
      fs.rmSync(workTmp, { recursive: true, force: true });
    }
  }, 30_000);

  test('applyValidatedFileOps rejects noncanonical, case-variant, and symlink-aliased protected paths', () => {
    const tmpRepo = fs.mkdtempSync(path.join(os.tmpdir(), 'sibling-path-canon-'));
    try {
      fs.mkdirSync(path.join(tmpRepo, '.git'), { recursive: true });
      fs.mkdirSync(path.join(tmpRepo, '.github', 'workflows'), { recursive: true });
      fs.mkdirSync(path.join(tmpRepo, 'src'), { recursive: true });
      fs.writeFileSync(path.join(tmpRepo, '.git', 'config'), '[core]\n\trepositoryformatversion = 0\n');
      fs.writeFileSync(path.join(tmpRepo, '.github', 'workflows', 'ci.yml'), 'name: CI\n');
      fs.symlinkSync(path.join(tmpRepo, '.git'), path.join(tmpRepo, 'src', 'git-link'));

      const payload = Buffer.from('pwned\n').toString('base64');
      const maliciousPaths = [
        './.git/config',
        '././.git/config',
        '.git/./config',
        '.GIT/config',
        './.github/workflows/evil.yml',
        '././.github/workflows/evil.yml',
        '.github/./workflows/evil.yml',
        '.github/workflows',
        '.github/./scripts/sibling-backport.mjs',
        'src/./a.ts',
        'src//a.ts',
        'src/../.git/config',
        'src/git-link/config',
      ];

      const res = applyValidatedFileOps(
        tmpRepo,
        maliciousPaths.map((p) => ({ op: 'write', path: p, contentBase64: payload, mode: 0o644 })),
      );
      expect(res.transferred).toEqual([]);
      expect(res.dropped).toEqual(maliciousPaths);
      expect(fs.readFileSync(path.join(tmpRepo, '.git', 'config'), 'utf8')).toContain(
        'repositoryformatversion = 0',
      );
      expect(fs.existsSync(path.join(tmpRepo, '.github', 'workflows', 'evil.yml'))).toBe(false);
    } finally {
      fs.rmSync(tmpRepo, { recursive: true, force: true });
    }
  });
});
