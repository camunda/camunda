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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.HealthStatus;
import io.camunda.optimize.service.db.es.OptimizeElasticsearchClient;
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
import io.camunda.optimize.upgrade.exception.UpgradeRuntimeException;
import io.camunda.optimize.upgrade.plan.UpgradePlan;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies that {@link Upgrade810to811PlanFactory} creates the agent run and agent definition
 * indices on an 8.10 cluster, so upgraded and fresh-install schemas stay in parity.
 */
public class Upgrade810to811PlanFactoryIT extends AbstractUpgradeIT {

  private static final String FROM_PATCH = "8.10.0";

  @BeforeEach
  public void skipManagementIdentityMigration() {
    // these tests are about the schema; the migration itself is tested with a real Management
    // Identity in the backend ITs
    configurationService.getMiMigrationConfiguration().setSkip(true);
  }

  @Test
  public void shouldStopTheUpgradeUntilTheManagementIdentityMigrationIsConfigured() {
    // given an 8.10 cluster and no settings for the migration
    setMetadataVersion(FROM_PATCH);
    configurationService.getMiMigrationConfiguration().setSkip(false);

    // when / then
    assertThatThrownBy(this::performUpgrade)
        .isInstanceOf(UpgradeRuntimeException.class)
        .rootCause()
        .hasMessageContaining("CAMUNDA_OPTIMIZE_MI_MIGRATION_BASE_URL");

    // and the next run, once configured, completes the upgrade
    configurationService.getMiMigrationConfiguration().setSkip(true);
    performUpgrade();
    assertThat(getIndicesForMapping(roleIndex())).isNotEmpty();
  }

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

  @Test
  public void shouldMigrateAgainOnlyAfterTheSnapshotTakenBeforeTheUpgradeIsRestored()
      throws IOException {
    // the only supported rollback (A6) is restoring the snapshot taken before the upgrade
    assumeTrue(isElasticSearchUpgrade(), "the snapshot restore is only scripted for Elasticsearch");
    final String repository = "mi-rollback-" + UUID.randomUUID();
    databaseIntegrationTestExtension.createRepoSnapshot(repository);
    try {
      // given an 8.10 cluster with a snapshot taken before the upgrade
      setMetadataVersion(FROM_PATCH);
      databaseIntegrationTestExtension.createSnapshot(
          repository, "before-8.11", new String[] {optimizeIndices()});
      performUpgrade();
      assertThat(getMetadataVersion()).isNotEqualTo(FROM_PATCH);

      // when the old release runs against the upgraded indices, the next upgrade does nothing,
      // so the migration step doesn't run again (it would fail here without settings)
      configurationService.getMiMigrationConfiguration().setSkip(false);
      performUpgrade();

      // when the snapshot is restored
      restore(repository, "before-8.11");

      // then the metadata and the step log are back to 8.10 and the migration step runs again
      assertThat(getMetadataVersion()).isEqualTo(FROM_PATCH);
      assertThat(getIndicesForMapping(roleIndex())).isEmpty();
      assertThatThrownBy(this::performUpgrade)
          .isInstanceOf(UpgradeRuntimeException.class)
          .rootCause()
          .hasMessageContaining("CAMUNDA_OPTIMIZE_MI_MIGRATION_BASE_URL");
    } finally {
      databaseIntegrationTestExtension.cleanSnapshots(repository);
    }
  }

  private String optimizeIndices() {
    return getIndexNameService().getIndexPrefix() + "-*";
  }

  private void restore(final String repository, final String snapshot) throws IOException {
    final ElasticsearchClient client =
        ((OptimizeElasticsearchClient) getPrefixAwareClient()).getEsClient();
    final List<String> current =
        List.copyOf(client.indices().get(g -> g.index(optimizeIndices())).indices().keySet());
    client.indices().delete(d -> d.index(current));
    client
        .snapshot()
        .restore(r -> r.repository(repository).snapshot(snapshot).waitForCompletion(true));
    client.cluster().health(h -> h.index(optimizeIndices()).waitForStatus(HealthStatus.Yellow));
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
