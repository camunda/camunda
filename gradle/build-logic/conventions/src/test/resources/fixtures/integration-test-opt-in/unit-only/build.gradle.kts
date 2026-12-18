plugins { id("buildlogic.java-conventions") }

// Mirror-first repositories so test dependencies resolve from the local Gradle cache offline.
repositories {
  maven("https://maven-central.storage-download.googleapis.com/maven2")
  mavenCentral()
}
