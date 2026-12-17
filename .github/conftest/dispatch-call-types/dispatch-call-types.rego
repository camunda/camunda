# Find workflows that fail on a manual run because of what they pass to a reusable workflow.
#
# The problem
# -----------
# Two workflows are involved:
#
# - `publish.yml` is a reusable workflow. It declares typed inputs:
#
#       on:
#         workflow_call:
#           inputs:
#             retries: {type: number}
#             dry-run: {type: boolean}
#
# - `release.yml` is the workflow that people start. It has both a
#   `workflow_dispatch` and a `workflow_call` trigger, and passes its own inputs
#   to `publish.yml`:
#
#       on:
#         workflow_dispatch:
#           inputs:
#             retries: {type: number}
#         workflow_call:
#           inputs:
#             retries: {type: number}
#             dry-run: {type: boolean}
#
#       jobs:
#         publish:
#           uses: ./.github/workflows/publish.yml
#           with:
#             retries: ${{ inputs.retries }}
#             dry-run: ${{ inputs.dry-run }}
#
# When another workflow calls `release.yml`, its inputs keep their types and
# the run works.
#
# When someone starts `release.yml` manually (workflow_dispatch), the run of
# `release.yml` fails before any of its jobs starts. GitHub checks the `with:`
# values of the `publish` job against the input types of `publish.yml`, and
# reports "Unexpected value" errors. `publish.yml` does not run. The two values
# are wrong for these reasons:
#
# 1. `inputs.retries` is a string. In the `inputs` context of a workflow_dispatch
#    run, only boolean inputs are booleans; all other types, including number,
#    are strings. The number input `retries` of `publish.yml` rejects a string.
# 2. `inputs.dry-run` is empty. It is declared for workflow_call only, so a
#    workflow_dispatch run does not set it. The boolean input `dry-run` of
#    `publish.yml` rejects an empty string.
#
# The policy reports these values in `release.yml`, where the fix goes.
#
# A job output (`${{ needs.<job>.outputs.<name> }}`) and a configuration variable
# (`${{ vars.<name> }}`) are always strings, on every trigger. Passed as is to the
# number or boolean input of `publish.yml`, they fail the run of `release.yml` in the
# same way, also when another workflow calls `release.yml`.
#
# actionlint does not report this: it types a workflow_dispatch number input as a
# number. See https://github.com/orgs/community/discussions/67182.
#
# What the policy checks
# ----------------------
# For each workflow with a workflow_dispatch trigger, for each job that calls a
# reusable workflow found in the same checkout, for each `with:` value:
#
# - The callee input must be a number or a boolean. String inputs accept anything.
# - The value must be a bare `${{ inputs.<name> }}`. Any other expression, such as
#   `${{ fromJSON(inputs.retries) }}` or `${{ inputs.dry-run || false }}`, is accepted:
#   the policy assumes it converts the value.
#
# The value is then reported if one of these is true:
#
# - `<name>` is not a workflow_dispatch input (it is empty on a manual run).
# - The callee input is a number (a workflow_dispatch input is never a number).
# - The callee input is a boolean and `<name>` is not a boolean workflow_dispatch
#   input.
#
# For all workflows, whatever their triggers, a bare `${{ needs.<job>.outputs.<name> }}`
# or `${{ vars.<name> }}` passed to a number or boolean input is also reported.
#
# Limits
# ------
# - Callees on another ref of this repository (`camunda/camunda/...@main`) are
#   read from this checkout. The policy does not fetch them. Callees in another
#   repository are not checked.
# - The check is on the workflow files only. It does not run anything on GitHub.
#
# Usage
# -----
# The policy needs `release.yml` and `publish.yml` in the same input, so conftest
# runs with `--combine`: `input` is then a list of `{"path": ..., "contents": ...}`
# objects, one for each workflow file. The package is not `main`, so the other
# conftest run of `ci.yml`, which loads all of `.github` without `--combine`,
# skips this policy. From the repository root:
#
#     conftest test --combine --namespace dispatch_call_types \
#       --policy .github/conftest/dispatch-call-types .github/workflows/*.y*ml
package dispatch_call_types

