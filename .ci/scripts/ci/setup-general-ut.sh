#!/bin/bash
#
# Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
# one or more contributor license agreements. See the NOTICE file distributed
# with this work for additional information regarding copyright ownership.
# Licensed under the Camunda License 1.0. You may not use this file
# except in compliance with the Camunda License 1.0.
#

set -euxo pipefail

#### Outputs the list of modules that the general unit tests skip, because other jobs run them:
#### - the modules of the Zeebe UT shards, given as $1
#### - the Optimize modules, which run in the Optimize unit test jobs
#### - the Operate and Tasklist modules, which run in the Operate and Tasklist unit test jobs
#### Any other module runs in the general unit tests, also a new module that is in no shard.
#### Thus each module runs in exactly one unit test job.
####
#### $1: comma-separated Zeebe UT shard modules in Maven -pl format, e.g. "':zeebe-auth',':camunda-client-java'"

shardModules="$1"

# Operate and Tasklist modules, except their QA modules: -DskipQaBuild=true leaves the QA modules out
# of the reactor, and Maven fails if -pl skips a module that is not in the reactor
isWebappModule() {
  case "$1" in
    operate-qa*|tasklist-qa*|tasklist-it-tests|tasklist-test-coverage) return 1 ;;
    operate*|tasklist*) return 0 ;;
    *) return 1 ;;
  esac
}

### Get list of all modules in monorepo
# shellcheck disable=SC2005,SC2046
rawModuleList=$(echo $(python3 .ci/scripts/ci/find-pom-artifactids.py))
echo "Raw module list: $rawModuleList"

# Convert the module list string into an array
IFS=' ' read -ra items <<< "$rawModuleList"

# Initialize an empty array for skipped modules, in the format '-:<moduleName>' that maven uses to skip modules with the -pl argument
skipped_modules=()

for item in "${items[@]}"; do
  if [[ $item == *optimize* || ",$shardModules," == *",':$item',"* ]] || isWebappModule "$item"; then
    skipped_modules+=("'-:$item'")
  fi
done

# Join the array into a comma-separated string
ut_modules=$(IFS=','; echo "${skipped_modules[*]}")

# Print the result
echo "Modules to be skipped: $ut_modules"

# shellcheck disable=SC2086
echo GENERAL_UT_MODULES=$ut_modules >> $GITHUB_ENV
