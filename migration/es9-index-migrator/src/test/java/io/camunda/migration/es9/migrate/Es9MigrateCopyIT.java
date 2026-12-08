/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch._types.ExpandWildcard;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.json.JsonpUtils;
import io.camunda.migration.es9.Es7MigratedClusterIT;
import io.camunda.migration.es9.classify.PreflightChecks;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.Retrier;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the copy of {@code migrate} against Elasticsearch 8.19 with ES 7-created indices. */
final class Es9MigrateCopyIT extends Es7MigratedClusterIT {

  private static final String DATED = "zeebe-record-job_8.2.0_2023-01-01";
  private static final String ALIAS = "es9-copy-test-alias";
  private static final String POLICY = "es9-copy-test-policy";
  private static final int FIRST_ES8_VERSION = 8_000_000;

  @BeforeAll
  static void createPre8IndicesOnEs7ThenStartEs8(@TempDir final Path repository) throws Exception {
    start(new Fixtures(Map.of(DATED, "{\"a\":1}"), List.of(), DATED), repository);
  }

  @AfterEach
  void removeEverythingTheTestAdded() throws Exception {
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    http("DELETE", url + "/" + DATED + "?ignore_unavailable=true", null);
    http(
        "DELETE",
        url + "/" + PreflightChecks.TMP_PREFIX + DATED + "?ignore_unavailable=true",
        null);
    http("DELETE", url + "/_ilm/policy/" + POLICY, null, 404);
  }

  @Test
  void shouldRewriteTheIndexAsAnEs8IndexThatKeepsAliasesBlocksIlmAndAge() throws Exception {
    // given
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    restore(DATED);
    http(
        "PUT",
        url + "/_ilm/policy/" + POLICY,
        """
        {"policy":{"phases":{"delete":{"min_age":"100000d","actions":{"delete":{}}}}}}\
        """);
    http(
        "PUT",
        url + "/" + DATED + "/_settings",
        """
        {"index.lifecycle.name":"%s","index.blocks.read_only_allow_delete":true}\
        """
            .formatted(POLICY));
    http(
        "POST",
        url + "/_aliases",
        """
        {"actions":[{"add":{"index":"%s","alias":"%s","is_hidden":true,"routing":"r1"}}]}\
        """
            .formatted(DATED, ALIAS));
    final var before = state(DATED);
    assertThat(createdVersion(before)).isLessThan(FIRST_ES8_VERSION);

    // when
    final var copied = copier().copy(DATED);

    // then
    assertThat(copied).isTrue();
    final var after = state(DATED);
    assertThat(createdVersion(after)).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(after.aliases()).containsOnlyKeys(ALIAS);
    assertThat(after.aliases().get(ALIAS).isHidden()).isTrue();
    assertThat(after.aliases().get(ALIAS).indexRouting()).isEqualTo("r1");
    assertThat(after.settings().index().blocks().readOnlyAllowDelete()).isTrue();
    assertThat(after.settings().index().blocks().write()).isNotEqualTo(true);
    assertThat(after.settings().index().lifecycle().name()).isEqualTo(POLICY);
    assertThat(after.settings().index().lifecycle().originationDate())
        .isEqualTo(Long.valueOf(before.settings().index().creationDate()));
    assertThat(after.mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(propertiesJson(after)).isEqualTo(propertiesJson(before));
    assertThat(after.mappings().dynamic()).isEqualTo(before.mappings().dynamic());
    assertThat(after.settings().index().numberOfShards())
        .isEqualTo(before.settings().index().numberOfShards());
    assertThat(after.settings().index().numberOfReplicas())
        .isEqualTo(before.settings().index().numberOfReplicas());
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldGiveUpAndLeaveTheIndexAloneWhenItChangesDuringTheCopy() throws Exception {
    // given
    restore(DATED);
    final var writing = new AtomicBoolean(true);
    final var writer =
        CompletableFuture.runAsync(() -> {
          while (writing.get()) {
            try {
              client.index(i -> i.index(DATED).document(Map.of("a", 2)));
            } catch (final IOException e) {
              throw new IllegalStateException(e);
            }
          }
        });

    // when
    final boolean copied;
    try {
      copied = copier().copy(DATED);
    } finally {
      writing.set(false);
      writer.join();
    }

    // then
    assertThat(copied).isFalse();
    assertThat(createdVersion(state(DATED))).isLessThan(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  private static IndexCopier copier() {
    final var retrier = new Retrier();
    return new IndexCopier(
        client, retrier, new ClusterInspector(client, retrier), new IndexDeleter(client, retrier));
  }

  private static IndexState state(final String index) throws IOException {
    return client.indices().get(g -> g.index(index)).get(index);
  }

  private static Map<String, String> propertiesJson(final IndexState state) {
    final var json = new TreeMap<String, String>();
    state.mappings().properties().forEach((name, p) -> json.put(name, JsonpUtils.toString(p)));
    return json;
  }

  private static int createdVersion(final IndexState state) {
    return Integer.parseInt(state.settings().index().version().created());
  }

  private static List<String> existing() throws IOException {
    return client
        .indices()
        .get(g -> g.index("*").expandWildcards(ExpandWildcard.All))
        .indices()
        .keySet()
        .stream()
        .filter(n -> !n.startsWith("."))
        .toList();
  }
}
