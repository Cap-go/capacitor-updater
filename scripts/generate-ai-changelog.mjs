#!/usr/bin/env node
/**
 * Generate a release changelog with Cloudflare Workers AI in CI.
 * Invoked from build.yml on tag releases via `bun run changelog:ai`.
 */

import { execFileSync } from 'node:child_process';
import { appendFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

// Workers AI catalog: created 2026-08-17, no planned deprecation.
// Override with --model or CLOUDFLARE_AI_MODEL.
export const DEFAULT_MODEL = '@cf/qwen/qwen3.8-27b';

// Active fallback models used if the primary model is unavailable, deprecated (410),
// rate-limited (429), or returns a transient server error.
export const FALLBACK_MODELS = [
  '@cf/deepseek-ai/deepseek-v4.1-flash-1017',
  '@cf/zai-org/glm-4.7-flash',
  '@cf/google/gemma-4-26b-a4b-it',
  '@cf/meta/llama-3.3-70b-instruct-fp8-fast',
];

// Hybrid reasoning models think by default; disabling thinking prevents reasoning
// tokens from exhausting the output budget before the changelog is written.
export const THINKING_MODEL_PREFIXES = [
  '@cf/deepseek-ai/deepseek-v4',
  '@cf/google/gemma-4',
  '@cf/qwen/qwen3',
  '@cf/zai-org/glm-',
];

// Stay well under build.yml's 2-minute step timeout so the commit-summary fallback
// always finishes before the runner cancels the step.
export const DEFAULT_TOTAL_BUDGET_MS = 90000;
export const DEFAULT_REQUEST_TIMEOUT_MS = 25000;

export class ChangelogAiRequestError extends Error {
  constructor(status, message, errorCodes = []) {
    super(message);
    this.name = 'ChangelogAiRequestError';
    this.status = status;
    this.errorCodes = errorCodes;
  }
}

export function parseArgs(argv) {
  const args = { fromTag: process.env.FROM_TAG, toTag: process.env.TO_TAG };
  for (let i = 0; i < argv.length; i++) {
    if (argv[i] === '--from-tag') args.fromTag = argv[++i];
    if (argv[i] === '--to-tag') args.toTag = argv[++i];
    if (argv[i] === '--model') args.model = argv[++i];
  }
  return args;
}

export function buildModelCandidates({
  explicitModel,
  envModel = process.env.CLOUDFLARE_AI_MODEL,
  defaultModel = DEFAULT_MODEL,
  fallbackModels = FALLBACK_MODELS,
} = {}) {
  const seen = new Set();
  const candidates = [];
  for (const raw of [explicitModel, envModel, defaultModel, ...fallbackModels]) {
    const model = typeof raw === 'string' ? raw.trim() : '';
    if (model && !seen.has(model)) {
      seen.add(model);
      candidates.push(model);
    }
  }
  return candidates;
}

export function buildRequestBody(prompt, model) {
  const isThinkingModel = THINKING_MODEL_PREFIXES.some((prefix) => model.startsWith(prefix));
  return {
    ...(isThinkingModel ? { chat_template_kwargs: { enable_thinking: false } } : {}),
    max_tokens: 4096,
    messages: [{ role: 'user', content: prompt }],
  };
}

const CLOUDFLARE_MODEL_ACCESS_DENIED_CODE = 5035;

export function shouldRetryWithFallbackModel(status, errorCodes = []) {
  if (!Number.isFinite(status) || status === 0) return true;
  if (status === 401) return false;
  if (status === 403) {
    return Array.isArray(errorCodes) && errorCodes.includes(CLOUDFLARE_MODEL_ACCESS_DENIED_CODE);
  }
  return status === 400 || status === 404 || status === 408 || status === 410 || status === 429 || status >= 500;
}

function git(args) {
  return execFileSync('git', args, { encoding: 'utf8' }).trim();
}

export function resolveTags({ fromTag, toTag }) {
  const currentTag =
    toTag ??
    (process.env.GITHUB_REF?.startsWith('refs/tags/') ? process.env.GITHUB_REF.replace('refs/tags/', '') : null);

  if (!currentTag) {
    throw new Error('Missing target tag. Set GITHUB_REF to refs/tags/<tag> or pass --to-tag.');
  }

  if (fromTag) {
    return { previousTag: fromTag, currentTag };
  }

  const major = currentTag.match(/^v?(\d+)/)?.[1];
  const describeArgs = ['describe', '--tags', '--abbrev=0'];
  if (major) {
    try {
      return {
        previousTag: git([...describeArgs, `--match=${major}.*`, `--match=v${major}.*`, `${currentTag}^`]),
        currentTag,
      };
    } catch {
      // First release of a new major has no same-major predecessor.
    }
  }
  return { previousTag: git([...describeArgs, `${currentTag}^`]), currentTag };
}

function getCommitSubjects(previousTag, currentTag) {
  return git(['log', `${previousTag}..${currentTag}`, '--pretty=format:%s'])
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean);
}

