/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.upgrade.plan.factories;

import static io.camunda.optimize.service.db.DatabaseConstants.AGENT_DEFINITION_INDEX_NAME;
import static io.camunda.optimize.service.db.DatabaseConstants.AGENT_INSTANCE_INDEX_NAME;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.service.db.es.schema.index.AgentDefinitionIndexES;
import io.camunda.optimize.service.db.es.schema.index.AgentRunIndexES;
import io.camunda.optimize.service.db.es.schema.index.AuthorizationIndexES;
import io.camunda.optimize.service.db.es.schema.index.GroupIndexES;
import io.camunda.optimize.service.db.es.schema.index.MappingRuleIndexES;
import io.camunda.optimize.service.db.es.schema.index.RoleIndexES;
import io.camunda.optimize.service.db.es.schema.index.TenantIndexES;
import io.camunda.optimize.service.db.os.schema.index.AgentDefinitionIndexOS;
import io.camunda.optimize.service.db.os.schema.index.AgentRunIndexOS;
import io.camunda.optimize.service.db.os.schema.index.AuthorizationIndexOS;
import io.camunda.optimize.service.db.os.schema.index.GroupIndexOS;
import io.camunda.optimize.service.db.os.schema.index.MappingRuleIndexOS;
import io.camunda.optimize.service.db.os.schema.index.RoleIndexOS;
import io.camunda.optimize.service.db.os.schema.index.TenantIndexOS;
import io.camunda.optimize.service.db.schema.DefaultIndexMappingCreator;
import io.camunda.optimize.service.db.schema.IndexMappingCreator;
import io.camunda.optimize.upgrade.AbstractUpgradeIT;
import io.camunda.optimize.upgrade.plan.UpgradePlan;
import java.io.IOException;
import org.junit.jupiter.api.Test;

/**
 * Verifies that {@link Upgrade810to811PlanFactory} creates the agent run and agent definition
 * indices on an 8.10 cluster, so upgraded and fresh-install schemas stay in parity.
 */
public class Upgrade810to811PlanFactoryIT extends AbstractUpgradeIT {

  private static final String FROM_PATCH = "8.10.0";

  @Test
  public void shouldCreateAgentIndicesOnUpgrade() {
    // given an 8.10 cluster without the agent indices
    setMetadataVersion(FROM_PATCH);
    assertThat(getIndicesForMapping(agentRunIndex())).isEmpty();
    assertThat(getIndicesForMapping(agentDefinitionIndex())).isEmpty();

    // when
    performUpgrade();

    // then
    assertThat(getIndicesForMapping(agentRunIndex())).isNotEmpty();
    assertThat(getIndicesForMapping(agentDefinitionIndex())).isNotEmpty();
  }

  @Test
  public void shouldCreateAgentIndicesWithTheirShardCountsOnUpgrade() throws IOException {
    // given
    setMetadataVersion(FROM_PATCH);

    // when
    performUpgrade();

    // then the agent run index gets its own default and the definition index keeps one shard
    assertThat(databaseIntegrationTestExtension.getNumberOfShards(AGENT_INSTANCE_INDEX_NAME))
        .isEqualTo(3);
    assertThat(databaseIntegrationTestExtension.getNumberOfShards(AGENT_DEFINITION_INDEX_NAME))
        .isEqualTo(1);
  }

  @Test
  public void shouldCreateAccessStoreIndicesOnUpgrade() {
    // given an 8.10 cluster without the access store indices
    setMetadataVersion(FROM_PATCH);
    assertThat(getIndicesForMapping(roleIndex())).isEmpty();
    assertThat(getIndicesForMapping(groupIndex())).isEmpty();
    assertThat(getIndicesForMapping(mappingRuleIndex())).isEmpty();
    assertThat(getIndicesForMapping(authorizationIndex())).isEmpty();

    // when
    performUpgrade();

    // then
    assertThat(getIndicesForMapping(roleIndex())).isNotEmpty();
    assertThat(getIndicesForMapping(groupIndex())).isNotEmpty();
    assertThat(getIndicesForMapping(mappingRuleIndex())).isNotEmpty();
    assertThat(getIndicesForMapping(authorizationIndex())).isNotEmpty();
  }

  @Test
  public void shouldReplaceTheLegacyTenantIndexOnUpgrade() {
    // given an 8.10 cluster with the C7 tenant index
    setMetadataVersion(FROM_PATCH);
    createOptimizeIndexWithTypeAndVersion((DefaultIndexMappingCreator) tenantIndex(), 3);
    assertThat(getIndicesForMapping(tenantIndex())).allMatch(name -> name.contains("_v3"));

    // when
    performUpgrade();

    // then only the tenant index of the access store is left
    assertThat(getIndicesForMapping(tenantIndex()))
        .isNotEmpty()
        .allMatch(name -> name.contains("_v4"));
  }

  private void performUpgrade() {
    final UpgradePlan plan =
        new Upgrade810to811PlanFactory().createUpgradePlan(upgradeDependencies);
    upgradeProcedure.performUpgrade(plan);
  }

  private IndexMappingCreator agentRunIndex() {
    return isElasticSearchUpgrade() ? new AgentRunIndexES() : new AgentRunIndexOS();
  }

  private IndexMappingCreator agentDefinitionIndex() {
    return isElasticSearchUpgrade() ? new AgentDefinitionIndexES() : new AgentDefinitionIndexOS();
  }

  private IndexMappingCreator roleIndex() {
    return isElasticSearchUpgrade() ? new RoleIndexES() : new RoleIndexOS();
  }

  private IndexMappingCreator groupIndex() {
    return isElasticSearchUpgrade() ? new GroupIndexES() : new GroupIndexOS();
  }

  private IndexMappingCreator tenantIndex() {
    return isElasticSearchUpgrade() ? new TenantIndexES() : new TenantIndexOS();
  }

  private IndexMappingCreator mappingRuleIndex() {
    return isElasticSearchUpgrade() ? new MappingRuleIndexES() : new MappingRuleIndexOS();
  }

  private IndexMappingCreator authorizationIndex() {
    return isElasticSearchUpgrade() ? new AuthorizationIndexES() : new AuthorizationIndexOS();
  }
}
