import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { APPLY_RESULT_SCHEMA_VERSION, parseGeneratorFiles, planApply, renderDegradedReport, renderReport, renderWriteReport } from './index';
import type { IssueState, LabelFailure, WriteResult } from './index';
import type { Labelled } from './reader';
import type { LabelWriter, WriteStats } from './writer';

export interface ApplyInputs {
  readonly inputDir: string;
  readonly dryRun: boolean;
  /** Outcome of the generate step; empty when the caller did not pass one. */
  readonly generateOutcome: string;
  /** "owner/repo", for links in a real apply's summary. */
  readonly repository?: string;
}

/** Reads, plus the writer a real apply needs. A dry run never touches `writer`. */
export interface ApplyDeps {
  labelled(label: string): Promise<Labelled>;
  issueStates(numbers: readonly number[]): Promise<ReadonlyMap<number, IssueState>>;
  readonly writer?: LabelWriter;
}

export interface ApplyResult {
  readonly markdown: string;
  /** Whether the generator's plan was compared with an observed baseline. False
   *  when the run was skipped or no issue carried the label, and always for a real apply. */
  readonly compared: boolean;
  /** The full plan for the run artifact; absent when the run was skipped. */
  readonly divergence?: object;
  /** What a real apply wrote, for apply-result.json; absent on a dry run. */
  readonly written?: WriteResult;
  readonly warnings: readonly string[];
}

export async function runApply(inputs: ApplyInputs, deps: ApplyDeps): Promise<ApplyResult> {
  if (!inputs.dryRun) return runWrite(inputs, deps);
  if (inputs.generateOutcome !== '' && inputs.generateOutcome !== 'success') {
    return skipped(`the generate step outcome was ${inputs.generateOutcome}, so there are no files to compare.`);
  }

  let files;
  try {
    files = parseGeneratorFiles({
      labels: readInput(inputs.inputDir, 'labels.json'),
      comments: readInput(inputs.inputDir, 'comments.json'),
      changelog: readOptionalInput(inputs.inputDir, 'changelog.json'),
    });
  } catch (error) {
    return skipped(error instanceof Error ? error.message : String(error));
  }

  const labelled = await deps.labelled(`version:${files.labels.version}`);
  // State and comments are read for the generator's issues (comment rule) and for
  // zcl-only ones (hint), once each, in batches.
  const wanted = [...new Set([...files.labels.issues, ...labelled.issues])];
  const issueFacts = await deps.issueStates(wanted);

  const plan = planApply(files, { zclIssues: labelled.issues, zclPullRequests: labelled.pullRequests, issueFacts });
  const warnings = plan.baselineEmpty ? [`No issues carry version:${plan.version}, so there was nothing to compare with.`] : [];
  const unread = wanted.filter((number) => !issueFacts.has(number));
  if (unread.length > 0) {
    warnings.push(`The state of ${unread.length} of ${wanted.length} issues could not be read (${unread.slice(0, 5).map((number) => `#${number}`).join(', ')}${unread.length > 5 ? ', …' : ''}), so the comment comparison is incomplete.`);
  }
  const truncated = [...issueFacts].filter(([, state]) => state.commentsTruncated).map(([number]) => number);
  if (truncated.length > 0) {
    warnings.push(`${truncated.length} issues have more comments than were read (${truncated.slice(0, 5).map((number) => `#${number}`).join(', ')}${truncated.length > 5 ? ', …' : ''}), so an existing comment may be missed.`);
  }
  return { markdown: renderReport(plan), compared: !plan.baselineEmpty, divergence: plan, warnings };
}

/**
 * Real apply: adds `version:<version>` to every issue and pull request in
 * labels.json that does not carry it yet, so a re-run adds nothing. Labels
 * only; comments.json is left to the weekly release-comments workflow.
 * Unlike the dry run, unusable input throws: a write that silently did
 * nothing would read as done. A failed item is recorded and the rest go on.
 */
async function runWrite(inputs: ApplyInputs, deps: ApplyDeps): Promise<ApplyResult> {
  if (!deps.writer) throw new Error('dry-run=false needs a writer; none was provided.');
  if (inputs.generateOutcome !== '' && inputs.generateOutcome !== 'success') {
    throw new Error(`The generate step outcome was ${inputs.generateOutcome}, so there is nothing to apply.`);
  }
  const files = parseGeneratorFiles({
    labels: readInput(inputs.inputDir, 'labels.json'),
    comments: readInput(inputs.inputDir, 'comments.json'),
  });
  const label = `version:${files.labels.version}`;
  const warnings: string[] = [];
  if (files.labels.issues.length + files.labels.pullRequests.length === 0) {
    warnings.push(`labels.json lists no issues or pull requests, so nothing is labelled ${label}. A release with no delivered work is unexpected: check the generate step.`);
  }
  let labelled: Labelled;
  let existingLabelsRead = true;
  try {
    labelled = await deps.labelled(label);
  } catch (error) {
    existingLabelsRead = false;
    // Adding a label an item already carries is a no-op, so labelling everything is safe.
    warnings.push(`Could not read which items already carry ${label}, so every item is labelled: ${message(error)}`);
    labelled = { issues: new Set(), pullRequests: new Set() };
  }
  const plan = planApply(files, { zclIssues: labelled.issues, zclPullRequests: labelled.pullRequests, issueFacts: new Map() });
  const toAdd = plan.operations.flatMap((operation) => (operation.type === 'add-label' ? [operation] : []));

  let labelCreated = false;
  if (toAdd.length > 0) {
    try {
      labelCreated = await deps.writer.ensureLabel(label);
    } catch (error) {
      // Adding a missing label to an issue creates it, so this is not fatal on its own.
      warnings.push(`Could not make sure ${label} exists: ${message(error)}`);
    }
  }

  const applied = { issues: [] as number[], pullRequests: [] as number[] };
  const failed: LabelFailure[] = [];
  for (const operation of toAdd) {
    try {
      await deps.writer.addLabel(operation.number, label);
      (operation.target === 'issue' ? applied.issues : applied.pullRequests).push(operation.number);
    } catch (error) {
      failed.push({ target: operation.target, number: operation.number, error: message(error) });
    }
  }

  const written: WriteResult = {
    schemaVersion: APPLY_RESULT_SCHEMA_VERSION,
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
  return { markdown: renderWriteReport(written, inputs.repository), compared: false, written, warnings };
}

const throttling = (stats: WriteStats | undefined): WriteResult['throttling'] => ({
  retries: stats?.retries ?? 0,
  waitedSeconds: Math.round((stats?.waitedMs ?? 0) / 1000),
});

const message = (error: unknown): string => (error instanceof Error ? error.message : String(error));

function skipped(reason: string): ApplyResult {
  return { markdown: renderDegradedReport(reason), compared: false, warnings: [`Apply dry run skipped: ${reason}`] };
}

function readInput(directory: string, name: string): string {
  try {
    return readFileSync(join(directory, name), 'utf8');
  } catch {
    throw new Error(`${name} not found in ${directory}.`);
  }
}

/** changelog.json only adds facts to hints, so its absence is not a reason to skip. */
function readOptionalInput(directory: string, name: string): string | undefined {
  try {
    return readFileSync(join(directory, name), 'utf8');
  } catch {
    return undefined;
  }
}
