plugins {
  id("buildlogic.server-conventions")
  id("buildlogic.test-jar-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

dependencies {
  implementation(project(":zeebe-log-format"))
  implementation(libs.org.jspecify.jspecify)
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  implementation(project(":zeebe-scheduler"))
  api(libs.org.agrona.agrona)
  implementation(libs.org.slf4j.slf4j.api)
  implementation(project(":zeebe-protocol"))
  implementation(project(":zeebe-protocol-impl"))
  api(libs.com.netflix.concurrency.limits.concurrency.limits.core)
  api(libs.io.micrometer.micrometer.core)
  api(libs.io.micrometer.micrometer.commons)
  implementation(project(":zeebe-msgpack-value"))
  api(libs.com.google.guava.guava)
  api(libs.com.fasterxml.jackson.core.jackson.core)
  api(libs.com.fasterxml.jackson.core.jackson.databind)
  api(libs.com.fasterxml.jackson.datatype.jackson.datatype.jsr310)
  api(libs.com.fasterxml.jackson.core.jackson.annotations)
  testImplementation(libs.junit.junit)
  testRuntimeOnly(libs.org.junit.vintage.junit.vintage.engine)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.org.awaitility.awaitility)
  testImplementation(libs.net.jqwik.jqwik.api)
  compileOnly(libs.net.jcip.jcip.annotations)
}

description = "Zeebe Logstreams"
