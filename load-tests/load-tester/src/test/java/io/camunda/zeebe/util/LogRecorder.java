/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

/** Records the warnings and errors that a class logs, until closed. */
public final class LogRecorder implements AutoCloseable {

  private final List<LogEvent> events = new CopyOnWriteArrayList<>();
  private final Logger logger;
  private final AbstractAppender appender;

  private LogRecorder(final Class<?> loggingClass) {
    logger = (Logger) LogManager.getLogger(loggingClass);
    appender =
        new AbstractAppender("recorder", null, null, true, Property.EMPTY_ARRAY) {
          @Override
          public void append(final LogEvent event) {
            if (event.getLevel().isMoreSpecificThan(Level.WARN)) {
              events.add(event.toImmutable());
            }
          }
        };
    appender.start();
    logger.addAppender(appender);
  }

  public static LogRecorder of(final Class<?> loggingClass) {
    return new LogRecorder(loggingClass);
  }

  public List<LogEvent> events() {
    return List.copyOf(events);
  }

  @Override
  public void close() {
    logger.removeAppender(appender);
    appender.stop();
  }
}
