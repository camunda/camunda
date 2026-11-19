/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ExpandWildcard;
import co.elastic.clients.elasticsearch.cat.indices.IndicesRecord;
import co.elastic.clients.elasticsearch.indices.DataStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Reads what {@code prepare} needs from Elasticsearch. Every call is a read, except the refresh
 * that makes a document count exact.
 */
@NullMarked
final class Es9Scanner {

  /** {@code index.version.created} of the first 8.x release, {@code 8.0.0}. */
  private static final int FIRST_ES8_INDEX_VERSION = 8_000_000;

  private static final int DEFAULT_MAX_SHARDS_PER_NODE = 1000;

  /** Node role letters of {@code _cat/nodes} that hold data, the frozen tier ({@code f}) apart. */
  private static final String NON_FROZEN_DATA_ROLES = "dhswc";

  private final ElasticsearchClient client;

  Es9Scanner(final ElasticsearchClient client) {
    this.client = client;
  }

  /** The version number of the server, for example {@code 8.19.23}. */
  String serverVersion() throws IOException {
    return client.info().version().number();
  }

  /** Every index created before ES 8, closed, hidden and system ones included. */
  List<IndexInfo> pre8Indices() throws IOException {
    final var status =
        client
            .cat()
            .indices(r -> r.index("*").expandWildcards(ExpandWildcard.All))
            .indices()
            .stream()
            .collect(Collectors.toMap(IndicesRecord::index, r -> "close".equals(r.status())));
    final var indices = new ArrayList<IndexInfo>();
    final var response =
        client.indices().get(g -> g.index("*").expandWildcards(ExpandWildcard.All)).indices();
    for (final var entry : response.entrySet()) {
      final var name = entry.getKey();
      final var settings = entry.getValue().settings();
      final var index = settings == null ? null : settings.index();
      if (index == null) {
        throw missingSetting(name, "index");
      }
      final var versioning = index.version();
      if (versioning == null) {
        throw missingSetting(name, "index.version.created");
      }
      if (intSetting(name, "index.version.created", versioning.created())
          >= FIRST_ES8_INDEX_VERSION) {
        continue;
      }
      final var closed = status.getOrDefault(name, false);
      indices.add(
          new IndexInfo(
              name,
              closed,
              closed ? -1 : exactDocCount(name),
              !entry.getValue().aliases().isEmpty(),
              intSetting(name, "index.number_of_shards", index.numberOfShards()),
              intSetting(name, "index.number_of_replicas", index.numberOfReplicas())));
    }
    return indices;
  }

  /**
   * An index whose settings cannot be read must not be skipped silently: it could be a pre-8 index
   * that would then escape every blocker. The Job crashes and Kubernetes retries it.
   */
  private static int intSetting(
      final String index, final String setting, final @Nullable String value) {
    if (value == null) {
      throw missingSetting(index, setting);
    }
    return Integer.parseInt(value);
  }

  private static IllegalStateException missingSetting(final String index, final String setting) {
    return new IllegalStateException(
        "Elasticsearch returned no " + setting + " for index " + index);
  }

  /** A closed index cannot be counted; it is a blocker anyway, so its count does not matter. */
  private long exactDocCount(final String index) throws IOException {
    client.indices().refresh(r -> r.index(index));
    return client.count(c -> c.index(index)).count();
  }

  /** Streams with at least one backing index in {@code pre8Names}, by stream name. */
  Set<String> streamsWithPre8Backing(final Set<String> pre8Names) throws IOException {
    return client
        .indices()
        .getDataStream(g -> g.name("*").expandWildcards(ExpandWildcard.All))
        .dataStreams()
        .stream()
        .filter(s -> s.indices().stream().anyMatch(i -> pre8Names.contains(i.indexName())))
        .map(DataStream::name)
        .collect(Collectors.toSet());
  }

  /** Shards that count against the limit now, and the limit of the whole cluster. */
  ShardBudget shardBudget() throws IOException {
    final var health = client.cluster().health();
    final var current =
        health.activeShards() + health.initializingShards() + health.unassignedShards();

    final var settings =
        client.cluster().getSettings(s -> s.includeDefaults(true).flatSettings(true));
    final int perNode =
        Stream.of(settings.transient_(), settings.persistent(), settings.defaults())
            .map(m -> m.get("cluster.max_shards_per_node"))
            .filter(Objects::nonNull)
            .map(v -> Integer.parseInt(v.to(String.class)))
            .findFirst()
            .orElse(DEFAULT_MAX_SHARDS_PER_NODE);

    final long dataNodes =
        client.cat().nodes(n -> n.h("node.role")).nodes().stream()
            .filter(n -> hasNonFrozenDataRole(n.nodeRole()))
            .count();
    return new ShardBudget(current, perNode * (int) dataNodes);
  }

  private static boolean hasNonFrozenDataRole(final @Nullable String roles) {
    return roles != null && roles.chars().anyMatch(c -> NON_FROZEN_DATA_ROLES.indexOf(c) >= 0);
  }

  record ShardBudget(int currentShards, int limit) {}
}
