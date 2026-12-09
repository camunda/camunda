import { writeFileSync } from 'node:fs';
import * as core from './gha';
import { parseDryRun, plural } from './apply/index';
import { runApply } from './apply/run';
import { fetchIssueStates, fetchLabelledNumbers } from './apply/reader';
import { githubLabelWriter } from './apply/writer';

/**
 * The `apply` entrypoint. With dry-run=true (the default) it compares the
 * generator's plan with what zcl labelled and writes the report to the job
 * summary, read-only. With dry-run=false it adds the version:<tag> labels and
 * writes apply-result.json; the step fails when any item could not be labelled.
 */
async function run(): Promise<void> {
  const [owner, repo] = (process.env.GITHUB_REPOSITORY ?? '').split('/');
  if (!owner || !repo) throw new Error(`GITHUB_REPOSITORY must be set to "owner/repo", got "${process.env.GITHUB_REPOSITORY ?? ''}".`);
  const token = core.getInput('token', { required: true });
  const inputDir = core.getInput('input-dir') || '.';
  const dryRun = parseDryRun(core.getInput('dry-run'));

  const result = await runApply(
    {
      inputDir,
      dryRun,
      generateOutcome: core.getInput('generate-outcome'),
      repository: `${owner}/${repo}`,
    },
    {
      labelled: (label) => fetchLabelledNumbers(token, owner, repo, label),
      issueStates: (numbers) => fetchIssueStates(token, owner, repo, numbers),
      writer: dryRun ? undefined : githubLabelWriter(token, owner, repo),
    },
  );

  for (const warning of result.warnings) core.warning(warning);
  await core.summary.addRaw(result.markdown).write();
  core.setOutput('compared', String(result.compared));
  if (result.divergence) writeFileSync(`${inputDir}/apply-divergence.json`, JSON.stringify(result.divergence, null, 2));
  if (result.written) {
    writeFileSync(`${inputDir}/apply-result.json`, JSON.stringify(result.written, null, 2));
    core.setOutput('applied', String(result.written.applied.issues.length + result.written.applied.pullRequests.length));
    core.setOutput('failed', String(result.written.failed.length));
    if (result.written.failed.length > 0) {
      core.setFailed(`${plural(result.written.failed.length, 'item')} could not be labelled ${result.written.label}; they are listed in the job summary and apply-result.json.`);
    }
  }
}

run().catch((err) => core.setFailed(err instanceof Error ? err.message : String(err)));
