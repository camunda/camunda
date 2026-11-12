plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.integration-test-conventions")
  id("buildlogic.test-jar-conventions")
}

dependencies {
  implementation(libs.org.jspecify.jspecify)
  api(project(":zeebe-protocol"))
  api(project(":zeebe-util"))
  api(project(":zeebe-micrometer"))
  api(project(":zeebe-snapshots"))
  api(libs.org.agrona.agrona)
  api(libs.org.rocksdb.rocksdbjni)
  api(libs.com.github.jnr.jnr.ffi)
  api(libs.io.micrometer.micrometer.commons)
  api(libs.io.micrometer.micrometer.core)
  api(libs.com.github.ben.manes.caffeine.caffeine)
  implementation(libs.org.slf4j.slf4j.api)
  testImplementation(libs.junit.junit)
  testRuntimeOnly(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(project(":zeebe-msgpack-value"))
  testImplementation(libs.org.awaitility.awaitility)
}

description = "Zeebe DB"

// ZeebeRocksDbPreviousMinorIT needs the previous minor's classpath. Only
// src/previous-minor/check.sh runs it, also in CI.
tasks.named<Test>("it") { exclude("**/ZeebeRocksDbPreviousMinorIT.class") }
