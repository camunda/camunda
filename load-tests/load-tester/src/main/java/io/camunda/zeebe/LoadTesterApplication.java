/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe;

import io.camunda.zeebe.config.EffectiveConfigListener;
import io.camunda.zeebe.config.LoadTesterProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(LoadTesterProperties.class)
public class LoadTesterApplication {

  public static void main(final String[] args) {
    application().run(args);
  }

  /**
   * The application with the listener that logs the effective configuration. The listener has to be
   * added here, as it reacts to an event that is published before any bean exists, so it cannot be
   * a bean itself.
   */
  static SpringApplication application() {
    final var application = new SpringApplication(LoadTesterApplication.class);
    application.addListeners(new EffectiveConfigListener());
    return application;
  }
}
