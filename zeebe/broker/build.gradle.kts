import buildlogic.projectArtifact
import buildlogic.ArtifactKind
plugins {
  id("buildlogic.sbe-conventions")
  id("buildlogic.test-jar-conventions")
  id("buildlogic.mutation-testing-conventions")
  id("buildlogic.container-test-conventions")
}

sbe {
  schemaFiles.from(
    layout.projectDirectory.file("src/main/resources/broker-protocol.xml"),
    layout.projectDirectory.file("src/main/resources/transfer-snapshot-schema.xml"),
  )
}

dependencies {
  compileOnly(libs.com.google.errorprone.error.prone.annotations)
  implementation(libs.org.jspecify.jspecify)
  implementation(project(":camunda-cluster"))
  implementation(libs.com.fasterxml.jackson.core.jackson.core)
  implementation(libs.com.fasterxml.jackson.core.jackson.databind)
  implementation(libs.org.springframework.security.spring.security.crypto)
  implementation(libs.org.springframework.security.spring.security.oauth2.jose)
  implementation(libs.com.fasterxml.jackson.core.jackson.annotations)
  implementation(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  implementation(libs.com.google.guava.guava)
  implementation(libs.org.rocksdb.rocksdbjni)
  implementation(libs.com.netflix.concurrency.limits.concurrency.limits.core)
  implementation(project(":zeebe-atomix-messaging-api"))
  implementation(project(":zeebe-atomix-membership-api"))
  implementation(project(":zeebe-atomix-cluster"))
  implementation(project(":zeebe-atomix-utils"))
  implementation(project(":zeebe-db"))
  api(project(":zeebe-exporter-api"))
  implementation(project(":zeebe-exporter-config-support"))
  implementation(project(":zeebe-stream-platform"))
  implementation(project(":zeebe-logstreams"))
  implementation(project(":zeebe-msgpack-value"))
  implementation(project(":zeebe-protocol-impl"))
  implementation(project(":dynamic-node-id-provider"))
  implementation(project(":zeebe-protocol"))
  implementation(project(":zeebe-snapshots"))
  implementation(project(":zeebe-transport"))
  implementation(project(":zeebe-broker-client"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  implementation(project(":zeebe-scheduler"))
  implementation(project(":zeebe-workflow-engine-api"))
  api(libs.io.camunda.fanout.fanout.client)
  implementation(project(":zeebe-cluster-behavior-api"))
  implementation(project(":zeebe-cluster-behavior-impl"))
  implementation(project(":zeebe-backup"))
  implementation(project(":zeebe-backup-store-s3"))
  implementation(project(":zeebe-backup-store-gcs"))
  implementation(project(":zeebe-backup-store-azure"))
  implementation(project(":zeebe-backup-store-filesystem"))
  implementation(project(":zeebe-journal"))
  implementation(project(":zeebe-log-format"))
  implementation(project(":zeebe-metadata-store-api"))
  implementation(project(":zeebe-metadata-store-raft"))
  api(project(":zeebe-cluster-config-api"))
  implementation(project(":zeebe-cluster-config-impl"))
  implementation(project(":zeebe-restore"))
  implementation(libs.io.netty.netty.common)
  testImplementation(libs.io.camunda.identity.sdk)
  implementation(libs.io.micrometer.micrometer.core)
  implementation(libs.io.micrometer.micrometer.commons)
  api(libs.io.opentelemetry.opentelemetry.api)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(libs.org.springframework.boot.spring.boot.actuator)
  implementation(libs.org.springframework.spring.beans)
  implementation(libs.org.springframework.spring.context)
  implementation(libs.org.springframework.spring.core)
  implementation(project(":camunda-security-core"))
  implementation(libs.io.camunda.security.library.api)
  implementation(libs.io.camunda.security.library.validation)
  implementation(project(":camunda-secret-store-api"))
  implementation(project(":zeebe-rebalance"))
  implementation(project(":camunda-service"))
  implementation(project(":camunda-search-client"))
  implementation(libs.org.agrona.agrona)
  implementation(libs.org.apache.commons.commons.lang3)
  testImplementation(libs.org.springframework.boot.spring.boot)
  testImplementation(projectArtifact(":zeebe-atomix-cluster", ArtifactKind.TESTS))
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
  testImplementation(project(":zeebe-backup-segment"))
  testImplementation(project(":zeebe-log-records"))
  testImplementation(project(":zeebe-bpmn-model"))
  testImplementation(projectArtifact(":zeebe-logstreams", ArtifactKind.TESTS))
  testImplementation(projectArtifact(":zeebe-util", ArtifactKind.TESTS))
  testRuntimeOnly(project(":zeebe-workflow-engine"))
  testImplementation(project(":zeebe-protocol-test-util"))
  testImplementation(project(":zeebe-test-util"))
  testImplementation(project(":zeebe-exporter-test"))
  testImplementation(projectArtifact(":zeebe-db", ArtifactKind.TESTS))
  testImplementation(libs.junit.junit)
  testImplementation(libs.org.testcontainers.testcontainers)
  testImplementation(libs.net.bytebuddy.byte.buddy)
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.io.netty.netty.handler)
  testImplementation(libs.org.bouncycastle.bcpkix.jdk18on)
  testImplementation(libs.org.bouncycastle.bcprov.jdk18on)
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
  testImplementation(libs.com.fasterxml.jackson.dataformat.jackson.dataformat.yaml)
  testImplementation(libs.org.openjdk.jmh.jmh.core)
  testImplementation(libs.org.openjdk.jmh.jmh.generator.annprocess)
  testAnnotationProcessor(libs.org.openjdk.jmh.jmh.generator.annprocess)
}

val containerCpuTestImage = "localhost/camunda-container-cpu-test:current"

val buildContainerCpuTestImage =
  tasks.register<Exec>("buildContainerCpuTestImage") {
    group = "verification"
    description = "Builds the tiny test image used by ContainerCpuCapacityDockerIT."
    workingDir = projectDir
    inputs.files(
      "src/main/java/io/camunda/zeebe/broker/partitioning/ContainerCpuCapacity.java",
      "src/test/java/io/camunda/zeebe/broker/partitioning/ContainerCpuCapacityProbe.java",
      "src/test/resources/container-cpu/Dockerfile",
      "src/test/resources/container-cpu/build-image.sh",
    )
    outputs.upToDateWhen { false }
    commandLine("bash", "src/test/resources/container-cpu/build-image.sh", containerCpuTestImage)
  }

tasks.named("dockerIt") { dependsOn(buildContainerCpuTestImage) }

description = "Zeebe Broker"
