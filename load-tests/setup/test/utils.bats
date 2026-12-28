#!/usr/bin/env bats

# Tests for parse_namespace in utils.sh, which turns the name of a load test into its namespace.
# newLoadTest.sh, newCloudLoadTest.sh and the load test workflows all use it.

bats_require_minimum_version 1.5.0

setup() {
  source "${BATS_TEST_DIRNAME}/../utils.sh"
}

@test "should add the missing c8- prefix" {
  # when
  run --separate-stderr parse_namespace "foo"
  # then
  [ "$status" -eq 0 ]
  [ "$output" = "c8-foo" ]
}

@test "should keep a valid namespace as it is" {
  # when
  run --separate-stderr parse_namespace "c8-foo-1"
  # then
  [ "$status" -eq 0 ]
  [ "$output" = "c8-foo-1" ]
  [ -z "$stderr" ]
}

@test "should lowercase the name" {
  # when
  run --separate-stderr parse_namespace "INC-5337"
  # then
  [ "$status" -eq 0 ]
  [ "$output" = "c8-inc-5337" ]
}

@test "should not prefix a name that starts with C8- twice" {
  # when
  run --separate-stderr parse_namespace "C8-foo"
  # then
  [ "$status" -eq 0 ]
  [ "$output" = "c8-foo" ]
}

@test "should reject a name that is still invalid in lowercase" {
  # when
  run --separate-stderr parse_namespace "My_Test"
  # then
  [ "$status" -eq 1 ]
  [ -z "$output" ]
  [[ "$stderr" == *"Allowed: lowercase letters, digits, '-'"* ]]
}

@test "should reject a name that contains a newline" {
  # given a name that would add a second variable to $GITHUB_OUTPUT
  # when
  run --separate-stderr parse_namespace $'foo\nimage-tag=bar'
  # then
  [ "$status" -eq 1 ]
  [ -z "$output" ]
}

@test "should reject a name that ends with a newline" {
  # when
  run --separate-stderr parse_namespace $'foo\n'
  # then
  [ "$status" -eq 1 ]
  [ -z "$output" ]
}

@test "should reject a line break before the name is printed" {
  # given a name that would put a workflow command on its own line in the log of GitHub Actions
  # when
  run --separate-stderr parse_namespace $'foo\r::warning::injected'
  # then
  [ "$status" -eq 1 ]
  [ -z "$output" ]
  [ "$stderr" = "Error: namespace name contains a line break." ]
}

@test "should reject an empty name" {
  # when
  run --separate-stderr parse_namespace ""
  # then
  [ "$status" -eq 1 ]
  [ -z "$output" ]
}

@test "should count the c8- prefix in the limit of 63 characters" {
  # given the longest name that fits together with the prefix
  name="$(printf 'a%.0s' {1..60})"
  # when
  run --separate-stderr parse_namespace "$name"
  # then
  [ "$status" -eq 0 ]
  [ "$output" = "c8-$name" ]

  # when one character is added
  run --separate-stderr parse_namespace "${name}a"
  # then
  [ "$status" -eq 1 ]
  [ -z "$output" ]
}