export function buildPrompt(previousTag, currentTag, commitsText, diffStat) {
  return `You are a technical writer creating a changelog for a software project.

There are changes in the git repository between two points:
- From tag: ${previousTag}
- To tag: ${currentTag}
- Commits:
${commitsText || '(none)'}
- Diff summary: ${diffStat || '(no file changes)'}

## Instructions:
1. **Categorize changes** using standard changelog categories:
   - **Added**: New features
   - **Changed**: Changes in existing functionality
   - **Deprecated**: Soon-to-be removed features
   - **Removed**: Removed features
   - **Fixed**: Bug fixes
   - **Security**: Security improvements

2. **Write clear, user-focused descriptions** that explain:
   - What changed from a user's perspective
   - Why it matters
   - Any breaking changes or migration notes

3. **Use consistent formatting**:
   - Each item should be a concise bullet point
   - Start with an action verb when possible
   - Group related changes together

4. **Focus on semantic meaning** rather than technical implementation details

Output ONLY the changelog content in markdown format. Do NOT include any explanatory text, metadata, introductory phrases like "Based on the git analysis" or "Here's the changelog", or concluding remarks. Start IMMEDIATELY with the changelog categories and items (e.g., "## Added"). Do not include version numbers or dates. Do not preface your response with any text whatsoever.`;
}

function classifyCommit(subject) {
  if (/^chore\(release\):/i.test(subject) || /^docs:\s*update doc$/i.test(subject)) {
    return null;
  }
  const colonIdx = subject.indexOf(':');
  if (colonIdx <= 0) {
    return { section: 'Changed', text: subject };
  }
  const header = subject.slice(0, colonIdx);
  const description = subject.slice(colonIdx + 1).trim();
  const match = /^([a-z]+)(?:\(([^)]+)\))?(!)?$/i.exec(header);
  if (!match || !description) {
    return { section: 'Changed', text: subject };
  }
  const [, rawType, scope, breaking] = match;
  const type = rawType.toLowerCase();
  const formatted = scope ? `**${scope}**: ${description}` : description;
  if (breaking) {
    return { section: 'Breaking Changes', text: formatted };
  }
  if (type === 'feat') {
    return { section: 'Added', text: formatted };
  }
  if (type === 'fix') {
    return { section: 'Fixed', text: formatted };
  }
  if (type === 'security') {
    return { section: 'Security', text: formatted };
  }
  return { section: 'Changed', text: formatted };
}

export function buildFallbackChangelog(commitSubjects) {
  const sections = new Map([
    ['Breaking Changes', []],
    ['Added', []],
    ['Fixed', []],
    ['Security', []],
    ['Changed', []],
  ]);

  for (const subject of commitSubjects) {
    const classified = classifyCommit(subject);
    if (!classified) continue;
    sections.get(classified.section).push(`- ${classified.text}`);
  }

  const blocks = [];
  for (const [heading, items] of sections.entries()) {
    if (items.length > 0) {
      blocks.push(`## ${heading}\n\n${items.join('\n')}`);
    }
  }

  if (blocks.length === 0) {
    return '## Changed\n\n- Maintenance release.';
  }

  return blocks.join('\n\n');
}

