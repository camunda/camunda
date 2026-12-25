/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.OpType;
import co.elastic.clients.elasticsearch._types.Result;
import co.elastic.clients.elasticsearch.core.GetResponse;
import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The one-document state index of the migrator: it holds the fencing token and the Job's persistent
 * state. A pod takes the document over at once, and every write or delete applies only if the
 * document is unchanged since this pod's own last write.
 *
 * <p>One instance belongs to one pod and tracks the {@code _seq_no} / {@code _primary_term} of its
 * own last write, so it is not thread-safe. Reading never changes that version: a pod that lost the
 * token cannot act on the new owner's version, and once a read or a conflicting write shows the
 * loss the pod is superseded and stops. A restarted pod uses a new instance. Reads are retried in
 * place when Elasticsearch fails transiently (see {@link Retrier}). {@link #acquire}, {@link #read}
 * and {@link #write} throw once that gives up, or on a failed write, so the pod crashes and
 * Kubernetes retries it; {@link #delete} returns its failures as {@link DeleteResult.Failed}.
 *
 * <p>The index must not be deleted during a run: a write would auto-create it with default settings
 * and restart the sequence numbers.
 */
@NullMarked
public final class StateStore {

  public static final String INDEX = "es9-migration-state";
  public static final String DOC_ID = "state";

  private static final String INDEX_ACTIVE_TIMEOUT = "30s";
  private static final int MAX_ATTEMPTS = 5;
  private static final Logger LOG = LoggerFactory.getLogger(StateStore.class);

  private final ElasticsearchClient client;
  private final Retrier retry;
  private final String token = UUID.randomUUID().toString();

  /** This pod's own last write; null until it has acquired the document. */
  private @Nullable Versioned owned;

  /** Set once a read showed another token or a missing document; never cleared. */
  private boolean superseded;

  /** The document that showed the loss, null when it was missing. */
  private @Nullable StateDoc holder;

  public StateStore(final ElasticsearchClient client, final Retrier retry) {
    this.client = client;
    this.retry = retry;
  }

  public String token() {
    return token;
  }

  /**
   * Takes the token: creates the index and the document if missing, otherwise takes the document
   * over. A new Job resets {@code outcome} and {@code redo}; a retry pod of the same Job keeps
   * them. A set {@code hold} is always kept.
   */
  public StateDoc acquire(final String job) throws IOException {
    createIndexIfMissing();
    for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
      final var existing = get();
      final StateDoc next;
      if (existing == null) {
        next = StateDoc.fresh(token, job, null);
      } else {
        if (existing.doc().job().equals(job)) {
          next =
              new StateDoc(
                  token,
                  job,
                  existing.doc().outcome(),
                  existing.doc().hold(),
                  existing.doc().redo());
        } else {
          next = StateDoc.fresh(token, job, existing.doc().hold());
        }
      }
      if (put(next, existing)) {
        final var how =
            existing == null
                ? "created"
                : existing.doc().job().equals(job) ? "resumed" : "taken over";
        LOG.info("acquired {} for job {} ({})", INDEX, job, how);
        return next;
      }
      LOG.debug("acquiring {} conflicted, attempt {}", INDEX, attempt + 1);
    }
    throw new IllegalStateException(
        "Could not acquire " + INDEX + " after " + MAX_ATTEMPTS + " attempts");
  }

  /** True once a read or a conflicting write showed that this pod lost the token. */
  public boolean isSuperseded() {
    return superseded;
  }

  /**
   * The state, or empty when the index or the document is missing: no HOLD, nothing left. An
   * acquired pod that finds another token or no document is superseded from then on.
   */
  public Optional<StateDoc> read() throws IOException {
    final var current = get();
    if (owned != null && (current == null || holdsOtherToken(current))) {
      superseded = true;
      holder = current == null ? null : current.doc();
    }
    return Optional.ofNullable(current).map(Versioned::doc);
  }

  /**
   * Writes the document {@code change} produces from the current one, which must keep this pod's
   * token. A conflict triggers a re-read: the write is retried if the token is still this pod's,
   * otherwise the pod is superseded for good.
   */
  public WriteResult write(final UnaryOperator<StateDoc> change) throws IOException {
    var current = acquired();
    if (superseded) {
      return new WriteResult.Superseded(holder);
    }
    for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
      final var next = change.apply(current.doc());
      if (!next.token().equals(token)) {
        throw new IllegalArgumentException("A write must keep this pod's token");
      }
      if (put(next, current)) {
        return new WriteResult.Written(next);
      }
      final var reread = get();
      if (reread == null || holdsOtherToken(reread)) {
        superseded = true;
        holder = reread == null ? null : reread.doc();
        LOG.warn("another pod took over {}, this pod stops", INDEX);
        return new WriteResult.Superseded(holder);
      }
      LOG.debug("write to {} conflicted, attempt {}", INDEX, attempt + 1);
      // the token is still ours, so the document only changed under us: continue from it
      owned = reread;
      current = reread;
    }
    throw new IllegalStateException(
        "Could not write " + INDEX + " after " + MAX_ATTEMPTS + " attempts");
  }

  /**
   * Deletes the document if it is unchanged since this pod's last write. A conflict or a failure is
   * not thrown: the caller may carry on.
   */
  public DeleteResult delete() {
    final var current = acquired();
    if (superseded) {
      return new DeleteResult.Conflict();
    }
    try {
      final var response =
          client.delete(
              d ->
                  d.index(INDEX)
                      .id(DOC_ID)
                      .ifSeqNo(current.seqNo())
                      .ifPrimaryTerm(current.primaryTerm()));
      if (response.result() == Result.Deleted) {
        LOG.info("deleted {}", INDEX);
        return new DeleteResult.Deleted();
      }
      return new DeleteResult.Failed(new IllegalStateException("Unexpected " + response.result()));
    } catch (final ElasticsearchException e) {
      if (e.status() == 409) {
        LOG.warn("{} changed since this pod's last write, not deleting it", INDEX);
        return new DeleteResult.Conflict();
      }
      LOG.warn("Could not delete {}", INDEX, e);
      return new DeleteResult.Failed(e);
    } catch (final IOException e) {
      LOG.warn("Could not delete {}", INDEX, e);
      return new DeleteResult.Failed(e);
    }
  }

  private boolean holdsOtherToken(final Versioned document) {
    return !document.doc().token().equals(token);
  }

  private Versioned acquired() {
    if (owned == null) {
      throw new IllegalStateException("Call acquire() before writing or deleting");
    }
    return owned;
  }

  private void createIndexIfMissing() throws IOException {
    try {
      client
          .indices()
          .create(
              c ->
                  c.index(INDEX)
                      .settings(s -> s.numberOfShards("1").autoExpandReplicas("0-1"))
                      // the document is only ever read back whole, so its fields stay unindexed
                      .mappings(m -> m.enabled(false)));
    } catch (final ElasticsearchException e) {
      // another pod created it at the same time
      if (!"resource_already_exists_exception".equals(e.error().type())) {
        throw e;
      }
    }
    // the pod that lost the creation race must not read before the primary shard is active
    final var health =
        client
            .cluster()
            .health(
                h ->
                    h.index(INDEX)
                        .waitForActiveShards(w -> w.count(1))
                        .timeout(t -> t.time(INDEX_ACTIVE_TIMEOUT)));
    if (health.timedOut()) {
      throw new IllegalStateException(INDEX + " has no active shard after " + INDEX_ACTIVE_TIMEOUT);
    }
  }

  /** Reads the document with its version; null if the index or document is missing. */
  private @Nullable Versioned get() throws IOException {
    final GetResponse<StateDoc> response;
    try {
      response =
          retry.call(
              "read " + INDEX, () -> client.get(g -> g.index(INDEX).id(DOC_ID), StateDoc.class));
    } catch (final ElasticsearchException e) {
      if (e.status() == 404) {
        return null;
      }
      throw e;
    }
    if (!response.found()) {
      return null;
    }
    return new Versioned(
        Objects.requireNonNull(response.source()),
        Objects.requireNonNull(response.seqNo()),
        Objects.requireNonNull(response.primaryTerm()));
  }

  /**
   * Writes {@code doc} if the document is still at the {@code expected} version (or, when it was
   * missing, still does not exist) and remembers the new version as this pod's own; false on a
   * version conflict.
   */
  private boolean put(final StateDoc doc, final @Nullable Versioned expected) throws IOException {
    try {
      final var response =
          client.index(
              i -> {
                i.index(INDEX).id(DOC_ID).document(doc);
                return expected == null
                    ? i.opType(OpType.Create)
                    : i.ifSeqNo(expected.seqNo()).ifPrimaryTerm(expected.primaryTerm());
              });
      // a stored document always has its version
      owned =
          new Versioned(
              doc,
              Objects.requireNonNull(response.seqNo()),
              Objects.requireNonNull(response.primaryTerm()));
      return true;
    } catch (final ElasticsearchException e) {
      if (e.status() == 409) {
        return false;
      }
      throw e;
    }
  }

  private record Versioned(StateDoc doc, long seqNo, long primaryTerm) {}

  public sealed interface WriteResult {
    /** The write applied. */
    record Written(StateDoc doc) implements WriteResult {}

    /**
     * Another pod took the token, or the document is gone: stop.
     *
     * @param holder the document of the pod that took over, as seen when this pod lost; null when
     *     the document was missing
     */
    record Superseded(@Nullable StateDoc holder) implements WriteResult {}
  }

  public sealed interface DeleteResult {
    record Deleted() implements DeleteResult {}

    /** The document changed since this pod's last write; nothing was removed. */
    record Conflict() implements DeleteResult {}

    record Failed(Exception cause) implements DeleteResult {}
  }
}
