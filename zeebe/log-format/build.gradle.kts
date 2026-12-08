plugins {
  id("buildlogic.sbe-conventions")
  id("buildlogic.allowed-dependencies-conventions")
  id("buildlogic.parallel-test-classes-conventions")
  id("buildlogic.mutation-testing-conventions")
}

sbe {
  schemaFiles.from(
    layout.projectDirectory.file("src/main/resources/journal-schema.xml"),
    layout.projectDirectory.file("src/main/resources/raft-entry-schema.xml"),
  )
  additionalInputFiles.from(
    layout.settingsDirectory.file("zeebe/protocol/src/main/resources/common-types.xml")
  )
  // The generated codecs live in packages shared with hand-written classes in zeebe-journal
  // (which has its own package-info) and zeebe-atomix-cluster. Drop the generated package-info
  // files to avoid split-package collisions.
  generatedFilesToDelete.add("io/camunda/zeebe/journal/file/package-info.java")
  generatedFilesToDelete.add("io/atomix/raft/storage/serializer/package-info.java")
}

mutationTesting { defaultTargetClasses = setOf("io.camunda.zeebe.log.format.*") }

allowedDependencies { allowed = setOf("org.agrona:agrona", "org.jspecify:jspecify") }

dependencies {
  api(libs.org.agrona.agrona)
  api(libs.org.jspecify.jspecify)
  testImplementation(libs.net.jqwik.jqwik)
  testImplementation(libs.net.jqwik.jqwik.api)
}

description = "Zeebe Log Format"