function sanitizeForLog(value) {
  return String(value)
    .replace(/[\r\n]/g, ' ')
    .trim();
}

function formatErrorSuffix(payload, bodyText) {
  if (Array.isArray(payload.errors)) {
    const detail = payload.errors
      .map((entry) => entry?.message)
      .filter(Boolean)
      .join('; ');
    if (detail) {
      return ` (${sanitizeForLog(detail)})`;
    }
  }
  if (bodyText) {
    return ` (${sanitizeForLog(bodyText.slice(0, 200))})`;
  }
  return '';
}

function extractCloudflareErrorCodes(payload) {
  if (!Array.isArray(payload.errors)) {
    return [];
  }
  return payload.errors.map((entry) => Number(entry?.code)).filter(Number.isFinite);
}

function extractErrorStatus(error) {
  if (error instanceof ChangelogAiRequestError) {
    return error.status;
  }
  if (error instanceof Error) {
    const statusMatch = /status (\d+)/.exec(error.message);
    if (statusMatch) {
      return Number(statusMatch[1]);
    }
  }
  return 0;
}

export function resolveTimeoutMs(rawValue, fallbackMs, maxMs = 600000) {
  const parsed = Number(rawValue || fallbackMs);
  if (!Number.isFinite(parsed)) {
    return fallbackMs;
  }
  return Math.min(maxMs, Math.max(1000, Math.trunc(parsed)));
}

