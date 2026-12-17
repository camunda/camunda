import buildlogic.projectArtifact
import buildlogic.ArtifactKind
import buildlogic.requiredVersion
import org.gradle.api.artifacts.VersionCatalogsExtension

plugins {
  id("buildlogic.sbe-conventions")
  id("buildlogic.integration-test-conventions")
  id("buildlogic.netty-tcnative-runtime-conventions")
  id("buildlogic.test-jar-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

sbe {
  schemaFiles.from(
    layout.projectDirectory.file("src/main/resources/snapshot-schema.xml"),
    layout.projectDirectory.file("src/main/resources/cluster-messaging.xml"),
  )
}

// Maven suppresses these checks for the message decoders (zeebe/atomix/pom.xml,
// src/main/resources/suppression.xml); the code relies on switch fall-through.
tasks.named<Checkstyle>("checkstyleMain") {
  exclude("**/MessageDecoderV1.java", "**/MessageDecoderV2.java", "**/AbstractMessageDecoder.java")
}

val libsCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
val nettyVersion = libsCatalog.requiredVersion("netty")

dependencies {
  implementation(project(":camunda-cluster"))
  implementation(libs.org.jspecify.jspecify)
  api(project(":zeebe-atomix-utils"))
  api(project(":zeebe-atomix-messaging-api"))
  api(project(":zeebe-atomix-membership-api"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  implementation(project(":zeebe-scheduler"))
  implementation(project(":zeebe-protocol"))
  implementation(project(":zeebe-snapshots"))
  implementation(project(":zeebe-journal"))
  implementation(project(":zeebe-log-format"))
  api(libs.org.agrona.agrona)
  api(libs.io.netty.netty.transport)
  api(libs.io.netty.netty.codec.base)
  api(libs.io.netty.netty.codec.compression)
  api(libs.io.netty.netty.common)
  api(libs.io.netty.netty.transport.classes.epoll)
  api(libs.io.netty.netty.handler)
  implementation(libs.org.apache.commons.commons.lang3)
  implementation(libs.com.esotericsoftware.kryo)
  implementation(libs.org.slf4j.slf4j.api)
  api(libs.io.netty.netty.buffer)
  api(libs.com.google.guava.guava)
  api(libs.io.micrometer.micrometer.core)
  api(libs.io.micrometer.micrometer.commons)
  api(libs.io.netty.netty.codec.dns)
  api(libs.io.netty.netty.resolver.dns)
  api(libs.io.netty.netty.resolver)
  runtimeOnly("io.netty:netty-transport-native-epoll:${nettyVersion}:linux-x86_64")
  runtimeOnly(libs.io.netty.netty.tcnative.boringssl.static)
  testImplementation(projectArtifact(":zeebe-scheduler", ArtifactKind.TESTS))
  testImplementation(projectArtifact(":zeebe-snapshots", ArtifactKind.TESTS))
  testImplementation(libs.net.jodah.concurrentunit)
  testImplementation(libs.junit.junit)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.org.mockito.mockito.junit.jupiter)
  testImplementation(libs.org.hamcrest.hamcrest)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.org.apache.logging.log4j.log4j.api)
  testImplementation(libs.org.jmock.jmock) {
    exclude(group = "net.bytebuddy", module = "byte-buddy")
  }
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
  testImplementation(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(libs.org.bouncycastle.bcpkix.jdk18on)
  testImplementation(libs.org.bouncycastle.bcprov.jdk18on)
  compileOnly(libs.net.jcip.jcip.annotations)
}

description = "Zeebe Atomix Cluster"
