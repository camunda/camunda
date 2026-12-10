/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.transport.backupapi;

import io.camunda.zeebe.scheduler.future.ActorFuture;

/**
 * Orders a request behind the post-commit tasks of every processing result whose response was
 * already sent. The stream processor sends a result's responses and runs its post-commit tasks in
 * the same job, so a request arriving after a response can otherwise overtake that result's tasks.
 */
@FunctionalInterface
public interface PostCommitTaskBarrier {

  /**
   * @return a future completed once the post-commit tasks of every result whose response was sent
   *     before this call have run; completed exceptionally if the stream processor cannot run any
   *     more tasks
   */
  ActorFuture<?> awaitPostCommitTasks();
}
