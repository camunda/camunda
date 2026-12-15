#!/usr/bin/env node
//
// The daily Slack board of the OC flakiness fix agent
// (.github/workflows/c8-orchestration-cluster-flakiness-fix.yml).
//
// The pick job posts one message listing every test it dispatched, and each
// dispatched run rewrites that same message when it reaches a verdict, so the
// channel carries one live row per test instead of a burst of final reports
// hours apart.
//
//   node board.mjs --init targets.json --date 2026-11-12 --run-url <url>
//                  [--postmerge postmerge.json] [--owner <slack-user-id>]
//     -> board JSON on stdout, every row "dispatched", plus the standing
//        verdicts on the fixes that already merged
//
//   node board.mjs --set board.json --fp ab12cd34 --status open_pr
//                  [--detail "..."] [--pr <url>] [--run <url>] [--rate 100]
//     -> the same board with that row replaced
//
//   node board.mjs --merge board.json --targets targets.json
//                  [--postmerge postmerge.json] [--owner <slack-user-id>]
//     -> the board with any target it does not yet carry appended
//
// Every change bumps `rev`. Writers overlap, so the one that publishes to
// Slack must be able to tell whether the board it holds is still the newest:
// a lower rev means somebody has already published a board that includes this
// one's row, and publishing the older snapshot would put that row back to
// "still running".
//
//   node board.mjs --render board.json [--now 2026-11-12T09:21:00Z]
//     -> the Slack mrkdwn text of the board message
//
//   node board.mjs --render-postmerge board.json
//     -> the Slack mrkdwn text of the "Merged fixes" thread reply, or nothing
//        when no merged fix is under watch
//
// A --set for a fingerprint the board does not carry is a no-op rather than an
// error: a manually dispatched run names a board it was never listed on, and
// failing there would turn a successful fix into a red run.

import {parseArgs, readJson} from './report.mjs';
import {pathToFileURL} from 'node:url';

export const CHANNEL = 'c8-orchestration-cluster-e2e-test-results';

const SCOPE =
  'Scope: the flakiest test(s) of the last OC E2E / API-ES nightlies, every version';

// How each verdict reads in the channel. `resolved` is false only for a run
// still in flight, so the headline counts what is still outstanding.
const STATUS = {
  dispatched: {icon: ':hourglass:', label: 'still running', resolved: false},
  open_pr: {icon: ':white_check_mark:', label: 'fixed', resolved: true},
  delete_branch: {icon: ':x:', label: 'closed — no improvement', resolved: true},
  not_reproduced: {
    icon: ':seedling:',
    label: 'the flake did not reproduce — nothing to fix',
    resolved: true,
  },
  blocked: {icon: ':wrench:', label: 'never reached a verdict', resolved: true},
  skipped: {
    icon: ':no_entry_sign:',
    label: 'skipped — a fix branch already covers this test',
    resolved: true,
  },
  superseded: {
    icon: ':no_entry_sign:',
    label: 'superseded — the same change landed on the target branch first',
    resolved: true,
  },
  infra: {icon: ':wrench:', label: 'the run failed before any verdict', resolved: true},
};

// The endings in which nobody measured the test: the stack never came up, the
// agent job died, or the run was lost. They need a person to repair the
// harness, and another fix agent tomorrow would hit the same wall.
const NEEDS_A_PERSON = ['blocked', 'infra'];

const statusOf = (row) => STATUS[row.status] ?? STATUS.dispatched;

