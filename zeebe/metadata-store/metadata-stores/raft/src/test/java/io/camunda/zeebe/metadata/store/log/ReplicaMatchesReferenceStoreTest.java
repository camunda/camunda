/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException;
import io.camunda.zeebe.metadata.store.api.Condition;
import io.camunda.zeebe.metadata.store.api.KeyValue;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.NamespaceScope;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Write;
import io.camunda.zeebe.metadata.store.impl.entry.EntryCodec;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.metadata.store.impl.state.EntryApplier;
import io.camunda.zeebe.metadata.store.impl.state.StoreState;
import io.camunda.zeebe.metadata.store.impl.write.WriteEvaluator;
import io.camunda.zeebe.metadata.store.memory.InMemoryClusterMetadataStore;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

/**
 * What a replica ends up with is what the reference store ends up with, for any sequence of
 * requests: the requests go through the evaluation of the leader, the entry that it writes, the
 * bytes of the log and the apply of a replica, and the in-memory store takes the same requests. The
 * two must agree on every answer and on every key, its previous value included, after every step.
 * This is what keeps a replica that replays the log from drifting away from what the leader
 * answered.
 */
final class ReplicaMatchesReferenceStoreTest {

  private static final int SEEDS = 300;
  private static final int STEPS = 40;

  private static final List<Namespace> NAMESPACES =
      List.of(
          Namespace.cluster("config"), Namespace.cluster("topology"), Namespace.tenant("tenant-a"));
  private static final List<String> KEYS =
      List.of("a", "a.b", "a.b.c", "a.bc", "b", "b.a", "c.d.e", "z");
  private static final List<StoreValue> VALUES =
      List.of(
          StoreValue.of(new byte[0]),
          StoreValue.of(new byte[] {0}),
          StoreValue.of(new byte[] {1, 2, 3}),
          StoreValue.of(new byte[] {(byte) 0xff, 0, (byte) 0x80}));

  @Test
  void shouldAgreeWithTheReferenceStoreOnEveryAnswerAndKey() {
    var accepted = 0;
    var rejected = 0;
    var changed = 0;
    for (int seed = 0; seed < SEEDS; seed++) {
      // given a reference store and a replica that both start empty
      final var random = new Random(seed);
      final var reference = new InMemoryClusterMetadataStore();
      var state = StoreState.empty();

      for (int step = 0; step < STEPS; step++) {
        // when both get the same request: the reference store answers it, the leader decides it
        // and the replica applies what the leader wrote
        final var request = request(random);
        final var expected = outcomeOf(() -> run(reference, request));
        final var decision = decide(state, request);
        if (!decision.entries().isEmpty()) {
          state = apply(state, decision.entries());
          changed++;
        }

        // then every answer and every key is the same
        assertThat(decision.rejection())
            .as("seed %d step %d: %s", seed, step, request)
            .isEqualTo(expected);
        if (expected.isEmpty()) {
          accepted++;
        } else {
          rejected++;
        }
        assertSameContent(reference, state, seed, step);
      }
    }

    // the generator reaches both outcomes and real changes, so the comparison is not vacuous
    assertThat(accepted).isGreaterThan(SEEDS);
    assertThat(rejected).isGreaterThan(SEEDS);
    assertThat(changed).isGreaterThan(SEEDS);
  }

  /** What the leader writes for the request, or the class of the error it answers with. */
  private static Decision decide(final StoreState state, final Request request) {
    try {
      return new Decision(evaluate(state, request), Optional.empty());
    } catch (final ClusterMetadataStoreException e) {
      return new Decision(List.of(), Optional.of(e.getClass()));
    }
  }

  /** Applies the entry that the leader wrote, after encoding it as the log holds it. */
  private static StoreState apply(
      final StoreState state, final List<Entry.NamespaceEntry> entries) {
    final var bytes = EntryCodec.encode(new Entry("8.11.0", 1_700_000_000_000L + 1, entries));
    return EntryApplier.apply(
            state, state.appliedPosition() + 1, EntryCodec.decode(new UnsafeBuffer(bytes)))
        .state();
  }

