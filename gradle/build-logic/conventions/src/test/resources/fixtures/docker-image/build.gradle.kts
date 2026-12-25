import buildlogic.registerBuildDockerImage

// TestKit injects the build-logic classpath only into scripts that resolve plugins (the plugins
// block is what makes its types importable), so a buildlogic plugin is applied to the root and
// the image producer is configured from here instead of camunda-zeebe/build.gradle.kts. The real
// :camunda-zeebe produces the distball and the image; the fixture shrinks both to the image task
// fed by a checked-in tar, so the wiring under test is the real one.
plugins { id("buildlogic.dependency-report-conventions") }

project(":camunda-zeebe") {
  registerBuildDockerImage(providers.provider { layout.projectDirectory.file("distball.tar") })
}
