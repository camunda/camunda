/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.command;

import org.jspecify.annotations.NullMarked;

/** What a {@link Mode} reports to {@code Es9MigratorApp}, which alone maps it to an exit code. */
@NullMarked
public sealed interface ModeResult {

  /** Everything the mode was asked to do is finished. */
  record Done() implements ModeResult {}

  /**
   * Another pod of the same Job, or nobody, holds the state document: this pod stops before its
   * next destructive step, and Kubernetes retries it; the retried pod resumes from the state this
   * pod left.
   */
  record Superseded(String reason) implements ModeResult {}

  /** A human is needed and the state is clean: the Job cleaned up, the apps can start again. */
  record NeedsHumanClean(String reason) implements ModeResult {}

  /** A human is needed and the state is not clean: retrying will not help. */
  record NeedsHumanUnclean(String reason) implements ModeResult {}
}
