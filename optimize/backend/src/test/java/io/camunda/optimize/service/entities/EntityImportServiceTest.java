/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.entities;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.optimize.service.exceptions.OptimizeImportFileInvalidException;
import io.camunda.optimize.service.util.configuration.ConfigurationServiceBuilder;
import org.junit.jupiter.api.Test;

class EntityImportServiceTest {

  private final EntityImportService underTest =
      new EntityImportService(
          null, null, null, null, ConfigurationServiceBuilder.createDefaultConfiguration());

  @Test
  void shouldNotExposeParserDetailsWhenImportBodyIsNotAnExportList() {
    // given
    final String bodyThatIsNotAList = "{}";

    // when / then
    assertThatThrownBy(() -> underTest.readExportDtoOrFailIfInvalid(bodyThatIsNotAList))
        .isInstanceOf(OptimizeImportFileInvalidException.class)
        .hasMessage(
            "Could not import entities because the provided file is not a valid list of OptimizeEntityExportDtos.");
  }
}
