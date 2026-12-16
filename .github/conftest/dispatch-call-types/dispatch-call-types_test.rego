# Tests of dispatch-call-types.rego. Run them from the repository root with:
#
#     conftest verify --policy .github/conftest/dispatch-call-types
#
# Each test gives `input` as conftest builds it with `--combine`: a list of
# `{"path": ..., "contents": ...}` objects, here `callee.yml` and the `caller.yml`
# of the test.
package dispatch_call_types

import rego.v1

callee_yaml := `
on:
  workflow_call:
    inputs:
      ttl: {type: number}
      enabled: {type: boolean}
      name: {type: string}
jobs:
  noop:
    runs-on: ubuntu-latest
    steps:
      - run: "true"
`

# Parses a workflow as conftest does. Conftest parses the YAML key `on` as `true`, but
# `yaml.unmarshal` keeps it as "on".
parse(text) := object.union(object.remove(doc, ["on"]), {"true": doc.on}) if doc := yaml.unmarshal(text)

# Returns the errors of the policy for this calling workflow.
errors(caller_yaml) := result if {
	result := deny with input as [
		{"path": ".github/workflows/callee.yml", "contents": parse(callee_yaml)},
		{"path": ".github/workflows/caller.yml", "contents": parse(caller_yaml)},
	]
}

test_should_report_number_dispatch_input_passed_to_number_input if {
	errors(`
on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      ttl: ${{ inputs.ttl }}
`) == {".github/workflows/caller.yml: job call, input ttl (number): is a string on workflow_dispatch; wrap it in fromJSON()"}
}

test_should_report_workflow_call_only_input_passed_to_boolean_input if {
	errors(`
on:
  workflow_dispatch:
  workflow_call:
    inputs:
      enabled: {type: boolean}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ inputs.enabled }}
`) == {".github/workflows/caller.yml: job call, input enabled (boolean): not a workflow_dispatch input, so it is empty on workflow_dispatch"}
}

test_should_report_choice_dispatch_input_passed_to_boolean_input if {
	errors(`
on:
  workflow_dispatch:
    inputs:
      enabled: {type: choice, options: ["true", "false"]}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ inputs.enabled }}
`) == {".github/workflows/caller.yml: job call, input enabled (boolean): is not a boolean on workflow_dispatch"}
}

test_should_accept_boolean_dispatch_input_passed_to_boolean_input if {
	count(errors(`
on:
  workflow_dispatch:
    inputs:
      enabled: {type: boolean}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ inputs.enabled }}
`)) == 0
}

test_should_accept_converted_values if {
	count(errors(`
on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
  workflow_call:
    inputs:
      ttl: {type: number}
      enabled: {type: boolean}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      ttl: ${{ fromJSON(format('{0}', inputs.ttl)) }}
      enabled: ${{ inputs.enabled || false }}
`)) == 0
}

test_should_accept_any_value_for_string_input if {
	count(errors(`
on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      name: ${{ inputs.ttl }}
`)) == 0
}

test_should_skip_workflow_without_dispatch_trigger if {
	count(errors(`
on:
  workflow_call:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      ttl: ${{ inputs.ttl }}
`)) == 0
}

test_should_read_dispatch_trigger_from_list_form if {
	count(errors(`
on: [push, workflow_dispatch]
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ inputs.enabled }}
`)) == 1
}

test_should_read_dispatch_trigger_from_string_form if {
	count(errors(`
on: workflow_dispatch
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ inputs.enabled }}
`)) == 1
}

test_should_resolve_call_of_same_repository_on_another_ref_from_checkout if {
	count(errors(`
on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: camunda/camunda/.github/workflows/callee.yml@main
    with:
      ttl: ${{ inputs.ttl }}
`)) == 1
}

test_should_skip_workflow_of_another_repository if {
	count(errors(`
on:
  workflow_dispatch:
    inputs:
      ttl: {type: number}
jobs:
  call:
    uses: camunda/other/.github/workflows/callee.yml@main
    with:
      ttl: ${{ inputs.ttl }}
`)) == 0
}

test_should_report_job_output_passed_to_number_input if {
	errors(`
on:
  schedule:
    - cron: "0 0 * * *"
jobs:
  prepare:
    runs-on: ubuntu-latest
    outputs:
      ttl: ${{ steps.ttl.outputs.value }}
    steps:
      - id: ttl
        run: echo "value=1" >> "$GITHUB_OUTPUT"
  call:
    needs: prepare
    uses: ./.github/workflows/callee.yml
    with:
      ttl: ${{ needs.prepare.outputs.ttl }}
`) == {".github/workflows/caller.yml: job call, input ttl (number): needs.prepare.outputs.ttl is always a string; wrap it in fromJSON()"}
}

test_should_report_variable_passed_to_boolean_input if {
	errors(`
on: push
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      enabled: ${{ vars.ENABLED }}
`) == {".github/workflows/caller.yml: job call, input enabled (boolean): vars.ENABLED is always a string; wrap it in fromJSON()"}
}

test_should_accept_converted_job_output if {
	count(errors(`
on: push
jobs:
  call:
    uses: ./.github/workflows/callee.yml
    with:
      ttl: ${{ fromJSON(needs.prepare.outputs.ttl) }}
      enabled: ${{ needs.prepare.outputs.enabled == 'true' }}
`)) == 0
}