  private static List<Entry.NamespaceEntry> evaluate(
      final StoreState state, final Request request) {
    return switch (request) {
      case final Request.OfBatch batch -> WriteEvaluator.evaluate(state, batch.batch());
      case final Request.OfDelete delete ->
          List.of(WriteEvaluator.evaluateDeleteNamespace(state, delete.namespace()));
    };
  }

  private static void run(final InMemoryClusterMetadataStore reference, final Request request) {
    switch (request) {
      case final Request.OfBatch batch -> reference.batch(batch.batch()).join();
      case final Request.OfDelete delete -> reference.deleteNamespace(delete.namespace()).join();
    }
  }

  /** The class of the error, empty for success: two answers are the same if their kinds are. */
  private static Optional<Class<?>> outcomeOf(final Runnable call) {
    try {
      call.run();
      return Optional.empty();
    } catch (final Exception e) {
      // the future of the reference store rethrows its failure wrapped in an ExecutionException
      Throwable cause = e;
      while (!(cause instanceof ClusterMetadataStoreException) && cause.getCause() != null) {
        cause = cause.getCause();
      }
      assertThat(cause).isInstanceOf(ClusterMetadataStoreException.class);
      return Optional.of(cause.getClass());
    }
  }

  private static void assertSameContent(
      final InMemoryClusterMetadataStore reference,
      final StoreState state,
      final int seed,
      final int step) {
    for (final var scope : NamespaceScope.values()) {
      final var expectedNamespaces = reference.list(scope).join();
      assertThat(state.namespaces(scope))
          .as("seed %d step %d: namespaces of %s", seed, step, scope)
          .isEqualTo(expectedNamespaces);
      for (final var namespace : expectedNamespaces) {
        final List<KeyValue> expected = reference.list(StoreKey.of(namespace, "")).join();
        assertThat(state.list(StoreKey.of(namespace, "")))
            .as("seed %d step %d: keys of %s", seed, step, namespace)
            .isEqualTo(expected);
      }
    }
  }

  private static Request request(final Random random) {
    while (true) {
      if (random.nextInt(12) == 0) {
        return new Request.OfDelete(pick(random, NAMESPACES));
      }
      final int size = 1 + random.nextInt(4);
      try {
        final var writes = new ArrayList<Write>();
        for (int i = 0; i < size; i++) {
          writes.add(write(random));
        }
        return new Request.OfBatch(new Batch(writes));
      } catch (final ClusterMetadataStoreException e) {
        // a write or batch that breaks a rule of its own cannot be built; ask for another
      }
    }
  }

  private static Write write(final Random random) {
    final var namespace = pick(random, NAMESPACES);
    final var key = StoreKey.of(namespace, pick(random, KEYS));
    return switch (random.nextInt(10)) {
      case 0 -> new Write.CreateNamespace(namespace);
      case 1, 2, 3, 4 -> new Write.Put(key, pick(random, VALUES), condition(random));
      case 5, 6 -> new Write.Delete(key, condition(random));
      case 7 -> new Write.DeletePrefix(StoreKey.of(namespace, pick(random, KEYS)));
      case 8 -> new Write.DeletePrefix(StoreKey.of(namespace, "a"));
      default -> new Write.Check(key, condition(random));
    };
  }

  private static Condition condition(final Random random) {
    return switch (random.nextInt(5)) {
      case 0 -> Condition.absent();
      case 1 -> Condition.exists();
      case 2 -> Condition.valueEquals(pick(random, VALUES));
      default -> Condition.none();
    };
  }

  private static <T> T pick(final Random random, final List<T> values) {
    return values.get(random.nextInt(values.size()));
  }

  private record Decision(List<Entry.NamespaceEntry> entries, Optional<Class<?>> rejection) {}

  private sealed interface Request {
    record OfBatch(Batch batch) implements Request {}

    record OfDelete(Namespace namespace) implements Request {}
  }
}