import rego.v1

# Input types of a reusable workflow that reject a string.
typed := {"number", "boolean"}

# A `with:` value that only passes an input of the calling workflow.
bare_input := `^\s*\$\{\{\s*inputs\.([\w-]+)\s*\}\}\s*$`

# A `with:` value that only passes a job output or a configuration variable.
bare_string := `^\s*\$\{\{\s*(needs\.[\w-]+\.outputs\.[\w-]+|vars\.\w+)\s*\}\}\s*$`

# Returns the parsed workflow at `path`. A file that starts with `---` also gives an empty
# document with the same path: only the object document is kept.
workflow(path) := file.contents if {
	some file in input
	file.path == path
	is_object(file.contents)
}

# Returns the path of the called workflow, for a local call (`./.github/workflows/x.yml`).
callee_path(uses) := trim_prefix(uses, "./") if startswith(uses, "./")

# Returns the path of the called workflow, for a call to this repository on any ref
# (`camunda/camunda/.github/workflows/x.yml@main`).
callee_path(uses) := concat("", [".github/workflows/", m[1]]) if {
	m := regex.find_all_string_submatch_n(`^camunda/camunda/\.github/workflows/([^@]+)@`, uses, 1)[0]
}

# Returns the `workflow_dispatch` inputs of a workflow, from its triggers (the `on:` value).
# A trigger without inputs gives `{}`. A workflow without the trigger gives nothing.
dispatch_inputs(on) := object.get(on.workflow_dispatch, "inputs", {}) if is_object(on.workflow_dispatch)

dispatch_inputs(on) := {} if {
	is_object(on)
	on.workflow_dispatch == null
}

dispatch_inputs(on) := {} if {
	is_array(on)
	"workflow_dispatch" in on
}

dispatch_inputs(on) := {} if on == "workflow_dispatch"

# Returns the declared type of an input. GitHub uses `string` when `type` is missing.
input_type(event, name) := object.get(event.inputs[name], "type", "string")

# Each `with:` entry of a job that calls a workflow of the checkout, when the input of the
# called workflow is a `number` or a `boolean`: only these types reject a string.
typed_entries contains entry if {
	some caller in input
	some job_name, job in caller.contents.jobs
	callee := workflow(callee_path(job.uses))
	some name, value in job["with"]
	callee_type := input_type(callee["true"].workflow_call, name)
	callee_type in typed
	entry := {"path": caller.path, "job": job_name, "input": name, "type": callee_type, "value": sprintf("%v", [value])}
}

# A value that passes an input of the calling workflow as is. Conftest parses the YAML key
# `on` as the boolean `true`, so the triggers are under "true".
deny contains msg if {
	some entry in typed_entries
	caller_inputs := dispatch_inputs(workflow(entry.path)["true"])
	m := regex.find_all_string_submatch_n(bare_input, entry.value, 1)[0]
	dispatch_input := object.get(caller_inputs, m[1], null)

	problem := check(dispatch_input, entry.type)
	msg := sprintf("%s: job %s, input %s (%s): %s", [entry.path, entry.job, entry.input, entry.type, problem])
}

# A value that passes a job output or a configuration variable as is.
deny contains msg if {
	some entry in typed_entries
	m := regex.find_all_string_submatch_n(bare_string, entry.value, 1)[0]
	msg := sprintf("%s: job %s, input %s (%s): %s is always a string; wrap it in fromJSON()", [entry.path, entry.job, entry.input, entry.type, m[1]])
}

# The input is not a `workflow_dispatch` input: it is empty on a manual run.
check(null, _) := "not a workflow_dispatch input, so it is empty on workflow_dispatch"

# A `number` input of the called workflow always gets a string on a manual run.
check(dispatch_input, "number") := "is a string on workflow_dispatch; wrap it in fromJSON()" if {
	dispatch_input != null
}

# A `boolean` input of the called workflow gets a boolean only from a `boolean` input.
check(dispatch_input, "boolean") := "is not a boolean on workflow_dispatch" if {
	dispatch_input != null
	object.get(dispatch_input, "type", "string") != "boolean"
}
