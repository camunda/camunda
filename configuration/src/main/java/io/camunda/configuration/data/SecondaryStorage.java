/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.data;

import static io.camunda.configuration.UnifiedConfigurationHelper.BackwardsCompatibilityMode.SUPPORTED_ONLY_IF_VALUES_MATCH;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.data.secondarystorage.Elasticsearch;
import io.camunda.configuration.data.secondarystorage.Opensearch;
import io.camunda.configuration.data.secondarystorage.Rdbms;
import io.camunda.configuration.data.secondarystorage.Retention;
import io.camunda.configuration.data.secondarystorage.documentbased.DocumentBasedSecondaryStorageDatabase;
import java.util.Optional;
import java.util.Set;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

public class SecondaryStorage {

  private static final String PREFIX = "camunda.data.secondary-storage";
  private static final Set<String> LEGACY_TYPE_PROPERTIES =
      Set.of(
          "camunda.database.type",
          "camunda.operate.database",
          "camunda.tasklist.database",
          "zeebe.broker.exporters.camundaexporter.args.connect.type");

  /**
   * When enabled, the default exporter camundaexporter is automatically configured using the
   * secondary-storage properties. Manual configuration of camundaexporter is not necessary. If
   * disabled, camundaexporter will not be configured automatically, but can still be enabled
   * through manual configuration if required. Manual configuration of camundaexporter is generally
   * not recommended, and can result in unexpected behavior if not configured correctly.
   */
  private boolean autoconfigureCamundaExporter = true;

  /** Configuration for retention behavior */
  @NestedConfigurationProperty private Retention retention = new Retention();

  /** Determines the type of the secondary storage database. */
  private SecondaryStorageType type = SecondaryStorageType.elasticsearch;

  /** Stores the Elasticsearch configuration, when type is set to 'elasticsearch'. */
  @NestedConfigurationProperty private Elasticsearch elasticsearch = new Elasticsearch();

  /** Stores the Opensearch configuration, when type is set to 'opensearch'. */
  @NestedConfigurationProperty private Opensearch opensearch = new Opensearch();

  /** Stores the RDBMS configuration, when type is set to 'rdbms'. */
  @NestedConfigurationProperty private Rdbms rdbms = new Rdbms();

  private volatile SecondaryStorageType resolvedType;

  public boolean getAutoconfigureCamundaExporter() {
    return autoconfigureCamundaExporter;
  }

  public void setAutoconfigureCamundaExporter(final boolean autoconfigureCamundaExporter) {
    this.autoconfigureCamundaExporter = autoconfigureCamundaExporter;
  }

  public Retention getRetention() {
    return retention;
  }

  public void setRetention(final Retention retention) {
    this.retention = retention;
  }

  public SecondaryStorageType getType() {
    if (resolvedType == null) {
      synchronized (this) {
        if (resolvedType == null) {
          resolvedType =
              UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
                  PREFIX + ".type",
                  type,
                  SecondaryStorageType.class,
                  SUPPORTED_ONLY_IF_VALUES_MATCH,
                  LEGACY_TYPE_PROPERTIES);
        }
      }
    }
    return resolvedType;
  }

  public void setType(final SecondaryStorageType type) {
    this.type = type;
    this.resolvedType = null;
  }

  public Elasticsearch getElasticsearch() {
    return elasticsearch;
  }

  public void setElasticsearch(final Elasticsearch elasticsearch) {
    this.elasticsearch = elasticsearch;
  }

  public Opensearch getOpensearch() {
    return opensearch;
  }

  public void setOpensearch(final Opensearch opensearch) {
    this.opensearch = opensearch;
  }

  public Optional<DocumentBasedSecondaryStorageDatabase> elasticsearchOrOpensearch() {
    return switch (getType()) {
      case elasticsearch -> Optional.of(elasticsearch);
      case opensearch -> Optional.of(opensearch);
      default -> Optional.empty();
    };
  }

  public Rdbms getRdbms() {
    return rdbms;
  }

  public void setRdbms(final Rdbms rdbms) {
    this.rdbms = rdbms;
  }

  @JsonIgnore
  public DocumentBasedSecondaryStorageDatabase getDocumentBasedDatabase() {
    switch (getType()) {
      case elasticsearch -> {
        return getElasticsearch();
      }
      case opensearch -> {
        return getOpensearch();
      }
      default -> {
        return null;
      }
    }
  }

  public enum SecondaryStorageType {
    elasticsearch,
    opensearch,
    rdbms,
    none;

    public boolean isElasticSearch() {
      return this == elasticsearch;
    }

    public boolean isOpenSearch() {
      return this == opensearch;
    }

    public boolean isRdbms() {
      return this == rdbms;
    }

    public boolean isDocumentBased() {
      return isElasticSearch() || isOpenSearch();
    }
  }
}
