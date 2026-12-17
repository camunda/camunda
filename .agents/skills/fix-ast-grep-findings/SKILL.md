---
name: fix-ast-grep-findings
description: "Use when `ast-grep scan` or the CI job 'Lint / ast-grep' reports a finding from `.ast-grep/rules/`, or when you add or change code covered by those rules. Gives the fix workflow and loads per-issue references such as `references/wrong-executor.md`."
---

# Fix ast-grep findings

This skill fixes findings of the ast-grep rules in `.ast-grep/rules/`. The rule set grows over time.
Read the rule that reported the finding. Do not assume a fixed list of rules.

## Commands

Run all commands from the repository root.

```sh
ast-grep scan                                   # all findings
ast-grep scan --report-style short              # one line per finding
ast-grep scan zeebe/backup-stores               # one directory
ast-grep test --skip-snapshot-tests             # rule tests
```

Install ast-grep first if the command is missing. See `.github/actions/setup-ast-grep/action.yml`
for the version that CI uses.

## Rule references

| Rule | Reference |
| --- | --- |
| `no-async-without-executor` | [`references/wrong-executor.md`](references/wrong-executor.md) |
| `no-async-without-executor-binary` | [`references/wrong-executor.md`](references/wrong-executor.md) |
| `no-completed-future-then-run` | [`references/wrong-executor.md`](references/wrong-executor.md) |

Each rule must link to a reference. Add a row when you add a rule, and add a reference file when a
rule checks a new class of problem.

## Fix a finding

1. Find the rule ID in the finding. Read `.ast-grep/rules/<rule-id>.yml`. The message, note and
   file filter describe what the rule checks and where it applies.
2. Look up the rule ID in the Rule references table above. Read the linked reference file. Each
   reference explains the general issue behind a rule family and how to choose a fix.
3. Read the code around the finding. Choose the first fix that fits the code and the reference.
   Keep the behavior the same unless the issue is the behavior itself.
4. If no reference exists, use the rule note and the code context to fix the root cause. If you
   cannot find a safe fix, ask the user. Do not silence the rule.

## Do not do this

- Do not add `// ast-grep-ignore: <rule-id>` without a reason. Write the reason in the same comment.
  A legitimate use is rare.
- Do not hide a finding with a shortcut that keeps the underlying problem. The rule reference lists
  the shortcuts that do not count as fixes.
- Do not add a new executor or thread pool to fix a finding without asking the user first. Creating
  an executor is a red flag: confirm the owner, lifetime, thread count and shutdown with the user.
- Do not change behavior beyond what the finding needs. If a fix changes the thread of a callback,
  check that the callback does not depend on the old thread.
- Do not weaken or delete a rule to make a finding disappear.

## Check the fix

1. Run `ast-grep scan <directory>`. The directory must have zero findings.
2. Build and test the changed module. Use the `gradle-run-build` skill for the commands.
3. Format the code before you commit.

## Commit

Make one commit per module. Use `fix: <effect>` with no scope. Write the effect in the header, for
example `fix: run S3 backup callbacks on the backup executor`. In the body, name the thread the code
ran on before and the thread it runs on now.

## Add a reference for a new rule family

When a new rule checks a new class of problem, add `references/<issue>.md` with the cause, the fix
options, and the shortcuts to avoid. Link it in "Fix a finding" above.
