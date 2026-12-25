/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.result;

import static io.camunda.webapps.schema.descriptors.template.VariableHistoryTemplate.FULL_VALUE;

import io.camunda.search.clients.source.SearchSourceConfig;
import io.camunda.search.clients.source.SearchSourceFilter;
import io.camunda.search.result.VariableHistoryItemQueryResultConfig;
import java.util.List;

public final class VariableHistoryItemResultConfigTransformer
    implements ResultConfigTransformer<VariableHistoryItemQueryResultConfig> {

  @Override
  public SearchSourceConfig apply(final VariableHistoryItemQueryResultConfig value) {
    final var builder = new SearchSourceFilter.Builder();

    if (!value.includeFullValue()) {
      builder.excludes(List.of(FULL_VALUE));
    }

    return new SearchSourceConfig(builder.build());
  }
}
