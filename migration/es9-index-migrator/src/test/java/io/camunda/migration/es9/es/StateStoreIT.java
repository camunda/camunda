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

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch.core.GetResponse;
import io.camunda.migration.es9.es.StateStore.DeleteResult;
import io.camunda.migration.es9.es.StateStore.WriteResult;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

final class StateStoreIT {

  private static final DockerImageName ES_IMAGE =
      DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch").withTag("8.19.23");

  private static ElasticsearchContainer elasticsearch;
  private static ElasticsearchClient client;
  // not the common pool, which has no parallelism on a small runner and would not race the pods
  private static ExecutorService racers;

  @BeforeAll
  static void startElasticsearch() {
    racers = Executors.newFixedThreadPool(2);
    elasticsearch = TestSearchContainers.createElasticsearchContainer(ES_IMAGE);
    elasticsearch.start();

    final var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of(
                    "camunda.data.secondary-storage.type",
                    "elasticsearch",
                    "camunda.data.secondary-storage.elasticsearch.url",
                    "http://" + elasticsearch.getHttpHostAddress())));
    client = ElasticsearchClientFactory.create(environment);
  }

  @AfterAll
  static void stopElasticsearch() throws IOException {
    if (racers != null) {
      racers.shutdownNow();
    }
    if (client != null) {
      client._transport().close();
    }
    if (elasticsearch != null) {
      elasticsearch.stop();
    }
  }

  @BeforeEach
  void startFromNoState() throws IOException {
    client.indices().delete(d -> d.index(StateStore.INDEX).ignoreUnavailable(true));
  }

  @Test
  void shouldCreateTheIndexWithItsSettingsAndTheDocumentOnFirstAcquire() throws IOException {
    // given
    final var store = new StateStore(client, new Retrier());
    final var job = jobUid();

    // when
    final var acquired = store.acquire(job);

    // then
    final var settings =
        client
            .indices()
            .getSettings(g -> g.index(StateStore.INDEX))
            .get(StateStore.INDEX)
            .settings()
            .index();
    assertThat(settings.numberOfShards()).isEqualTo("1");
    assertThat(settings.autoExpandReplicas()).isEqualTo("0-1");
    assertThat(acquired).isEqualTo(StateDoc.fresh(store.token(), job, null));
    assertThat(store.read()).contains(acquired);
  }

  @Test
  @Timeout(30)
  void shouldLetBothInstancesContinueAndOneHoldTheTokenWhenTheyAcquireAtOnce() {
    // given no index yet, two instances starting together
    final var first = new StateStore(client, new Retrier());
    final var second = new StateStore(client, new Retrier());
    final var job = jobUid();
    final var start = new CountDownLatch(1);

    // when
    final var firstAcquire =
        CompletableFuture.runAsync(() -> acquireWhenStarted(first, job, start), racers);
    final var secondAcquire =
        CompletableFuture.runAsync(() -> acquireWhenStarted(second, job, start), racers);
    start.countDown();

    // then neither fails and the document carries exactly one of the two tokens
    CompletableFuture.allOf(firstAcquire, secondAcquire).join();
    final var stored = readState();
    assertThat(stored.token()).isIn(first.token(), second.token());
    assertThat(first.token()).isNotEqualTo(second.token());
  }

  @Test
  @Timeout(30)
  void shouldLetOnlyTheCurrentTokenHolderWriteWhenWritesRaceAtOnce() throws IOException {
    // given the second instance took over from the first
    final var first = new StateStore(client, new Retrier());
    final var second = new StateStore(client, new Retrier());
    final var job = jobUid();
    first.acquire(job);
    second.acquire(job);
    final var start = new CountDownLatch(1);

    // when both write at once
    final var firstWrite =
        CompletableFuture.supplyAsync(
            () -> writeWhenStarted(first, doc -> withOutcome(doc, "failed:first"), start), racers);
    final var secondWrite =
        CompletableFuture.supplyAsync(
            () -> writeWhenStarted(second, doc -> withOutcome(doc, "done"), start), racers);
    start.countDown();

    // then
    assertThat(firstWrite.join()).isInstanceOf(WriteResult.Superseded.class);
    assertThat(secondWrite.join()).isInstanceOf(WriteResult.Written.class);
    assertThat(readState().outcome()).isEqualTo("done");
  }

  @Test
  void shouldKeepProgressForARestartedInstanceOfTheSameJobAndResetItForANewJob()
      throws IOException {
    // given a job that recorded progress
    final var job = jobUid();
    final var original = new StateStore(client, new Retrier());
    original.acquire(job);
    original.write(doc -> new StateDoc(doc.token(), job, "failed:x", "a-hold", Map.of("idx", 1)));

    // when a restarted instance of the same job takes over
    final var retry = new StateStore(client, new Retrier()).acquire(job);

    // then
    assertThat(retry.outcome()).isEqualTo("failed:x");
    assertThat(retry.redo()).containsEntry("idx", 1);

    // when another job takes over
    final var otherJob = jobUid();
    final var next = new StateStore(client, new Retrier()).acquire(otherJob);

    // then outcome and redo are reset, the HOLD stays
    assertThat(next.job()).isEqualTo(otherJob);
    assertThat(next.outcome()).isEqualTo(StateDoc.RUNNING);
    assertThat(next.redo()).isEmpty();
    assertThat(next.hold()).isEqualTo("a-hold");
  }

  @Test
  void shouldReadNoStateWhenTheIndexIsMissing() throws IOException {
    // given no index (deleted before each test)
    final var store = new StateStore(client, new Retrier());

    // when / then
    assertThat(store.read()).isEmpty();
  }

  @Test
  void shouldReadNoStateWhenOnlyTheDocumentIsMissing() throws IOException {
    // given the index exists but its document was deleted
    final var store = new StateStore(client, new Retrier());
    store.acquire(jobUid());
    assertThat(store.delete()).isInstanceOf(DeleteResult.Deleted.class);

    // when / then
    assertThat(store.read()).isEmpty();
  }

  @Test
  void shouldRemoveNothingWhenDeletingWithAStaleToken() throws IOException {
    // given the second instance took over from the first
    final var stale = new StateStore(client, new Retrier());
    final var current = new StateStore(client, new Retrier());
    final var job = jobUid();
    stale.acquire(job);
    final var owned = current.acquire(job);
    // reading the new owner's document must not hand its version to the stale instance
    stale.read();

    // when
    final var result = stale.delete();

    // then
    assertThat(result).isInstanceOf(DeleteResult.Conflict.class);
    assertThat(current.read()).contains(owned);
  }

  @Test
  void shouldStopAtOnceAfterReadingTheNewOwnersDocument() throws IOException {
    // given the second pod took over and the first pod then read its document
    final var stale = new StateStore(client, new Retrier());
    final var current = new StateStore(client, new Retrier());
    final var job = jobUid();
    stale.acquire(job);
    final var owned = current.acquire(job);
    stale.read();

    // when
    final var applied = new AtomicInteger();
    final var result =
        stale.write(
            doc -> {
              applied.incrementAndGet();
              return withOutcome(doc, "failed:stale");
            });

    // then the write is refused without even building the change, and names the new owner
    assertThat(result).isEqualTo(new WriteResult.Superseded(owned));
    assertThat(applied).hasValue(0);
    assertThat(readState()).isEqualTo(owned);
  }

  @Test
  void shouldNotBeSupersededByAReadBeforeAcquire() throws IOException {
    // given another pod owns the document
    new StateStore(client, new Retrier()).acquire(jobUid());
    final var store = new StateStore(client, new Retrier());

    // when this pod reads before it has acquired
    store.read();

    // then it can still acquire and write
    store.acquire(jobUid());
    assertThat(store.write(doc -> withOutcome(doc, "done")))
        .isInstanceOf(WriteResult.Written.class);
  }

  @Test
  void shouldBeSupersededWhenTheDocumentWasDeleted() throws IOException {
    // given
    final var first = new StateStore(client, new Retrier());
    final var second = new StateStore(client, new Retrier());
    final var job = jobUid();
    first.acquire(job);
    second.acquire(job);
    assertThat(second.delete()).isInstanceOf(DeleteResult.Deleted.class);

    // when
    final var result = first.write(doc -> withOutcome(doc, "done"));

    // then the first instance could not recreate it
    assertThat(result).isEqualTo(new WriteResult.Superseded(null));
    assertThat(new StateStore(client, new Retrier()).read()).isEmpty();
  }

  @Test
  void shouldStaySupersededAfterReadingTheNewOwnersDocument() throws IOException {
    // given the second instance took over and the first instance noticed by a conflicting write
    final var first = new StateStore(client, new Retrier());
    final var second = new StateStore(client, new Retrier());
    final var job = jobUid();
    first.acquire(job);
    final var owned = second.acquire(job);
    assertThat(first.write(doc -> withOutcome(doc, "failed:first")))
        .isEqualTo(new WriteResult.Superseded(owned));

    // when it reads the new owner's document and tries again
    first.read();
    final var write = first.write(doc -> withOutcome(doc, "failed:again"));
    final var delete = first.delete();

    // then it still cannot change or remove anything
    assertThat(write).isInstanceOf(WriteResult.Superseded.class);
    assertThat(delete).isInstanceOf(DeleteResult.Conflict.class);
    assertThat(readState()).isEqualTo(owned);
  }

  @Test
  void shouldRetryAWriteWhenTheDocumentChangedButTheTokenIsStillMine() throws IOException {
    // given a document that changed under the instance without losing its token
    final var store = new StateStore(client, new Retrier());
    final var acquired = store.acquire(jobUid());
    client.index(
        i ->
            i.index(StateStore.INDEX).id(StateStore.DOC_ID).document(withOutcome(acquired, "raw")));

    // when
    final var applied = new AtomicInteger();
    final var result =
        store.write(
            doc -> {
              applied.incrementAndGet();
              return withOutcome(doc, "done");
            });

    // then the first attempt conflicted and the retry applied
    assertThat(applied).hasValue(2);
    assertThat(result).isInstanceOf(WriteResult.Written.class);
    assertThat(readState().outcome()).isEqualTo("done");
  }

  @Test
  @Timeout(30)
  void shouldAcceptOnlyOneOfTwoConditionalWritesOfTheSameVersion() throws IOException {
    // given two writers that both read the document at the same version
    new StateStore(client, new Retrier()).acquire(jobUid());
    final var version =
        client.get(g -> g.index(StateStore.INDEX).id(StateStore.DOC_ID), StateDoc.class);
    final var start = new CountDownLatch(1);

    // when both write conditionally on it at once
    final var writes =
        Stream.of("a", "b")
            .map(
                outcome ->
                    CompletableFuture.supplyAsync(
                        () -> conditionalWriteWhenStarted(version, outcome, start), racers))
            .toList();
    start.countDown();

    // then one wins and the other gets a version conflict
    final var statuses = writes.stream().map(CompletableFuture::join).toList();
    assertThat(statuses).containsExactlyInAnyOrder(200, 409);
  }

  @Test
  void shouldRejectAWriteThatChangesTheToken() throws IOException {
    // given
    final var store = new StateStore(client, new Retrier());
    store.acquire(jobUid());

    // when / then
    assertThatThrownBy(
            () ->
                store.write(
                    doc ->
                        new StateDoc(
                            "other-token", doc.job(), doc.outcome(), doc.hold(), doc.redo())))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectAWriteBeforeAcquire() {
    // given
    final var store = new StateStore(client, new Retrier());

    // when / then
    assertThatThrownBy(() -> store.write(doc -> doc)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldRejectADeleteBeforeAcquire() {
    // given
    final var store = new StateStore(client, new Retrier());

    // when / then
    assertThatThrownBy(store::delete).isInstanceOf(IllegalStateException.class);
  }

  private static StateDoc readState() {
    try {
      return new StateStore(client, new Retrier()).read().orElseThrow();
    } catch (final IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void acquireWhenStarted(
      final StateStore store, final String job, final CountDownLatch start) {
    try {
      start.await();
      store.acquire(job);
    } catch (final IOException | InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  private static WriteResult writeWhenStarted(
      final StateStore store, final UnaryOperator<StateDoc> change, final CountDownLatch start) {
    try {
      start.await();
      return store.write(change);
    } catch (final IOException | InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  private static int conditionalWriteWhenStarted(
      final GetResponse<StateDoc> version, final String outcome, final CountDownLatch start) {
    try {
      start.await();
      final var doc = Objects.requireNonNull(version.source());
      client.index(
          i ->
              i.index(StateStore.INDEX)
                  .id(StateStore.DOC_ID)
                  .document(withOutcome(doc, outcome))
                  .ifSeqNo(version.seqNo())
                  .ifPrimaryTerm(version.primaryTerm()));
      return 200;
    } catch (final ElasticsearchException e) {
      return e.status();
    } catch (final IOException | InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }

  private static StateDoc withOutcome(final StateDoc doc, final String outcome) {
    return new StateDoc(doc.token(), doc.job(), outcome, doc.hold(), doc.redo());
  }

  private static String jobUid() {
    return UUID.randomUUID().toString();
  }
}
