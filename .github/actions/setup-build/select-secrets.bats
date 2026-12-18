#!/usr/bin/env bats

setup() {
  export WORKFLOW_REF=camunda/camunda/.github/workflows/ci.yml@refs/heads/main
  export CAMUNDA_NEXUS=true C8RUN_NEXUS=false DOCKERHUB=false DOCKERHUB_READONLY=false
  export MINIMUS=false HARBOR=false ARTIFACTORY_PUBLISH=false GRADLE=false
  script="$BATS_TEST_DIRNAME/select-secrets.sh"
}

@test "default build requests only the monorepo read-only Nexus account" {
  run bash "$script"
  [ "$status" -eq 0 ]
  [ "$output" = "requests=secret/data/products/camunda/ci/nexus USER | nexus-mirror-username; secret/data/products/camunda/ci/nexus PASSWORD | nexus-mirror-password;" ]
}

@test "C8Run packaging requests exactly its own Nexus credentials" {
  run env C8RUN_NEXUS=true bash "$script"
  [ "$status" -eq 0 ]
  [ "$output" = "requests=secret/data/products/smx/ci/nexus-c8run USER | nexus-mirror-username; secret/data/products/smx/ci/nexus-c8run PASSWORD | nexus-mirror-password;" ]
}

@test "a build without credential-dependent features needs no Vault login" {
  run env CAMUNDA_NEXUS=false bash "$script"
  [ "$status" -eq 0 ]
  [ "$output" = "requests=" ]
}

@test "a mixed build selects the team read-only account, publishing and Gradle" {
  run env WORKFLOW_REF=camunda/camunda/.github/workflows/zeebe-ci.yaml@refs/heads/stable/8.10 \
    CAMUNDA_NEXUS=false DOCKERHUB_READONLY=true ARTIFACTORY_PUBLISH=true GRADLE=true bash "$script"
  [ "$status" -eq 0 ]
  [[ "$output" == *"products/zeebe/ci/zeebe REGISTRY_HUB_DOCKER_COM_PSW_READ_ONLY | dockerhub-token;"* ]]
  [[ "$output" == *"artifactory-publish-token;"* && "$output" == *"gradle-encryption-key;"* ]]
  [[ "$output" != *"nexus-mirror-"* && "$output" != *"harbor-"* && "$output" != *"minimus-"* ]]
}

@test "the load test build keeps all three registry logins without publish credentials" {
  run env WORKFLOW_REF=camunda/camunda/.github/workflows/camunda-load-test-build.yml@refs/heads/main \
    DOCKERHUB_READONLY=true HARBOR=true MINIMUS=true bash "$script"
  [ "$status" -eq 0 ]
  [[ "$output" == *"products/camunda/ci/github-actions REGISTRY_HUB_DOCKER_COM_PSW_READ_ONLY | dockerhub-token;"* ]]
  [[ "$output" == *"minimus-token;"* && "$output" == *"harbor-username;"* && "$output" == *"harbor-password;"* ]]
  [[ "$output" != *"artifactory-publish-"* && "$output" != *"REGISTRY_HUB_DOCKER_COM_PSW |"* ]]
}

@test "conflicting Docker Hub modes fail before a credential request" {
  run env DOCKERHUB=true DOCKERHUB_READONLY=true bash "$script"
  [ "$status" -ne 0 ]
  [[ "$output" != *"requests="* ]]
}
