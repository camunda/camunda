plugins {
  id("buildlogic.sbe-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

sbe {
  schemaFiles.from(layout.projectDirectory.file("src/main/resources/journal-schema.xml"))
  // SBE also emits a package-info.java for this package, which already has a hand-written one.
  generatedFilesToDelete.add("io/camunda/zeebe/journal/file/package-info.java")
}

dependencies {
  implementation(libs.org.jspecify.jspecify)
  compileOnly(libs.com.google.errorprone.error.prone.annotations)
  api(libs.org.agrona.agrona)
  implementation(libs.org.slf4j.slf4j.api)
  api(libs.com.google.guava.guava)
  api(libs.io.micrometer.micrometer.commons)
  api(libs.io.micrometer.micrometer.core)
  implementation(project(":zeebe-protocol"))
  implementation(project(":zeebe-util"))
  implementation(project(":zeebe-micrometer"))
  api(libs.com.github.jnr.jnr.ffi)
  api(libs.com.github.jnr.jnr.constants)
  testImplementation(libs.com.github.jnr.jnr.posix)
  testImplementation(libs.org.mockito.mockito.core)
  testImplementation(project(":zeebe-test-util"))
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
}

description = "Zeebe Journal"
