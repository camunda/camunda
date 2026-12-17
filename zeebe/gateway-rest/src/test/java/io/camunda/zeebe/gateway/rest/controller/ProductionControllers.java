/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import java.io.IOException;
import java.util.stream.Stream;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.type.classreading.MetadataReader;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.objenesis.SpringObjenesis;
import org.springframework.util.ClassUtils;

public final class ProductionControllers {
  private ProductionControllers() {}

  static Stream<Class<?>> types() {
    final var controllerFilter = new AnnotationTypeFilter(CamundaRestController.class);
    final var scanner =
        new ClassPathScanningCandidateComponentProvider(false) {
          // The default scanner evaluates @Conditional and would skip controllers without a
          // configured environment.
          @Override
          protected boolean isCandidateComponent(final MetadataReader reader) throws IOException {
            return controllerFilter.match(reader, getMetadataReaderFactory());
          }
        };
    final var source = CamundaRestController.class.getProtectionDomain().getCodeSource();
    return scanner.findCandidateComponents("io.camunda.zeebe.gateway.rest").stream()
        .<Class<?>>map(
            candidate ->
                ClassUtils.resolveClassName(
                    candidate.getBeanClassName(), ProductionControllers.class.getClassLoader()))
        .filter(type -> source.equals(type.getProtectionDomain().getCodeSource()));
  }

  /**
   * Only for handler lookup: the controllers have no service dependencies and must not be invoked.
   */
  public static void registerForLookup(final GenericApplicationContext context) {
    final var instances = new SpringObjenesis();
    types()
        .forEach(
            type ->
                context
                    .getBeanFactory()
                    .registerSingleton(type.getName(), instances.newInstance(type)));
  }
}
