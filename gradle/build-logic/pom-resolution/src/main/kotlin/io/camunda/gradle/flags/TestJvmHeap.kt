/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gradle.flags

import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory

/** The Gradle property that overrides the maximum heap of every test JVM. */
const val TEST_JVM_MAX_HEAP_PROPERTY = "test.jvm.maxheap"

/** The maximum heap of a test JVM when its module does not ask for more. */
const val TEST_JVM_MAX_HEAP_DEFAULT = "2g"

/**
 * The maximum heap of a module's test JVMs, registered as the `testJvmHeap` extension by
 * `buildlogic.java-conventions`.
 *
 * Gradle exposes the heap only as `maxHeapSize` on each task, so without this every module would
 * hard-code its own. Set it here instead, once per module:
 * ```kotlin
 * testJvmHeap.set("4g")
 * ```
 *
 * It stays a [Property] so the convention resolves it once, when the test tasks are configured.
 * `-Ptest.jvm.maxheap` overrides it for the whole build, and [TEST_JVM_MAX_HEAP_DEFAULT] applies
 * when neither does.
 */
abstract class TestJvmHeap {
  abstract val maxHeapSize: Property<String>

  /**
   * Sets the heap for this module's test JVMs. `-Ptest.jvm.maxheap` still overrides it, so a local
   * or CI run can change the heap of every module at once.
   */
  fun set(size: String) {
    maxHeapSize.set(size)
  }
}

/**
 * The maximum heap of a test JVM: [TEST_JVM_MAX_HEAP_PROPERTY] when it is set, otherwise
 * [moduleDefault] when the module set one, otherwise [TEST_JVM_MAX_HEAP_DEFAULT].
 *
 * Gradle accepts the size only as a `String` and forwards it to the JVM unparsed, so an invalid
 * value is rejected here instead of failing later as "Invalid maximum heap size" in a fork.
 */
fun ProviderFactory.testJvmMaxHeap(moduleDefault: Provider<String>): Provider<String> =
  gradleProperty(TEST_JVM_MAX_HEAP_PROPERTY)
    .orElse(moduleDefault)
    .orElse(TEST_JVM_MAX_HEAP_DEFAULT)
    .map { value ->
      val size = value.trim()
      require(HEAP_SIZE.matches(size)) {
        "Invalid heap size '$value' (expected a number with an optional k, m, g, or t suffix, e.g. '2g')"
      }
      size.lowercase()
    }

private val HEAP_SIZE = Regex("""\d+[kmgt]?""", RegexOption.IGNORE_CASE)
