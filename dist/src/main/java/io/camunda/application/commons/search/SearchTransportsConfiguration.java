/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import io.camunda.application.commons.secrets.RefreshableClients;
import io.camunda.configuration.conditions.ConditionalOnSecondaryStorageType;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.zeebe.broker.partitioning.PhysicalTenantActorSchedulers;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnSecondaryStorageType({
  SecondaryStorageType.elasticsearch,
  SecondaryStorageType.opensearch
})
public class SearchTransportsConfiguration {

  @Bean
  public SearchTransports searchTransports(
      final PhysicalTenantResolver physicalTenantResolver,
      final RefreshableClients clients,
      final ObjectProvider<PhysicalTenantActorSchedulers> actorSchedulers) {
    final var schedulers = Optional.ofNullable(actorSchedulers.getIfAvailable());
    return SearchTransports.of(
        physicalTenantResolver.getAll(),
        clients,
        tenantId -> schedulers.flatMap(s -> s.threadGroupOf(tenantId)));
  }
}