export async function generateChangelog(prompt, model, fetchImpl = fetch, timeoutMsOverride = null) {
  const accountId = process.env.CLOUDFLARE_ACCOUNT_ID;
  const apiToken = process.env.CLOUDFLARE_API_TOKEN;

  if (!accountId || !apiToken) {
    throw new ChangelogAiRequestError(401, 'CLOUDFLARE_ACCOUNT_ID and CLOUDFLARE_API_TOKEN are required.');
  }

  const timeoutMs =
    timeoutMsOverride === null
      ? resolveTimeoutMs(process.env.CHANGELOG_AI_TIMEOUT_MS, DEFAULT_REQUEST_TIMEOUT_MS)
      : resolveTimeoutMs(timeoutMsOverride, DEFAULT_REQUEST_TIMEOUT_MS);
  const url = `https://api.cloudflare.com/client/v4/accounts/${accountId}/ai/run/${model}`;
  const response = await fetchImpl(url, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${apiToken}`,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify(buildRequestBody(prompt, model)),
    signal: AbortSignal.timeout(timeoutMs),
  });

  const bodyText = await response.text();
  let payload = {};
  try {
    payload = bodyText ? JSON.parse(bodyText) : {};
  } catch {
    payload = {};
  }

  if (!response.ok || !payload.success) {
    const suffix = formatErrorSuffix(payload, bodyText);
    const errorCodes = extractCloudflareErrorCodes(payload);
    throw new ChangelogAiRequestError(
      response.status,
      `Cloudflare AI request failed with status ${response.status}${suffix}`,
      errorCodes,
    );
  }

  const content = payload.result?.choices?.[0]?.message?.content ?? payload.result?.response;
  if (!content || typeof content !== 'string' || !content.trim()) {
    throw new ChangelogAiRequestError(502, 'Cloudflare AI returned an empty changelog response');
  }

  return content.trim();
}

export async function generateChangelogWithFallback(
  prompt,
  models,
  generator = (p, m, timeoutMs) => generateChangelog(p, m, fetch, timeoutMs),
  options = {},
) {
  const totalBudgetMs = resolveTimeoutMs(
    options.totalBudgetMs ?? process.env.CHANGELOG_AI_TOTAL_TIMEOUT_MS,
    DEFAULT_TOTAL_BUDGET_MS,
    110000,
  );
  const perRequestTimeoutMs = resolveTimeoutMs(
    options.perRequestTimeoutMs ?? process.env.CHANGELOG_AI_TIMEOUT_MS,
    DEFAULT_REQUEST_TIMEOUT_MS,
    totalBudgetMs,
  );
  const now = options.now ?? Date.now;
  const deadlineMs = now() + totalBudgetMs;

  async function tryModelAt(index, lastError) {
    if (index >= models.length) {
      throw lastError ?? new Error('Cloudflare AI request failed');
    }
    const remainingMs = deadlineMs - now();
    if (remainingMs < 1000) {
      throw lastError ?? new ChangelogAiRequestError(408, 'Cloudflare AI changelog time budget exhausted');
    }
    const model = models[index];
    const attemptTimeoutMs = Math.min(perRequestTimeoutMs, remainingMs);
    console.error(`Trying Cloudflare AI model ${sanitizeForLog(model)}`);
    try {
      return await generator(prompt, model, attemptTimeoutMs);
    } catch (error) {
      const status = extractErrorStatus(error);
      const errorCodes = error instanceof ChangelogAiRequestError ? error.errorCodes : [];
      if (!shouldRetryWithFallbackModel(status, errorCodes)) {
        throw error;
      }
      const message = sanitizeForLog(error instanceof Error ? error.message : 'Unknown error');
      console.error(`Model ${sanitizeForLog(model)} failed (${message}); trying next fallback.`);
      return tryModelAt(index + 1, error);
    }
  }
  return tryModelAt(0, null);
}

function writeGithubOutput({ result, fromTag, toTag }) {
  const outputFile = process.env.GITHUB_OUTPUT;
  if (!outputFile) return;

  if (fromTag) {
    appendFileSync(outputFile, `from_tag=${fromTag}\n`);
  }
  if (toTag) {
    appendFileSync(outputFile, `to_tag=${toTag}\n`);
  }
  if (result) {
    const delimiter = `changelog_${Date.now()}`;
    appendFileSync(outputFile, `result<<${delimiter}\n${result}\n${delimiter}\n`);
  }
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const envFallbacks =
    process.env.CHANGELOG_AI_FALLBACK_MODELS?.split(',')
      .map((entry) => entry.trim())
      .filter(Boolean) ?? [];
  const models = buildModelCandidates({
    explicitModel: args.model,
    envModel: process.env.CLOUDFLARE_AI_MODEL,
    defaultModel: DEFAULT_MODEL,
    fallbackModels: envFallbacks.length > 0 ? envFallbacks : FALLBACK_MODELS,
  });
  const { previousTag, currentTag } = resolveTags(args);
  const commitSubjects = getCommitSubjects(previousTag, currentTag);
  const diffLines = git(['diff', '--stat', `${previousTag}..${currentTag}`]).split('\n');
  const diffStat = diffLines.at(-1)?.trim() ?? '';
  const prompt = buildPrompt(previousTag, currentTag, commitSubjects.join('\n'), diffStat);

  console.error(`Generating changelog (models: ${sanitizeForLog(models.join(', '))})`);
  console.error(`Range: ${sanitizeForLog(previousTag)}..${sanitizeForLog(currentTag)}`);
  writeGithubOutput({ fromTag: previousTag, toTag: currentTag });

  try {
    const result = await generateChangelogWithFallback(prompt, models);
    writeGithubOutput({ result });
  } catch (error) {
    const message = sanitizeForLog(error instanceof Error ? error.message : 'Unknown error');
    console.error(`::warning::Cloudflare AI changelog failed (${message}); falling back to commit summary.`);
    const fallbackResult = buildFallbackChangelog(commitSubjects);
    writeGithubOutput({ result: fallbackResult });
  }
}

const isDirectRun = Boolean(process.argv[1]) && import.meta.url === pathToFileURL(resolve(process.argv[1])).href;
if (isDirectRun) {
  await main();
}