// Slack renders a bare < or & inside mrkdwn as markup, which silently eats
// part of a test title (`a <b> c` loses `<b>`).
export function escape(text) {
  return String(text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;');
}

const link = (url, text) => (url ? `<${url}|${escape(text)}>` : escape(text));

const asRow = (t) => ({
  fp: t.fp,
  version: t.version,
  file: t.file,
  title: (t.titlePath ?? []).join(' › '),
  cells: t.cells ?? [],
  status: 'dispatched',
  detail: '',
  pr: '',
  run: '',
});

export function initBoard({
  targets,
  date,
  runUrl = '',
  channel = CHANNEL,
  postMerge = [],
  owner = '',
}) {
  return {
    date,
    channel,
    ts: '',
    rev: 1,
    run_url: runUrl,
    // Stored on the board, not passed to --render: every dispatched run
    // re-renders this message from the stored board, so an owner that lived
    // only in the pick job's environment would drop off the first rewrite.
    owner,
    rows: targets.map(asRow),
    post_merge: postMerge,
  };
}

// A second pick on the same day -- a re-run, or a manual dispatch -- must not
// replace the board the already-running agents are updating: their rows would
// vanish and their verdicts would land on a board nobody is reading.
// Takes either picked targets or rows of an already-built board, so the pick
// can merge the board it would have posted into the one already in the channel.
// `postMerge` is a fresh measurement of the same merged fixes, so the later
// one replaces the board's rather than being appended to it.
export function mergeTargets(board, targets, postMerge, owner) {
  const known = new Set((board.rows ?? []).map((r) => r.fp));
  const added = targets
    .filter((t) => !known.has(t.fp))
    .map((t) => (t.titlePath ? asRow(t) : t));
  return {
    ...board,
    rev: (board.rev ?? 0) + 1,
    rows: [...(board.rows ?? []), ...added],
    post_merge: postMerge ?? board.post_merge ?? [],
    // Only when the board has none: the owner the channel was already told
    // about owns the day, even if the roster has rolled over since.
    owner: board.owner || owner || '',
  };
}

export function setRow(board, {fp, status, detail = '', pr = '', run = '', rate}) {
  if (!STATUS[status]) {
    throw new Error(`board.mjs: unknown status "${status}"`);
  }
  // The pick writes `dispatched` only to attach the run link, and it can lose
  // the race: a run that is skipped, or that fails outright, reaches its
  // verdict while the pick is still resolving the ids of the runs after it.
  // Putting that verdict back to "still running" would strand the row there
  // for good, and the child's own write already carries the same run link.
  const current = (board.rows ?? []).find((r) => r.fp === fp);
  if (status === 'dispatched' && current && current.status !== 'dispatched') {
    return board;
  }
  return {
    ...board,
    rev: (board.rev ?? 0) + 1,
    rows: (board.rows ?? []).map((row) =>
      row.fp === fp
        ? {
            ...row,
            status,
            detail,
            pr,
            run,
            ...(rate === undefined || rate === null || rate === '' ? {} : {rate: Number(rate)}),
          }
        : row,
    ),
  };
}

// The one line a row contributes to the "Run details" list.
function renderRow(row) {
  const {icon} = statusOf(row);
  const where = row.cells?.length > 0 ? ` (${escape(row.cells.join(', '))})` : '';
  const head = `  ${icon} \`${escape(row.file)}\`${row.title ? ` › ${escape(row.title)}` : ''}${where}`;
  const outcome = outcomeText(row);
  return outcome ? `${head} — ${outcome}` : head;
}

function outcomeText(row) {
  const {label} = statusOf(row);
  if (row.status === 'open_pr') {
    // The 100% case is what the channel is scanning for: a test that is
    // actually fixed, not merely improved past the threshold.
    const rate =
      row.rate === 100
        ? 'fixed — 100% pass rate'
        : row.rate >= 0
          ? `fixed — ${row.rate}% pass rate`
          : 'fixed';
    const prNumber = String(row.pr ?? '').match(/\/pull\/(\d+)/)?.[1];
    return link(row.pr, prNumber ? `PR #${prNumber} ${rate}` : rate);
  }
  if (row.status === 'dispatched') {
    return row.run ? link(row.run, label) : label;
  }
  const text = row.detail ? `${label} — ${row.detail}` : label;
  return row.run ? link(row.run, text) : escape(text);
}

// The only part of the board measured outside the agent's own runs: for each
// fix that merged, how the nightlies have treated the test since. It is a
// thread reply rather than part of the board message: it grows with every fix
// that merges and would otherwise push the day's own runs -- what the channel
// opens the message for -- below the fold.
//
// A bare count answers nothing the channel asks -- "11 holding" reads the same
// whether those fixes have survived six nights or one. So every fix that is
// not yet settled is named with the nights behind it, and the ones that have
// settled are summarised with the range they held for. Without the nights the
// reader cannot tell evidence from an empty week.
function postMergeLines(board) {
  const items = board.post_merge ?? [];
  if (items.length === 0) return [];
  const of = (verdict) => items.filter((i) => i.verdict === verdict);
  const reflaked = of('re-flaked');
  const holding = [...of('clean'), ...of('clean-in-window')];
  // Not yet an answer either way: no nightly has run the test since the merge,
  // or too few have to tell a fix from a quiet week.
  const early = [...of('too-early'), ...of('pending')];

  const parts = [];
  if (holding.length > 0) parts.push(`:white_check_mark: ${holding.length} holding`);
  if (reflaked.length > 0) parts.push(`:warning: ${reflaked.length} re-flaked`);
  if (early.length > 0) parts.push(`:hourglass: ${early.length} too early to tell`);

  const lines = [
    `:shield: *Merged fixes — ${items.length} under watch*` +
      (parts.length > 0 ? ` — ${parts.join('  |  ')}` : ''),
  ];
  const describe = (icon, item) => {
    const prNumber = String(item.pr ?? '').match(/\/pull\/(\d+)/)?.[1];
    const pr = prNumber ? ` (${link(item.pr, `PR #${prNumber}`)})` : '';
    const title = item.title ? ` › ${escape(item.title)}` : '';
    return (
      `  ${icon} ${escape(item.version)} \`${escape(item.file)}\`${title}${pr}` +
      ` — ${escape(item.post_merge?.summary ?? '')}`
    );
  };
  lines.push(...reflaked.map((item) => describe(':warning:', item)));
  lines.push(...early.map((item) => describe(':hourglass:', item)));
  if (holding.length > 0) {
    const nights = holding.map((i) => i.post_merge?.nightlies ?? 0);
    const low = Math.min(...nights);
    const high = Math.max(...nights);
    lines.push(
      `  :white_check_mark: ${holding.length} holding — clean` +
        ` ${low === high ? `${low}` : `${low}–${high}`} night(s) each since the merge.`,
    );
  }
  const partial = of('clean-in-window').length;
  if (partial > 0) {
    lines.push(
      `  :grey_question: ${partial} of them merged before the report window starts,` +
        ' so only the nights inside the window were measured.',
    );
  }
  return lines;
}

// Empty when nothing has merged yet, which the caller reads as "post no reply".
export function renderPostMerge(board) {
  return postMergeLines(board).join('\n');
}

export function render(board, {now = new Date()} = {}) {
  const rows = board.rows ?? [];
  const stamp = new Date(now).toISOString().slice(11, 16);
  const lines = [
    `:robot_face: *OC Flakiness Fix Agent — ${escape(board.date)}* _(updated ${stamp} UTC)_`,
    SCOPE,
  ];
  // The same line the nightly triage board carries, for the same reason: the
  // fix PRs are assigned to whoever holds OC triage that day, so the channel
  // can see who they landed on without opening one.
  if (board.owner) lines.push(`:bust_in_silhouette: Owner: <@${escape(board.owner)}>`);

  if (rows.length === 0) {
    lines.push(
      ':seedling: *No test met the bar today* — every candidate was already covered by a fix branch or is still cooling down.',
    );
    if (board.run_url) {
      lines.push('', `<${board.run_url}|Pick run> :arrow_right:`);
    }
    return lines.join('\n');
  }

  const count = (pred) => rows.filter(pred).length;
  const resolved = count((r) => statusOf(r).resolved);
  const parts = [];
  const fixed = count((r) => r.status === 'open_pr');
  const perfect = count((r) => r.status === 'open_pr' && r.rate === 100);
  if (fixed > 0) {
    parts.push(
      `:white_check_mark: ${fixed} fixed${perfect > 0 ? ` (${perfect} at 100%)` : ''}`,
    );
  }
  const closed = count((r) => r.status === 'delete_branch');
  if (closed > 0) parts.push(`:x: ${closed} closed (no improvement)`);
  const green = count((r) => r.status === 'not_reproduced');
  if (green > 0) parts.push(`:seedling: ${green} did not reproduce`);
  const skipped = count(
    (r) => r.status === 'skipped' || r.status === 'superseded',
  );
  if (skipped > 0) parts.push(`:no_entry_sign: ${skipped} skipped`);
  const stuck = count((r) => NEEDS_A_PERSON.includes(r.status));
  if (stuck > 0) parts.push(`:wrench: ${stuck} never reached a verdict`);
  const running = count((r) => r.status === 'dispatched');
  if (running > 0) parts.push(`:hourglass: ${running} still running`);

  let health = `:bar_chart: *${resolved}/${rows.length} run(s) resolved*`;
  if (parts.length > 0) health += ` — ${parts.join('  |  ')}`;
  lines.push(health, '', '*Run details:*');

  const versions = [...new Set(rows.map((r) => r.version))];
  for (const [i, version] of versions.entries()) {
    const forVersion = rows.filter((r) => r.version === version);
    if (i > 0) lines.push('');
    lines.push(`*${escape(version)}* — ${forVersion.length} test(s)`);
    lines.push(...forVersion.map(renderRow));
  }

  const blocked = rows.filter((r) => NEEDS_A_PERSON.includes(r.status));
  if (blocked.length > 0) {
    lines.push(
      '',
      `:rotating_light: *${blocked.length} target(s) never reached a verdict — this needs a person, not another fix agent*`,
    );
    lines.push(
      ...blocked.map(
        (r) =>
          `• ${escape(r.version)} \`${escape(r.file)}\` — ${escape(r.detail || statusOf(r).label)}` +
          (r.run ? ` (<${r.run}|run>)` : ''),
      ),
    );
  }

  if (board.run_url) {
    lines.push('', `<${board.run_url}|Pick run> :arrow_right:`);
  }
  return lines.join('\n');
}

if (import.meta.url === pathToFileURL(process.argv[1]).href) {
  const args = parseArgs(process.argv.slice(2));
  if (args.init !== undefined) {
    const targets = readJson(args.init, []);
    process.stdout.write(
      `${JSON.stringify(
        initBoard({
          targets,
          date: args.date,
          runUrl: args['run-url'] ?? '',
          channel: args.channel || CHANNEL,
          postMerge: args.postmerge ? readJson(args.postmerge, []) : [],
          owner: args.owner ?? '',
        }),
      )}\n`,
    );
  } else if (args.set !== undefined) {
    const board = readJson(args.set, null);
    if (!board) {
      console.error(`board.mjs: cannot read ${args.set}`);
      process.exit(2);
    }
    process.stdout.write(
      `${JSON.stringify(
        setRow(board, {
          fp: args.fp,
          status: args.status,
          detail: args.detail ?? '',
          pr: args.pr ?? '',
          run: args.run ?? '',
          rate: args.rate,
        }),
      )}\n`,
    );
  } else if (args.merge !== undefined) {
    const board = readJson(args.merge, null);
    if (!board) {
      console.error(`board.mjs: cannot read ${args.merge}`);
      process.exit(2);
    }
    process.stdout.write(
      `${JSON.stringify(
        mergeTargets(
          board,
          readJson(args.targets, []),
          args.postmerge ? readJson(args.postmerge, []) : undefined,
          args.owner ?? '',
        ),
      )}\n`,
    );
  } else if (args['render-postmerge'] !== undefined) {
    const board = readJson(args['render-postmerge'], null);
    if (!board) {
      console.error(`board.mjs: cannot read ${args['render-postmerge']}`);
      process.exit(2);
    }
    process.stdout.write(renderPostMerge(board));
  } else if (args.render !== undefined) {
    const board = readJson(args.render, null);
    if (!board) {
      console.error(`board.mjs: cannot read ${args.render}`);
      process.exit(2);
    }
    process.stdout.write(render(board, {now: args.now ? new Date(args.now) : new Date()}));
  } else {
    console.error(
      'board.mjs: one of --init, --set, --merge, --render or --render-postmerge is required',
    );
    process.exit(2);
  }
}
