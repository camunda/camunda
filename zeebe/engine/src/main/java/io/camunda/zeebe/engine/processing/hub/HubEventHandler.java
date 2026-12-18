/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import io.camunda.fanout.client.FeedEvent;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;

/**
 * Handles the Hub events of one type: turns each event into engine commands and finds out how the
 * engine ended it. How it does that, and which state it reads, is up to the handler. The {@link
 * HubFeedReader} takes the events from the feed and answers them with the reports of the handler.
 *
 * <p>After a restart or a leader change, the feed continues after the last Hub event that the
 * engine finished in the {@link io.camunda.zeebe.engine.state.immutable.HubEventState}. An event
 * that must not be handled again then has to be finished there, under its own {@code HubEventType};
 * any other event is handled again.
 *
 * @param <E> the type of the events
 */
@NullMarked
public interface HubEventHandler<E extends FeedEvent<?>> {

  /**
   * Starts handling an event that the feed delivered. The event stays delivered until its task
   * answers it.
   */
  Task start(E event);

  /** Handles one event, one step at a time. Used from one thread at a time. */
  interface Task {

    /**
     * Runs one step.
     *
     * @param resultBuilder where to write the commands of the step; it is empty
     * @return the report that answers the event, once the engine ended it; empty while the task is
     *     not done, and its next step runs in the next cycle
     */
    Optional<ApplyReportV1> step(TaskResultBuilder resultBuilder);
  }
}
