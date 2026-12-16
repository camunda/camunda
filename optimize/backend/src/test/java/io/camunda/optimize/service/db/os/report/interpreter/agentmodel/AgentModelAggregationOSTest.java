/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.os.report.interpreter.agentmodel;

import static io.camunda.optimize.service.db.DatabaseConstants.AGGREGATION_FIELD_KEY;
import static io.camunda.optimize.service.db.report.interpreter.agentmodel.AgentModelKeys.MODEL_AGGREGATION;
import static io.camunda.optimize.service.db.report.interpreter.agentmodel.AgentModelKeys.PROVIDER_AGGREGATION;
import static io.camunda.optimize.service.db.report.interpreter.agentmodel.AgentModelKeys.UNKNOWN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.optimize.service.db.os.report.interpreter.agentmodel.AgentModelAggregationOS.ModelBucket;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.opensearch.client.opensearch._types.SortOrder;
import org.opensearch.client.opensearch._types.aggregations.Aggregate;
import org.opensearch.client.opensearch._types.aggregations.Aggregation;
import org.opensearch.client.opensearch._types.aggregations.StringTermsBucket;
import org.opensearch.client.opensearch._types.aggregations.TermsAggregation;

class AgentModelAggregationOSTest {

  private static final String VIEW_AGGREGATION = "view";

  @Test
  void shouldBucketByProviderThenModelWithUnknownFallbackAtEachLevel() {
    // given
    final Map<String, Aggregation> subAggregations =
        Map.of(
            VIEW_AGGREGATION, Aggregation.of(a -> a.sum(s -> s.field(AgentRunIndex.TOTAL_TOKENS))));

    // when
    final Map<String, Aggregation> aggregations =
        AgentModelAggregationOS.createAggregation(42, subAggregations);

    // then
    assertThat(aggregations).containsOnlyKeys(PROVIDER_AGGREGATION);
    final Aggregation byProvider = aggregations.get(PROVIDER_AGGREGATION);
    assertTerms(byProvider.terms(), AgentRunIndex.PROVIDER);
    final Aggregation byModel = byProvider.aggregations().get(MODEL_AGGREGATION);
    assertTerms(byModel.terms(), AgentRunIndex.MODEL);
    assertThat(byModel.aggregations()).containsOnlyKeys(VIEW_AGGREGATION);
  }

  @Test
  void shouldReadOneBucketPerProviderAndModel() {
    // given
    final Map<String, Aggregate> openAiView = Map.of(VIEW_AGGREGATION, sum(3));
    final Map<String, Aggregate> response =
        Map.of(
            PROVIDER_AGGREGATION,
            terms(
                bucket("anthropic", Map.of(MODEL_AGGREGATION, terms(bucket("claude", Map.of())))),
                bucket(
                    "openai",
                    Map.of(
                        MODEL_AGGREGATION,
                        terms(bucket("gpt-4o", openAiView), bucket(UNKNOWN, Map.of()))))));

    // when
    final List<ModelBucket> buckets = AgentModelAggregationOS.modelBuckets(response);

    // then
    assertThat(buckets)
        .extracting(ModelBucket::key, ModelBucket::label)
        .containsExactly(
            tuple("anthropic:claude", "claude"),
            tuple("openai:gpt-4o", "gpt-4o"),
            tuple("openai:unknown", UNKNOWN));
    assertThat(buckets.get(1).aggregations()).isEqualTo(openAiView);
  }

  @Test
  void shouldReadNoBucketsWhenNoRunMatches() {
    // when / then
    assertThat(AgentModelAggregationOS.modelBuckets(null)).isEmpty();
    assertThat(AgentModelAggregationOS.modelBuckets(Map.of())).isEmpty();
  }

  private static void assertTerms(final TermsAggregation terms, final String field) {
    assertThat(terms.field()).isEqualTo(field);
    assertThat(terms.missing().stringValue()).isEqualTo(UNKNOWN);
    assertThat(terms.size()).isEqualTo(42);
    assertThat(terms.order()).containsExactly(Map.of(AGGREGATION_FIELD_KEY, SortOrder.Asc));
  }

  private static Aggregate terms(final StringTermsBucket... buckets) {
    return Aggregate.of(
        a ->
            a.sterms(
                t ->
                    t.buckets(b -> b.array(List.of(buckets)))
                        .sumOtherDocCount(0L)
                        .docCountErrorUpperBound(0L)));
  }

  private static StringTermsBucket bucket(
      final String key, final Map<String, Aggregate> aggregations) {
    return StringTermsBucket.of(b -> b.key(key).docCount(1).aggregations(aggregations));
  }

  private static Aggregate sum(final double value) {
    return Aggregate.of(a -> a.sum(s -> s.value(value)));
  }
}
