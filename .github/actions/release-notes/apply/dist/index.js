/******/ (() => { // webpackBootstrap
/******/ 	"use strict";
/******/ 	var __webpack_modules__ = ({

/***/ 801:
/***/ (function(__unused_webpack_module, exports, __nccwpck_require__) {


var __createBinding = (this && this.__createBinding) || (Object.create ? (function(o, m, k, k2) {
    if (k2 === undefined) k2 = k;
    var desc = Object.getOwnPropertyDescriptor(m, k);
    if (!desc || ("get" in desc ? !m.__esModule : desc.writable || desc.configurable)) {
      desc = { enumerable: true, get: function() { return m[k]; } };
    }
    Object.defineProperty(o, k2, desc);
}) : (function(o, m, k, k2) {
    if (k2 === undefined) k2 = k;
    o[k2] = m[k];
}));
var __setModuleDefault = (this && this.__setModuleDefault) || (Object.create ? (function(o, v) {
    Object.defineProperty(o, "default", { enumerable: true, value: v });
}) : function(o, v) {
    o["default"] = v;
});
var __importStar = (this && this.__importStar) || (function () {
    var ownKeys = function(o) {
        ownKeys = Object.getOwnPropertyNames || function (o) {
            var ar = [];
            for (var k in o) if (Object.prototype.hasOwnProperty.call(o, k)) ar[ar.length] = k;
            return ar;
        };
        return ownKeys(o);
    };
    return function (mod) {
        if (mod && mod.__esModule) return mod;
        var result = {};
        if (mod != null) for (var k = ownKeys(mod), i = 0; i < k.length; i++) if (k[i] !== "default") __createBinding(result, mod, k[i]);
        __setModuleDefault(result, mod);
        return result;
    };
})();
Object.defineProperty(exports, "__esModule", ({ value: true }));
const node_fs_1 = __nccwpck_require__(24);
const core = __importStar(__nccwpck_require__(93));
const index_1 = __nccwpck_require__(596);
const run_1 = __nccwpck_require__(913);
const reader_1 = __nccwpck_require__(473);
const writer_1 = __nccwpck_require__(649);
/**
 * The `apply` entrypoint. With dry-run=true (the default) it compares the
 * generator's plan with what zcl labelled and writes the report to the job
 * summary, read-only. With dry-run=false it adds the version:<tag> labels and
 * writes apply-result.json; the step fails when any item could not be labelled.
 */
async function run() {
    const [owner, repo] = (process.env.GITHUB_REPOSITORY ?? '').split('/');
    if (!owner || !repo)
        throw new Error(`GITHUB_REPOSITORY must be set to "owner/repo", got "${process.env.GITHUB_REPOSITORY ?? ''}".`);
    const token = core.getInput('token', { required: true });
    const inputDir = core.getInput('input-dir') || '.';
    const dryRun = (0, index_1.parseDryRun)(core.getInput('dry-run'));
    const result = await (0, run_1.runApply)({
        inputDir,
        dryRun,
        generateOutcome: core.getInput('generate-outcome'),
        repository: `${owner}/${repo}`,
    }, {
        labelled: (label) => (0, reader_1.fetchLabelledNumbers)(token, owner, repo, label),
        issueStates: (numbers) => (0, reader_1.fetchIssueStates)(token, owner, repo, numbers),
        writer: dryRun ? undefined : (0, writer_1.githubLabelWriter)(token, owner, repo),
    });
    for (const warning of result.warnings)
        core.warning(warning);
    await core.summary.addRaw(result.markdown).write();
    core.setOutput('compared', String(result.compared));
    if (result.divergence)
        (0, node_fs_1.writeFileSync)(`${inputDir}/apply-divergence.json`, JSON.stringify(result.divergence, null, 2));
    if (result.written) {
        (0, node_fs_1.writeFileSync)(`${inputDir}/apply-result.json`, JSON.stringify(result.written, null, 2));
        core.setOutput('applied', String(result.written.applied.issues.length + result.written.applied.pullRequests.length));
        core.setOutput('failed', String(result.written.failed.length));
        if (result.written.failed.length > 0) {
            core.setFailed(`${(0, index_1.plural)(result.written.failed.length, 'item')} could not be labelled ${result.written.label}; they are listed in the job summary and apply-result.json.`);
        }
    }
}
run().catch((err) => core.setFailed(err instanceof Error ? err.message : String(err)));


/***/ }),

/***/ 596:
/***/ ((__unused_webpack_module, exports, __nccwpck_require__) => {


Object.defineProperty(exports, "__esModule", ({ value: true }));
exports.APPLY_RESULT_SCHEMA_VERSION = exports.FAILED_LABEL_LIST_CAP = exports.plural = exports.DIVERGENCE_LIST_CAP = exports.SUPPORTED_SCHEMA_MAJOR = void 0;
exports.parseGeneratorFiles = parseGeneratorFiles;
exports.parseDryRun = parseDryRun;
exports.planApply = planApply;
exports.renderReport = renderReport;
exports.renderDegradedReport = renderDegradedReport;
exports.renderWriteReport = renderWriteReport;
const gha_1 = __nccwpck_require__(93);
/**
 * Dry-run `apply`: turns the generator's labels.json + comments.json and what
 * GitHub already shows into the list of writes a real apply would make, and a
 * report of how that list differs from what zcl did. Pure — no fetch, no
 * writes — so the same planner can later drive a real executor unchanged.
 */
exports.SUPPORTED_SCHEMA_MAJOR = '2';
/** Per divergence bucket; the rest go to apply-divergence.json. */
exports.DIVERGENCE_LIST_CAP = 20;
function parseGeneratorFiles(raw) {
    const labels = parseJson('labels.json', raw.labels);
    const comments = parseJson('comments.json', raw.comments);
    for (const [name, file] of [['labels.json', labels], ['comments.json', comments]]) {
        if (String(file.schemaVersion).split('.')[0] !== exports.SUPPORTED_SCHEMA_MAJOR) {
            throw new Error(`${name} has schemaVersion ${file.schemaVersion}, but this action supports ${exports.SUPPORTED_SCHEMA_MAJOR}.x only.`);
        }
    }
    for (const [name, file] of [['labels.json', labels], ['comments.json', comments]]) {
        if (typeof file.version !== 'string' || !VERSION_SHAPE.test(file.version)) {
            throw new Error(`${name} has no usable "version" (letters, digits, dots, dashes, plus signs and underscores only).`);
        }
    }
    if (labels.version !== comments.version) {
        throw new Error(`labels.json and comments.json are for different versions (${labels.version} and ${comments.version}).`);
    }
    if (!isNumbers(labels.issues) || !isNumbers(labels.pullRequests)) {
        throw new Error('labels.json must hold an "issues" and a "pullRequests" array of positive whole numbers.');
    }
    if (!Array.isArray(comments.entries) || !comments.entries.every(isCommentEntry)) {
        throw new Error('comments.json must hold an "entries" array of { issueNumber, prNumbers, relationKind, text, marker }.');
    }
    return { labels, comments, changelog: parseChangelogHints(raw.changelog) };
}
const VERSION_SHAPE = /^[0-9A-Za-z][0-9A-Za-z._+-]*$/;
const isNumber = (value) => typeof value === 'number' && Number.isSafeInteger(value) && value > 0;
const isNumbers = (value) => Array.isArray(value) && value.every(isNumber);
function isCommentEntry(entry) {
    const candidate = entry;
    return (isNumber(candidate?.issueNumber) &&
        isNumbers(candidate?.prNumbers) &&
        (candidate?.relationKind === 'closing' || candidate?.relationKind === 'contributor') &&
        typeof candidate.text === 'string' &&
        typeof candidate.marker === 'string' &&
        candidate.marker !== '');
}
/** changelog.json only adds facts to hints, so one that is missing, unreadable
 *  or the wrong shape costs the hints, not the comparison. */
function parseChangelogHints(text) {
    if (text === undefined)
        return [];
    try {
        const prs = JSON.parse(text).prs;
        if (!Array.isArray(prs))
            return [];
        return prs.map((pr) => ({ number: pr.number, attributionSource: pr.attributionSource, deliveryPath: pr.deliveryPath }));
    }
    catch {
        return [];
    }
}
/** `dry-run` is the one switch between rehearsing and writing, so anything but
 *  an exact "true" or "false" is an error rather than a guess. */
function parseDryRun(raw) {
    const value = raw.trim();
    if (value === '' || value === 'true')
        return true;
    if (value === 'false')
        return false;
    throw new Error(`dry-run must be "true" or "false", got "${raw}".`);
}
function parseJson(name, text) {
    try {
        return JSON.parse(text);
    }
    catch {
        throw new Error(`${name} is not valid JSON.`);
    }
}
const sorted = (numbers) => [...numbers].sort((a, b) => a - b);
function planApply(files, observed) {
    const { labels, comments, changelog } = files;
    const generatorIssues = new Set(labels.issues);
    const generatorPullRequests = new Set(labels.pullRequests);
    const issues = {
        both: sorted([...generatorIssues].filter((number) => observed.zclIssues.has(number))),
        generatorOnly: sorted([...generatorIssues].filter((number) => !observed.zclIssues.has(number))),
        zclOnly: sorted([...observed.zclIssues].filter((number) => !generatorIssues.has(number))),
    };
    const bothPullRequests = [...generatorPullRequests].filter((number) => observed.zclPullRequests.has(number)).length;
    const pullRequests = {
        generator: generatorPullRequests.size,
        zcl: observed.zclPullRequests.size,
        both: bothPullRequests,
        generatorOnly: generatorPullRequests.size - bothPullRequests,
        zclOnly: observed.zclPullRequests.size - bothPullRequests,
    };
    const operations = [];
    for (const number of sorted(generatorIssues)) {
        operations.push(observed.zclIssues.has(number)
            ? { type: 'skip', what: 'label', number, reason: 'already labelled' }
            : { type: 'add-label', target: 'issue', number });
    }
    for (const number of sorted(generatorPullRequests)) {
        operations.push(observed.zclPullRequests.has(number)
            ? { type: 'skip', what: 'label', number, reason: 'already labelled' }
            : { type: 'add-label', target: 'pull_request', number });
    }
    // The marker is keyed on the issue, so a repeated issue publishes only its last entry.
    const entryByIssue = new Map(comments.entries.map((entry) => [entry.issueNumber, entry]));
    const legacyText = `This has been released in version [${labels.version}]`;
    const hasComment = (number, needle) => observed.issueFacts.get(number)?.comments.some((body) => body.includes(needle)) ?? false;
    const eligible = new Set();
    for (const entry of entryByIssue.values()) {
        const skipReason = commentSkipReason(observed.issueFacts.get(entry.issueNumber));
        if (!skipReason)
            eligible.add(entry.issueNumber);
        const alreadyCommented = !eligible.has(entry.issueNumber)
            ? skipReason
            : hasComment(entry.issueNumber, legacyText)
                ? 'already commented by the legacy script'
                : hasComment(entry.issueNumber, entry.marker)
                    ? 'already commented by the generator'
                    : undefined;
        operations.push(alreadyCommented
            ? { type: 'skip', what: 'comment', number: entry.issueNumber, reason: alreadyCommented }
            : {
                type: 'create-comment',
                issueNumber: entry.issueNumber,
                relationKind: entry.relationKind,
                text: entry.text,
                marker: entry.marker,
            });
    }
    const legacyCommented = sorted([...observed.issueFacts.keys()].filter((number) => hasComment(number, legacyText)));
    const commentComparison = {
        both: legacyCommented.filter((number) => eligible.has(number)),
        generatorOnly: sorted([...eligible].filter((number) => !hasComment(number, legacyText))),
        legacyOnly: legacyCommented.filter((number) => !eligible.has(number)),
    };
    const prFacts = new Map(changelog.map((pr) => [pr.number, pr]));
    const hints = {};
    const hintFor = (number, withoutEntry) => [entryByIssue.has(number) ? deliveringPrs(entryByIssue.get(number), prFacts) : withoutEntry, describeState(observed.issueFacts.get(number))].join(' · ');
    for (const number of issues.generatorOnly)
        hints[number] = hintFor(number, 'the generator has no comment entry for it');
    for (const number of issues.zclOnly)
        hints[number] = hintFor(number, "the generator's labels.json does not list it");
    for (const number of commentComparison.legacyOnly)
        hints[number] ??= hintFor(number, 'the generator plans no comment for it');
    return {
        version: labels.version,
        baselineEmpty: observed.zclIssues.size === 0,
        issues,
        pullRequests,
        operations,
        comments: commentComparison,
        hints,
    };
}
/** The legacy weekly script's rule: closed issues only, never abandoned ones. */
function commentSkipReason(state) {
    if (!state)
        return 'issue state unknown';
    if (!state.closed)
        return 'issue still open';
    if (state.stateReason === 'NOT_PLANNED')
        return 'closed as not planned';
    if (state.stateReason === 'DUPLICATE')
        return 'closed as duplicate';
    return undefined;
}
/** Every delivering PR with its own attribution and delivery path, so no fact is
 *  quoted for a PR it does not belong to. */
function deliveringPrs(entry, prFacts) {
    const prs = entry.prNumbers.map((number) => {
        const facts = prFacts.get(number);
        return facts ? `#${number} (attribution ${facts.attributionSource}; delivery ${facts.deliveryPath})` : `#${number}`;
    });
    return `${entry.relationKind}, via PR ${prs.join(', ')}`;
}
function describeState(state) {
    if (!state)
        return 'issue state unknown';
    if (!state.closed)
        return 'issue open';
    return state.stateReason === 'NOT_PLANNED' ? 'closed as not planned' : state.stateReason === 'DUPLICATE' ? 'closed as duplicate' : 'closed';
}
const plural = (count, noun) => `${count} ${noun}${count === 1 ? '' : 's'}`;
exports.plural = plural;
/** Markdown for the job summary. Everything interpolated is escaped: the
 *  version and the comment text come from files, not from this code. */
function renderReport(plan) {
    const version = (0, gha_1.escapeHtml)(plan.version);
    const label = inlineCode(`version:${plan.version}`);
    const labelOps = plan.operations.filter((operation) => operation.type === 'add-label');
    const labelledIssues = labelOps.filter((operation) => operation.target === 'issue').length;
    const labelledPullRequests = labelOps.length - labelledIssues;
    const lines = [`### Release-notes apply (dry run): ${version}`, ''];
    if (plan.baselineEmpty) {
        lines.push(`⚠ No issues carry ${label}, so there is nothing to compare with (the zcl label step may have failed). ` +
            `Showing the generator's plan only: would label ${(0, exports.plural)(labelledIssues, 'issue')} and ${labelledPullRequests} PRs.`, '');
    }
    else {
        lines.push(`Compared with the ${label} labels zcl applied. Nothing was written to GitHub.`, '', '| Issues | Count |', '|---|---|', `| Both agree | ${plan.issues.both.length} |`, `| Generator only (zcl missed) | ${plan.issues.generatorOnly.length} |`, `| zcl only (generator missed) | ${plan.issues.zclOnly.length} |`, '', `Pull requests: the generator plans ${plan.pullRequests.generator}, zcl labelled ${plan.pullRequests.zcl} ` +
            `(${plan.pullRequests.both} in both). Counts only, because zcl labels few PRs.`, '');
        const diverges = plan.issues.generatorOnly.length + plan.issues.zclOnly.length > 0;
        if (!diverges)
            lines.push('No issue divergence.', '');
        lines.push(...bucket('Generator only', plan.issues.generatorOnly, plan.hints));
        lines.push(...bucket('zcl only', plan.issues.zclOnly, plan.hints));
    }
    lines.push(...renderCommentComparison(plan));
    lines.push('#### Would do (nothing written)', '');
    lines.push(`- Label ${(0, exports.plural)(labelledIssues, 'issue')} and ${(0, exports.plural)(labelledPullRequests, 'pull request')} with ${label}` +
        ` (${countSkips(plan, 'label')} already carry it).`);
    lines.push(`- ${describeComments(plan)}`, '');
    const example = plan.operations.find((operation) => operation.type === 'create-comment');
    if (example) {
        lines.push('<details><summary>Show one comment as it would be posted</summary>', '', fence(`${example.text}\n${example.marker}`), '', '</details>', '');
    }
    return lines.join('\n');
}
function renderDegradedReport(reason) {
    return `### Release-notes apply (dry run)\n\n⚠ Skipped: ${(0, gha_1.escapeHtml)(reason)}\n`;
}
function renderCommentComparison(plan) {
    const { both, generatorOnly, legacyOnly } = plan.comments;
    const lines = [
        '| Comments (issues whose state was read) | Count |',
        '|---|---|',
        `| Legacy script commented, generator agrees | ${both.length} |`,
        `| Generator would comment, legacy has not | ${generatorOnly.length} |`,
        `| Legacy commented, generator would not | ${legacyOnly.length} |`,
        '',
    ];
    const unreadable = countSkips(plan, 'comment', 'issue state unknown');
    if (unreadable > 0) {
        lines.push(`⚠ The state of ${(0, exports.plural)(unreadable, 'issue')} could not be read, so this comparison is incomplete.`, '');
    }
    else if (both.length + legacyOnly.length === 0) {
        lines.push('The legacy script runs weekly, so at release time it has usually not commented yet; compare again after its next run.', '');
    }
    return [...lines, ...bucket('Legacy commented, generator would not', legacyOnly, plan.hints)];
}
/** A code span shows its content literally, so it is neither HTML-escaped nor
 *  allowed to hold a backtick run that would close it. */
function inlineCode(text) {
    const longest = Math.max(0, ...(text.match(/`+/g) ?? []).map((run) => run.length));
    const ticks = '`'.repeat(longest + 1);
    const pad = text.startsWith('`') || text.endsWith('`') ? ' ' : '';
    return `${ticks}${pad}${text}${pad}${ticks}`;
}
function bucket(title, numbers, hints) {
    if (numbers.length === 0)
        return [];
    const shown = numbers.slice(0, exports.DIVERGENCE_LIST_CAP);
    const lines = [`#### ${title} (${numbers.length})`, '', ...shown.map((number) => `- #${number} · ${(0, gha_1.escapeHtml)(hints[number] ?? '')}`)];
    if (numbers.length > shown.length) {
        lines.push(`- …${numbers.length - shown.length} more: see apply-divergence.json in the run artifacts`);
    }
    return [...lines, ''];
}
function countSkips(plan, what, reason) {
    return plan.operations.filter((operation) => operation.type === 'skip' && operation.what === what && (!reason || operation.reason === reason)).length;
}
const COMMENT_SKIP_REASONS = [
    'issue still open',
    'closed as not planned',
    'closed as duplicate',
    'issue state unknown',
    'already commented by the legacy script',
    'already commented by the generator',
];
function describeComments(plan) {
    const comments = plan.operations.filter((operation) => operation.type === 'create-comment');
    const closing = comments.filter((operation) => operation.relationKind === 'closing').length;
    const skipped = COMMENT_SKIP_REASONS.map((reason) => [countSkips(plan, 'comment', reason), reason])
        .filter(([count]) => count > 0)
        .map(([count, reason]) => `${count} ${reason.replace(/^issue /, '')}`);
    return (`Comment on ${(0, exports.plural)(comments.length, 'issue')}: ${closing} "Released in" and ${comments.length - closing} "Partially delivered".` +
        (skipped.length > 0 ? ` Skipped issues: ${skipped.join(', ')}.` : ''));
}
/** Failed items listed in a real apply's summary; apply-result.json holds them all. */
exports.FAILED_LABEL_LIST_CAP = 100;
/** Version of apply-result.json, the record of what a real apply wrote. */
exports.APPLY_RESULT_SCHEMA_VERSION = '1.0.0';
/** Markdown for the job summary of a real apply. Failures are listed so they
 *  can be found and retried; the rest are counts. With `repository`
 *  ("owner/repo") each failed number links to its issue or pull request. */
function renderWriteReport(result, repository) {
    const label = inlineCode(result.label);
    const applied = result.applied.issues.length + result.applied.pullRequests.length;
    const already = result.alreadyLabelled.issues.length + result.alreadyLabelled.pullRequests.length;
    const lines = [
        `### Release-notes apply: ${(0, gha_1.escapeHtml)(result.version)}`,
        '',
        `Added ${label} to ${(0, exports.plural)(result.applied.issues.length, 'issue')} and ${(0, exports.plural)(result.applied.pullRequests.length, 'pull request')}` +
            `${result.labelCreated ? ' (label created)' : ''}` +
            (result.existingLabelsRead
                ? `. ${already} already carried it. ${result.failed.length} failed.`
                : `; the existing labels could not be read, so some of them may already have carried it. ${result.failed.length} failed.`),
        '',
        'Comments are not posted here; the weekly release-comments workflow still posts them.',
        '',
        ...result.warnings.flatMap((warning) => [`⚠ ${(0, gha_1.escapeHtml)(warning)}`, '']),
        ...(result.throttling.retries > 0
            ? [`${result.throttling.retries} ${result.throttling.retries === 1 ? 'retry' : 'retries'} after rate limits or transient errors, with ${result.throttling.waitedSeconds} s of waiting in total.`, '']
            : []),
    ];
    if (result.failed.length > 0) {
        const shown = result.failed.slice(0, exports.FAILED_LABEL_LIST_CAP);
        const reference = (failure) => repository ? `[#${failure.number}](https://github.com/${repository}/${failure.target === 'issue' ? 'issues' : 'pull'}/${failure.number})` : `#${failure.number}`;
        lines.push(`#### Not labelled (${result.failed.length}): these do not carry ${label}`, '', 'A re-run labels only what is still missing.', '', ...shown.map((failure) => `- ${reference(failure)} (${failure.target === 'issue' ? 'issue' : 'pull request'}) · ${(0, gha_1.escapeHtml)(failure.error)}`));
        if (result.failed.length > shown.length)
            lines.push(`- +${result.failed.length - shown.length} more, see apply-result.json in the run artifacts`);
        lines.push('');
    }
    // An empty labels.json is already one of the warnings above, so it gets no line of its own here.
    if (applied + already + result.failed.length > 0 && applied === 0 && result.failed.length === 0) {
        lines.push('Nothing to add: a re-run, or every item already carried the label.', '');
    }
    return lines.join('\n');
}
/** A fence longer than any backtick run inside, so the content cannot close it. */
function fence(content) {
    const longest = Math.max(0, ...(content.match(/`+/g) ?? []).map((run) => run.length));
    const ticks = '`'.repeat(Math.max(3, longest + 1));
    return `${ticks}text\n${content}\n${ticks}`;
}


/***/ }),

/***/ 473:
/***/ ((__unused_webpack_module, exports, __nccwpck_require__) => {


Object.defineProperty(exports, "__esModule", ({ value: true }));
exports.COMMENTS_READ = void 0;
exports.fetchLabelledNumbers = fetchLabelledNumbers;
exports.fetchIssueStates = fetchIssueStates;
const github_1 = __nccwpck_require__(631);
const PAGE_SIZE = 100;
/** Everything carrying `label`, closed or open, in one paginated listing
 *  rather than a call per issue. The issues endpoint returns PRs too; the
 *  `pull_request` key tells them apart. A failed page throws: an empty set
 *  from a permission error would read as "zcl labelled nothing". */
async function fetchLabelledNumbers(token, owner, repo, label, sleepImpl) {
    const issues = new Set();
    const pullRequests = new Set();
    const headers = (0, github_1.githubHeaders)(token);
    for (let page = 1;; page++) {
        const query = new URLSearchParams({ labels: label, state: 'all', per_page: String(PAGE_SIZE), page: String(page) });
        const result = await (0, github_1.fetchJsonWithRetry)(`${(0, github_1.repoApiUrl)(owner, repo)}/issues?${query}`, { headers }, sleepImpl);
        if (!result.ok)
            throw new Error(`GitHub API HTTP ${result.status} listing items labelled ${label}.`);
        for (const item of result.data)
            (item.pull_request ? pullRequests : issues).add(item.number);
        if (result.data.length < PAGE_SIZE)
            return { issues, pullRequests };
    }
}
/** Comment bodies make a response heavy, so this batch is smaller than the 100 the
 *  resolver uses for scalar fields. */
const STATE_BATCH_SIZE = 25;
/** The latest comments read per issue. The legacy script reads every page, so an
 *  issue with more comments than this is flagged `commentsTruncated`. */
exports.COMMENTS_READ = 100;
const RATE_LIMITED = 'RATE_LIMITED';
const NOT_FOUND = 'NOT_FOUND';
/** Retries ran out for a reason a smaller request might survive. */
class RetriesExhausted extends Error {
}
/** What the plan needs about each issue, in batched queries: whether it is closed
 *  and why, and its latest comments. An issue GitHub does not know is left out,
 *  which the planner reads as "state unknown". Any other error throws, and so does
 *  a response with no repository, which would otherwise read as "no issue known". */
async function fetchIssueStates(token, owner, repo, numbers, sleepImpl) {
    const states = new Map();
    for (let start = 0; start < numbers.length; start += STATE_BATCH_SIZE) {
        for (const [number, state] of await readStates(token, owner, repo, numbers.slice(start, start + STATE_BATCH_SIZE), sleepImpl)) {
            states.set(number, state);
        }
    }
    return states;
}
/** A batch whose retries are exhausted is halved, down to one issue, where the failure is real. */
async function readStates(token, owner, repo, batch, sleepImpl) {
    try {
        return await readBatch(token, owner, repo, batch, sleepImpl);
    }
    catch (error) {
        if (!(error instanceof RetriesExhausted) || batch.length <= 1)
            throw error;
        const half = Math.ceil(batch.length / 2);
        const merged = await readStates(token, owner, repo, batch.slice(0, half), sleepImpl);
        for (const [number, state] of await readStates(token, owner, repo, batch.slice(half), sleepImpl))
            merged.set(number, state);
        return merged;
    }
}
async function readBatch(token, owner, repo, batch, sleepImpl = (ms) => new Promise((resolve) => setTimeout(resolve, ms))) {
    // Issue numbers travel as variables, never in the query text.
    const declarations = batch.map((_, i) => `$n${i}: Int!`).join(', ');
    const fields = batch.map((_, i) => `i${i}: issue(number: $n${i}) { closed stateReason comments(last: ${exports.COMMENTS_READ}) { totalCount nodes { body } } }`);
    const variables = { owner, name: repo };
    batch.forEach((number, i) => (variables[`n${i}`] = number));
    const body = JSON.stringify({
        query: `query($owner: String!, $name: String!, ${declarations}) { repository(owner: $owner, name: $name) { ${fields.join(' ')} } }`,
        variables,
    });
    for (let attempt = 0;; attempt++) {
        let result;
        try {
            result = await (0, github_1.fetchJsonWithRetry)(`${github_1.GITHUB_API}/graphql`, { method: 'POST', headers: (0, github_1.githubHeaders)(token, { json: true }), body }, sleepImpl);
        }
        catch (error) {
            throw new RetriesExhausted(error instanceof Error ? error.message : String(error));
        }
        if (!result.ok)
            throw new Error(`GitHub GraphQL HTTP ${result.status} reading issue states.`);
        const { data, errors = [] } = result.data;
        if (errors.some((error) => error.type === RATE_LIMITED)) {
            if (attempt >= github_1.MAX_RETRIES - 1)
                throw new RetriesExhausted(`GitHub GraphQL rate limit persisted past ${github_1.MAX_RETRIES} attempts.`);
            await sleepImpl((0, github_1.backoffMs)(null, attempt));
            continue;
        }
        // An absent issue is a NOT_FOUND on its own alias; anything else, or a missing repository, is a failure.
        const fatal = errors.find((error) => !(error.type === NOT_FOUND && error.path?.[0] === 'repository' && /^i\d+$/.test(String(error.path[1]))));
        if (fatal)
            throw new Error(`GitHub GraphQL error reading issue states: ${fatal.message ?? fatal.type}`);
        const repository = data?.repository;
        if (!repository)
            throw new Error('GitHub GraphQL returned no repository reading issue states.');
        const states = new Map();
        batch.forEach((number, i) => {
            const node = repository[`i${i}`];
            if (!node)
                return;
            const comments = (node.comments?.nodes ?? []).map((comment) => comment.body ?? '');
            states.set(number, {
                closed: node.closed ?? false,
                stateReason: node.stateReason ?? null,
                comments,
                commentsTruncated: (node.comments?.totalCount ?? comments.length) > comments.length,
            });
        });
        return states;
    }
}


/***/ }),

/***/ 913:
/***/ ((__unused_webpack_module, exports, __nccwpck_require__) => {


Object.defineProperty(exports, "__esModule", ({ value: true }));
exports.runApply = runApply;
const node_fs_1 = __nccwpck_require__(24);
const node_path_1 = __nccwpck_require__(760);
const index_1 = __nccwpck_require__(596);
async function runApply(inputs, deps) {
    if (!inputs.dryRun)
        return runWrite(inputs, deps);
    if (inputs.generateOutcome !== '' && inputs.generateOutcome !== 'success') {
        return skipped(`the generate step outcome was ${inputs.generateOutcome}, so there are no files to compare.`);
    }
    let files;
    try {
        files = (0, index_1.parseGeneratorFiles)({
            labels: readInput(inputs.inputDir, 'labels.json'),
            comments: readInput(inputs.inputDir, 'comments.json'),
            changelog: readOptionalInput(inputs.inputDir, 'changelog.json'),
        });
    }
    catch (error) {
        return skipped(error instanceof Error ? error.message : String(error));
    }
    const labelled = await deps.labelled(`version:${files.labels.version}`);
    // State and comments are read for the generator's issues (comment rule) and for
    // zcl-only ones (hint), once each, in batches.
    const wanted = [...new Set([...files.labels.issues, ...labelled.issues])];
    const issueFacts = await deps.issueStates(wanted);
    const plan = (0, index_1.planApply)(files, { zclIssues: labelled.issues, zclPullRequests: labelled.pullRequests, issueFacts });
    const warnings = plan.baselineEmpty ? [`No issues carry version:${plan.version}, so there was nothing to compare with.`] : [];
    const unread = wanted.filter((number) => !issueFacts.has(number));
    if (unread.length > 0) {
        warnings.push(`The state of ${unread.length} of ${wanted.length} issues could not be read (${unread.slice(0, 5).map((number) => `#${number}`).join(', ')}${unread.length > 5 ? ', …' : ''}), so the comment comparison is incomplete.`);
    }
    const truncated = [...issueFacts].filter(([, state]) => state.commentsTruncated).map(([number]) => number);
    if (truncated.length > 0) {
        warnings.push(`${truncated.length} issues have more comments than were read (${truncated.slice(0, 5).map((number) => `#${number}`).join(', ')}${truncated.length > 5 ? ', …' : ''}), so an existing comment may be missed.`);
    }
    return { markdown: (0, index_1.renderReport)(plan), compared: !plan.baselineEmpty, divergence: plan, warnings };
}
/**
 * Real apply: adds `version:<version>` to every issue and pull request in
 * labels.json that does not carry it yet, so a re-run adds nothing. Labels
 * only; comments.json is left to the weekly release-comments workflow.
 * Unlike the dry run, unusable input throws: a write that silently did
 * nothing would read as done. A failed item is recorded and the rest go on.
 */
async function runWrite(inputs, deps) {
    if (!deps.writer)
        throw new Error('dry-run=false needs a writer; none was provided.');
    if (inputs.generateOutcome !== '' && inputs.generateOutcome !== 'success') {
        throw new Error(`The generate step outcome was ${inputs.generateOutcome}, so there is nothing to apply.`);
    }
    const files = (0, index_1.parseGeneratorFiles)({
        labels: readInput(inputs.inputDir, 'labels.json'),
        comments: readInput(inputs.inputDir, 'comments.json'),
    });
    const label = `version:${files.labels.version}`;
    const warnings = [];
    if (files.labels.issues.length + files.labels.pullRequests.length === 0) {
        warnings.push(`labels.json lists no issues or pull requests, so nothing is labelled ${label}. A release with no delivered work is unexpected: check the generate step.`);
    }
    let labelled;
    let existingLabelsRead = true;
    try {
        labelled = await deps.labelled(label);
    }
    catch (error) {
        existingLabelsRead = false;
        // Adding a label an item already carries is a no-op, so labelling everything is safe.
        warnings.push(`Could not read which items already carry ${label}, so every item is labelled: ${message(error)}`);
        labelled = { issues: new Set(), pullRequests: new Set() };
    }
    const plan = (0, index_1.planApply)(files, { zclIssues: labelled.issues, zclPullRequests: labelled.pullRequests, issueFacts: new Map() });
    const toAdd = plan.operations.flatMap((operation) => (operation.type === 'add-label' ? [operation] : []));
    let labelCreated = false;
    if (toAdd.length > 0) {
        try {
            labelCreated = await deps.writer.ensureLabel(label);
        }
        catch (error) {
            // Adding a missing label to an issue creates it, so this is not fatal on its own.
            warnings.push(`Could not make sure ${label} exists: ${message(error)}`);
        }
    }
    const applied = { issues: [], pullRequests: [] };
    const failed = [];
    for (const operation of toAdd) {
        try {
            await deps.writer.addLabel(operation.number, label);
            (operation.target === 'issue' ? applied.issues : applied.pullRequests).push(operation.number);
        }
        catch (error) {
            failed.push({ target: operation.target, number: operation.number, error: message(error) });
        }
    }
    const written = {
        schemaVersion: index_1.APPLY_RESULT_SCHEMA_VERSION,
        version: files.labels.version,
        label,
        labelCreated,
        applied,
        alreadyLabelled: {
            issues: files.labels.issues.filter((number) => labelled.issues.has(number)),
            pullRequests: files.labels.pullRequests.filter((number) => labelled.pullRequests.has(number)),
        },
        failed,
        existingLabelsRead,
        throttling: throttling(deps.writer.stats?.()),
        warnings: [...warnings],
    };
    // A failed item is reported once, by the entrypoint's setFailed, not also as a warning.
    return { markdown: (0, index_1.renderWriteReport)(written, inputs.repository), compared: false, written, warnings };
}
const throttling = (stats) => ({
    retries: stats?.retries ?? 0,
    waitedSeconds: Math.round((stats?.waitedMs ?? 0) / 1000),
});
const message = (error) => (error instanceof Error ? error.message : String(error));
function skipped(reason) {
    return { markdown: (0, index_1.renderDegradedReport)(reason), compared: false, warnings: [`Apply dry run skipped: ${reason}`] };
}
function readInput(directory, name) {
    try {
        return (0, node_fs_1.readFileSync)((0, node_path_1.join)(directory, name), 'utf8');
    }
    catch {
        throw new Error(`${name} not found in ${directory}.`);
    }
}
/** changelog.json only adds facts to hints, so its absence is not a reason to skip. */
function readOptionalInput(directory, name) {
    try {
        return (0, node_fs_1.readFileSync)((0, node_path_1.join)(directory, name), 'utf8');
    }
    catch {
        return undefined;
    }
}


/***/ }),

/***/ 649:
/***/ ((__unused_webpack_module, exports, __nccwpck_require__) => {


Object.defineProperty(exports, "__esModule", ({ value: true }));
exports.WRITE_WAIT_BUDGET_MS = exports.WRITE_RATE_LIMIT_MIN_WAIT_MS = exports.WRITE_INTERVAL_MS = exports.VERSION_LABEL_COLOR = void 0;
exports.githubLabelWriter = githubLabelWriter;
const github_1 = __nccwpck_require__(631);
/** The colour every existing `version:` label carries, so a label this action
 *  creates looks like the ones zcl created. */
exports.VERSION_LABEL_COLOR = '8e8e8e';
/** GitHub's guidance for content-creating requests: about a second apart, and at
 *  least a minute after a secondary rate limit that names no `retry-after`. */
exports.WRITE_INTERVAL_MS = 1_000;
exports.WRITE_RATE_LIMIT_MIN_WAIT_MS = 60_000;
/** The most a writer waits before retries, in total. A wait that would pass it is
 *  refused: that item and every later write fail as "Not attempted", without a
 *  request, so a throttled run ends well inside the job's timeout and nothing is
 *  sent early while GitHub still limits us. */
exports.WRITE_WAIT_BUDGET_MS = 8 * 60_000;
/** Retries (secondary rate limit, 429, 5xx) are `fetchWithRetry`'s, with the
 *  one-minute floor and the full named `retry-after` for writes, within the
 *  hard wait budget. Calls are made one at a time by the caller and
 *  paced a second apart here: the secondary rate limit fires on bursts of
 *  writes, and a patch labels tens of items, not thousands. */
function githubLabelWriter(token, owner, repo, sleepImpl = (ms) => new Promise((resolve) => setTimeout(resolve, ms)), now = Date.now) {
    const base = (0, github_1.repoApiUrl)(owner, repo);
    let retries = 0;
    let waitedMs = 0;
    let exhausted = false;
    let lastWrite;
    const budget = `${exports.WRITE_WAIT_BUDGET_MS / 60_000}-minute wait budget`;
    const backoff = async (ms) => {
        if (waitedMs + ms > exports.WRITE_WAIT_BUDGET_MS) {
            exhausted = true;
            throw new Error(`Not attempted: GitHub asked to wait ${Math.round(ms / 1000)} s more after ${Math.round(waitedMs / 1000)} s already waited on rate limits and transient errors, past the ${budget}.`);
        }
        retries++;
        waitedMs += ms;
        await sleepImpl(ms);
    };
    const write = async (url, body) => {
        if (exhausted) {
            throw new Error(`Not attempted: the ${budget} for rate limits and transient errors is used up (${Math.round(waitedMs / 1000)} s waited).`);
        }
        if (lastWrite !== undefined) {
            const gap = exports.WRITE_INTERVAL_MS - (now() - lastWrite);
            if (gap > 0)
                await sleepImpl(gap);
        }
        try {
            return await (0, github_1.fetchWithRetry)(url, 
            // A followed redirect turns the POST into a GET that "succeeds" without writing.
            { method: 'POST', headers: (0, github_1.githubHeaders)(token, { json: true }), body: JSON.stringify(body), redirect: 'manual' }, backoff, { minRateLimitWaitMs: exports.WRITE_RATE_LIMIT_MIN_WAIT_MS, retryAfterCapMs: Number.POSITIVE_INFINITY });
        }
        finally {
            lastWrite = now();
        }
    };
    return {
        stats: () => ({ retries, waitedMs }),
        async ensureLabel(label) {
            const existing = await (0, github_1.fetchWithRetry)(`${base}/labels/${encodeURIComponent(label)}`, { headers: (0, github_1.githubHeaders)(token) }, backoff);
            await release(existing);
            if (existing.ok)
                return false;
            if (existing.status !== 404)
                throw new Error(`GitHub API HTTP ${existing.status} reading label ${label}.`);
            const created = await write(`${base}/labels`, { name: label, color: exports.VERSION_LABEL_COLOR });
            await release(created);
            if (created.ok)
                return true;
            // 422 is "already_exists": a concurrent run, or a retried create that had landed.
            if (created.status === 422)
                return false;
            throw new Error(`GitHub API HTTP ${created.status} creating label ${label}.`);
        },
        async addLabel(number, label) {
            const res = await write(`${base}/issues/${number}/labels`, { labels: [label] });
            await release(res);
            if (res.status >= 300 && res.status < 400) {
                throw new Error(`GitHub API HTTP ${res.status} (redirect, not followed; the item may have been transferred) adding ${label} to #${number}.`);
            }
            if (!res.ok)
                throw new Error(`GitHub API HTTP ${res.status} adding ${label} to #${number}.`);
        },
    };
}
/** None of these bodies is read; cancelling one frees its connection for the next write. */
async function release(res) {
    try {
        await res.body?.cancel();
    }
    catch {
        // Already consumed or closed: nothing left to free.
    }
}


/***/ }),

/***/ 93:
/***/ ((__unused_webpack_module, exports, __nccwpck_require__) => {


Object.defineProperty(exports, "__esModule", ({ value: true }));
exports.summary = exports.setFailed = exports.warning = exports.info = exports.setOutput = exports.getBooleanInput = exports.getInput = exports.escapeHtml = void 0;
const node_fs_1 = __nccwpck_require__(24);
const node_crypto_1 = __nccwpck_require__(598);
/**
 * ponytail: the ~7 GitHub Actions toolkit calls we actually use, inlined.
 * @actions/core drags in @actions/exec + http-client + io (~400kB) for OIDC and
 * command features this action never touches. These are the documented Actions
 * command/file protocols — nothing clever.
 */
const escape = (msg) => msg.replace(/%/g, '%25').replace(/\r/g, '%0D').replace(/\n/g, '%0A');
// The step summary is built as HTML, so escape anything interpolated into it —
// reasons carry user-controlled PR title/body fragments.
const escapeHtml = (text) => text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
exports.escapeHtml = escapeHtml;
const appendEnvFile = (envVar, content) => {
    const file = process.env[envVar];
    if (file)
        (0, node_fs_1.appendFileSync)(file, content);
};
const getInput = (name, opts = {}) => {
    const value = (process.env[`INPUT_${name.toUpperCase().replace(/ /g, '_')}`] ?? '').trim();
    if (opts.required && !value)
        throw new Error(`Input required and not supplied: ${name}`);
    return value;
};
exports.getInput = getInput;
const getBooleanInput = (name) => (0, exports.getInput)(name).toLowerCase() === 'true';
exports.getBooleanInput = getBooleanInput;
// GITHUB_OUTPUT file protocol with a heredoc delimiter. Random per call, like
// @actions/core, so a value that happens to contain the literal delimiter
// line (a contributor-authored PR title, passed straight into an output)
// can't truncate the value and inject arbitrary following output lines.
const setOutput = (name, value) => {
    const delimiter = `ghadelimiter_${(0, node_crypto_1.randomUUID)()}`;
    if (value.includes(delimiter))
        throw new Error(`Unexpected input: value matches delimiter "${delimiter}"`);
    appendEnvFile('GITHUB_OUTPUT', `${name}<<${delimiter}\n${value}\n${delimiter}\n`);
};
exports.setOutput = setOutput;
const info = (msg) => {
    process.stdout.write(`${msg}\n`);
};
exports.info = info;
const warning = (msg) => {
    process.stdout.write(`::warning::${escape(msg)}\n`);
};
exports.warning = warning;
const setFailed = (msg) => {
    process.stdout.write(`::error::${escape(msg)}\n`);
    process.exitCode = 1;
};
exports.setFailed = setFailed;
class Summary {
    buf = '';
    addHeading(text, level = 1) {
        this.buf += `<h${level}>${(0, exports.escapeHtml)(text)}</h${level}>\n`;
        return this;
    }
    addList(items) {
        this.buf += `<ul>${items.map((item) => `<li>${(0, exports.escapeHtml)(item)}</li>`).join('')}</ul>\n`;
        return this;
    }
    /** Appends already-formatted Markdown verbatim — GITHUB_STEP_SUMMARY renders
     *  as GitHub-flavored Markdown, so a pre-rendered document (e.g. the
     *  generated changelog) is written as-is rather than escaped as HTML. */
    addRaw(markdown) {
        this.buf += `${markdown}\n`;
        return this;
    }
    async write() {
        appendEnvFile('GITHUB_STEP_SUMMARY', this.buf);
        this.buf = '';
    }
}
exports.summary = new Summary();


/***/ }),

/***/ 631:
/***/ ((__unused_webpack_module, exports) => {


/**
 * Shared GitHub REST plumbing for the fetch-based adapters (resolver, review,
 * labels): one definition of auth/headers/retry, previously copied
 * into each. Stays octokit-free — a handful of endpoints, not a client.
 *
 * `retryableStatus`/`backoffMs`/`MAX_RETRIES` are also reused by resolve/index.ts
 * for its GraphQL transport — same throttle shapes, different transport, so the
 * classification logic is exported rather than duplicated there.
 */
Object.defineProperty(exports, "__esModule", ({ value: true }));
exports.MAX_RETRIES = exports.GITHUB_API = void 0;
exports.retryableStatus = retryableStatus;
exports.backoffMs = backoffMs;
exports.fetchWithRetry = fetchWithRetry;
exports.fetchJsonWithRetry = fetchJsonWithRetry;
exports.githubHeaders = githubHeaders;
exports.repoApiUrl = repoApiUrl;
exports.GITHUB_API = 'https://api.github.com';
const USER_AGENT = 'camunda-release-notes-gate';
const GITHUB_API_VERSION = '2022-11-28';
exports.MAX_RETRIES = 5;
const MAX_RETRY_AFTER_MS = 60_000; // beyond this the job should fail rather than hold a runner
/** 429, or 403 with a `retry-after` (a bare 403 is a real permission failure).
 *  5xx is transient. */
async function retryableStatus(res) {
    if (res.status === 429 || res.status >= 500)
        return true;
    if (res.status !== 403)
        return false;
    if (res.headers.get('retry-after') !== null)
        return true;
    if (res.headers.get('x-ratelimit-remaining') === '0')
        return true;
    // The secondary rate limit fires on concurrency, answers 403, and names
    // itself only in the body while the primary counter still reads full.
    try {
        return /rate limit/i.test(await res.clone().text());
    }
    catch {
        return false;
    }
}
/** The server's own wait, when it names one (capped at `retryAfterCapMs`), else
 *  exponential backoff. */
function backoffMs(res, attempt, retryAfterCapMs = MAX_RETRY_AFTER_MS) {
    const header = res?.headers.get('retry-after') ?? null;
    const seconds = header === null ? NaN : Number(header);
    if (Number.isFinite(seconds) && seconds >= 0)
        return Math.min(seconds * 1000, retryAfterCapMs);
    return 2 ** attempt * 1000;
}
/** `fetch` with backoff on a throttled or transient failure. Never retries a
 *  non-throttle failure (bare 403, 404) — the caller sees those immediately.
 *  A `sleepImpl` that throws ends the retries with its error. */
async function fetchWithRetry(url, init, sleepImpl = (ms) => new Promise((resolve) => setTimeout(resolve, ms)), { minRateLimitWaitMs = 0, retryAfterCapMs = MAX_RETRY_AFTER_MS } = {}) {
    for (let attempt = 0;; attempt++) {
        let res;
        try {
            res = await fetch(url, init);
        }
        catch (error) {
            // fetch REJECTS on a socket-level failure (reset, DNS blip) instead of
            // returning a Response, so this must be handled separately from status.
            if (attempt >= exports.MAX_RETRIES - 1) {
                const detail = error instanceof Error ? error.message : String(error);
                throw new Error(`GitHub API request never completed past ${exports.MAX_RETRIES} attempts (${url}): ${detail}`);
            }
            await sleepImpl(backoffMs(null, attempt));
            continue;
        }
        if (res.ok || !(await retryableStatus(res)))
            return res;
        if (attempt >= exports.MAX_RETRIES - 1) {
            throw new Error(`GitHub API kept returning HTTP ${res.status} past ${exports.MAX_RETRIES} attempts (${url}).`);
        }
        const unnamedRateLimit = (res.status === 403 || res.status === 429) && res.headers.get('retry-after') === null;
        const wait = backoffMs(res, attempt, retryAfterCapMs);
        await sleepImpl(unnamedRateLimit ? Math.max(wait, minRateLimitWaitMs) : wait);
    }
}
/** `fetchWithRetry` plus the body read — a truncated/empty body is retried
 *  like any other transient (GitHub answers that way under load too) instead
 *  of throwing a SyntaxError past the retry loop. */
async function fetchJsonWithRetry(url, init, sleepImpl = (ms) => new Promise((resolve) => setTimeout(resolve, ms))) {
    for (let attempt = 0;; attempt++) {
        const res = await fetchWithRetry(url, init, sleepImpl);
        if (!res.ok)
            return { ok: false, status: res.status };
        try {
            return { ok: true, status: res.status, data: (await res.json()) };
        }
        catch {
            if (attempt >= exports.MAX_RETRIES - 1) {
                throw new Error(`GitHub API returned an unparseable body past ${exports.MAX_RETRIES} attempts (${url}).`);
            }
            await sleepImpl(backoffMs(null, attempt));
        }
    }
}
/** Auth + content-negotiation headers for the token the caller passes in.
 *  The gate and the generator pass the plain `GITHUB_TOKEN` and must never get
 *  a privileged one (the gate resolves from the PR head on `pull_request`);
 *  only a real apply, run from the release workflow, gets a token that can
 *  write labels. Pass `json: true` for a JSON body. */
function githubHeaders(token, opts = {}) {
    const headers = {
        authorization: `Bearer ${token}`,
        accept: 'application/vnd.github+json',
        'x-github-api-version': GITHUB_API_VERSION,
        'user-agent': USER_AGENT,
    };
    if (opts.json)
        headers['content-type'] = 'application/json';
    return headers;
}
/** `https://api.github.com/repos/<owner>/<repo>` — the common request prefix. */
function repoApiUrl(owner, repo) {
    return `${exports.GITHUB_API}/repos/${owner}/${repo}`;
}


/***/ }),

/***/ 598:
/***/ ((module) => {

module.exports = require("node:crypto");

/***/ }),

/***/ 24:
/***/ ((module) => {

module.exports = require("node:fs");

/***/ }),

/***/ 760:
/***/ ((module) => {

module.exports = require("node:path");

/***/ })

/******/ 	});
/************************************************************************/
/******/ 	// The module cache
/******/ 	var __webpack_module_cache__ = {};
/******/ 	
/******/ 	// The require function
/******/ 	function __nccwpck_require__(moduleId) {
/******/ 		// Check if module is in cache
/******/ 		var cachedModule = __webpack_module_cache__[moduleId];
/******/ 		if (cachedModule !== undefined) {
/******/ 			return cachedModule.exports;
/******/ 		}
/******/ 		// Create a new module (and put it into the cache)
/******/ 		var module = __webpack_module_cache__[moduleId] = {
/******/ 			// no module.id needed
/******/ 			// no module.loaded needed
/******/ 			exports: {}
/******/ 		};
/******/ 	
/******/ 		// Execute the module function
/******/ 		var threw = true;
/******/ 		try {
/******/ 			__webpack_modules__[moduleId].call(module.exports, module, module.exports, __nccwpck_require__);
/******/ 			threw = false;
/******/ 		} finally {
/******/ 			if(threw) delete __webpack_module_cache__[moduleId];
/******/ 		}
/******/ 	
/******/ 		// Return the exports of the module
/******/ 		return module.exports;
/******/ 	}
/******/ 	
/************************************************************************/
/******/ 	/* webpack/runtime/asset-relocator-loader */
/******/ 	if (typeof __nccwpck_require__ !== 'undefined') __nccwpck_require__.ab = __dirname + "/";
/******/ 	
/************************************************************************/
/******/ 	
/******/ 	// startup
/******/ 	// Load entry module and return exports
/******/ 	// This entry module is referenced by other modules so it can't be inlined
/******/ 	var __webpack_exports__ = __nccwpck_require__(801);
/******/ 	module.exports = __webpack_exports__;
/******/ 	
/******/ })()
;