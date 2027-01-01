/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.tasks.ListRequest;
import co.elastic.clients.elasticsearch.tasks.ListResponse;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.util.ObjectBuilder;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import java.io.IOException;
import java.io.StringReader;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;

final class TaskListerTest {

  private final ElasticsearchClient client = mock(ElasticsearchClient.class, RETURNS_DEEP_STUBS);

  @Test
  void shouldReturnACompleteListing() throws IOException {
    // given
    listing("{\"nodes\":{\"n1\":{\"tasks\":{}}}}");

    // when
    final var listing = TaskLister.list(client, fastRetries(), "list", "*reindex");

    // then
    assertThat(listing.nodes()).containsKey("n1");
  }

  @Test
  void shouldAskForTheGivenActions() throws IOException {
    // given
    final var request = new AtomicReference<ListRequest>();
    when(client
            .tasks()
            .list(
                ArgumentMatchers.<Function<ListRequest.Builder, ObjectBuilder<ListRequest>>>any()))
        .thenAnswer(
            invocation -> {
              final Function<ListRequest.Builder, ObjectBuilder<ListRequest>> fn =
                  invocation.getArgument(0);
              request.set(fn.apply(new ListRequest.Builder()).build());
              return parse("{\"nodes\":{}}");
            });

    // when
    TaskLister.list(client, fastRetries(), "list", "*reindex", "*byquery");

    // then
    assertThat(request.get().actions()).containsExactly("*reindex", "*byquery");
    assertThat(request.get().detailed()).isFalse();
  }

  @Test
  void shouldNotTakeAListingWithANodeFailureForComplete() throws IOException {
    // given: a node did not answer, so its task may be missing from the listing
    listing(
        "{\"node_failures\":[{\"type\":\"failed_node_exception\",\"reason\":\"gone\","
            + "\"node_id\":\"n2\"}],\"nodes\":{}}");

    // when / then
    assertThatThrownBy(() -> TaskLister.list(client, fastRetries(), "list", "*reindex"))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("incomplete")
        .hasMessageContaining("gone");
  }

  @Test
  void shouldNotTakeAListingWithATaskFailureForComplete() throws IOException {
    // given
    listing(
        "{\"task_failures\":[{\"task_id\":1,\"node_id\":\"n2\",\"status\":\"INTERNAL_SERVER_ERROR\","
            + "\"reason\":{\"type\":\"task_failure\",\"reason\":\"broken\"}}],\"nodes\":{}}");

    // when / then
    assertThatThrownBy(() -> TaskLister.list(client, fastRetries(), "list", "*reindex"))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("incomplete")
        .hasMessageContaining("broken");
  }

  private void listing(final String json) throws IOException {
    final var listing = parse(json);
    when(client
            .tasks()
            .list(
                ArgumentMatchers.<Function<ListRequest.Builder, ObjectBuilder<ListRequest>>>any()))
        .thenReturn(listing);
  }

  private static ListResponse parse(final String json) throws IOException {
    final var mapper = new JacksonJsonpMapper();
    try (final var parser = mapper.jsonProvider().createParser(new StringReader(json))) {
      return ListResponse._DESERIALIZER.deserialize(parser, mapper);
    }
  }

  private static Retrier fastRetries() {
    final var configuration = new RetryConfiguration();
    configuration.setMaxRetries(1);
    configuration.setMinRetryDelay(Duration.ofMillis(1));
    configuration.setMaxRetryDelay(Duration.ofMillis(2));
    return new Retrier(configuration);
  }
}
