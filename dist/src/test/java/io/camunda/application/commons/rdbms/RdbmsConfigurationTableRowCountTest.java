/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.rdbms;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.db.rdbms.read.service.PhysicalTenantsRdbmsTableRowCountMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Checks which beans {@link RdbmsConfiguration} registers. Every bean is made lazy, so the
 * configuration's dependencies (data sources, mappers) are never needed and only the bean
 * definitions that survive their conditions are inspected.
 */
final class RdbmsConfigurationTableRowCountTest {

  private static final String ENABLED_PROPERTY =
      "camunda.data.secondary-storage.rdbms.metrics.table-row-count-enabled=";

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withUserConfiguration(RdbmsConfiguration.class)
          .withPropertyValues("camunda.data.secondary-storage.type=rdbms")
          .withInitializer(
              context ->
                  context.addBeanFactoryPostProcessor(
                      RdbmsConfigurationTableRowCountTest::makeAllBeansLazy));

  private static void makeAllBeansLazy(final ConfigurableListableBeanFactory beanFactory) {
    for (final var name : beanFactory.getBeanDefinitionNames()) {
      beanFactory.getBeanDefinition(name).setLazyInit(true);
    }
  }

  @Test
  void shouldNotRegisterTableRowCountMetricsByDefault() {
    // when
    contextRunner.run(
        context -> {
          // then
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(PhysicalTenantsRdbmsTableRowCountMetrics.class);
        });
  }

  @Test
  void shouldNotRegisterTableRowCountMetricsWhenDisabled() {
    // when
    contextRunner
        .withPropertyValues(ENABLED_PROPERTY + "false")
        .run(
            context -> {
              // then
              assertThat(context).hasNotFailed();
              assertThat(context).doesNotHaveBean(PhysicalTenantsRdbmsTableRowCountMetrics.class);
            });
  }

  @Test
  void shouldRegisterTableRowCountMetricsWhenEnabled() {
    // when
    contextRunner
        .withPropertyValues(ENABLED_PROPERTY + "true")
        .run(
            context -> {
              // then
              assertThat(context).hasNotFailed();
              assertThat(context).hasSingleBean(PhysicalTenantsRdbmsTableRowCountMetrics.class);
            });
  }
}
