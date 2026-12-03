/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.util.Either;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import org.jspecify.annotations.NullMarked;

/**
 * Turns a Hub policy change set into the chunks of one policy update, which the engine buffers with
 * {@code APPEND_CHUNK} and applies in index order.
 *
 * <p>The splitter goes through the sections of the update in the order the engine applies them, and
 * fills one chunk after the other. A chunk is applied section by section in that same order, so
 * applying the chunks one after the other keeps the order of the whole change set: a membership is
 * never added before its group exists, and a group is never deleted while a later entry still
 * refers to it.
 *
 * <p>Every entry costs its own size plus {@link #COMMAND_OVERHEAD}, and a chunk takes entries until
 * the next one would exceed the budget. The budget bounds both records that carry the entries:
 *
 * <ul>
 *   <li>the chunk, which holds the entries and a few identifiers;
 *   <li>the batch that applies it, which holds one identity command per entry, each up to {@link
 *       #COMMAND_OVERHEAD} larger than its entry, and a few records without entries.
 * </ul>
 */
@NullMarked
public final class PolicyChangeSetSplitter {

  /** A quarter of the default maximum message size of 4 MB, leaving room for everything else. */
  public static final int DEFAULT_CHUNK_BUDGET = 1024 * 1024;

  /**
   * How many bytes the identity command that applies an entry takes at most beyond the entry: the
   * record metadata, and the fields the entry does not have. That is up to about 200 bytes, plus
   * the name of a deleted tenant, which the engine adds to the command it processes; with names of
   * the maximum length, a tenant delete takes about 460 bytes more than its entry. {@code
   * PolicyChangeSetCommandOverheadTest} fails if a command takes more.
   */
  static final int COMMAND_OVERHEAD = 512;

  private final int chunkBudget;

  /**
   * @param chunkBudget how many bytes the entries of a chunk may cost together
   * @throws IllegalArgumentException if the budget is too small for any entry
   */
  public PolicyChangeSetSplitter(final int chunkBudget) {
    if (chunkBudget <= COMMAND_OVERHEAD) {
      throw new IllegalArgumentException(
          "Expected the chunk budget to be more than the %d bytes every entry costs at least, but it is %d bytes"
              .formatted(COMMAND_OVERHEAD, chunkBudget));
    }
    this.chunkBudget = chunkBudget;
  }

  /**
   * Splits the change set into the chunks of one policy update.
   *
   * @param changeSet the change set
   * @param seqNo the Hub sequence of the change set
   * @param updateId the ID of the policy update; a new one for every attempt to apply the change
   *     set, so that the engine never takes the chunks of an earlier attempt for this one
   * @return the chunks in index order, at least one; or why the change set cannot be applied
   */
  public Either<String, List<PolicyUpdateRecord>> split(
      final PolicyChangeSetV1 changeSet, final long seqNo, final String updateId) {
    return PolicyChangeSetMapper.map(changeSet, seqNo, updateId).flatMap(this::split);
  }

  private Either<String, List<PolicyUpdateRecord>> split(final PolicyUpdateRecord update) {
    try {
      final var chunks = new ChunkWriter(update);
      // in the order PolicyUpdateCommandMapper applies the sections
      chunks.add("tenants", update.getTenants(), PolicyUpdateRecord::setTenants);
      chunks.add("roles", update.getRoles(), PolicyUpdateRecord::setRoles);
      chunks.add("groups", update.getGroups(), PolicyUpdateRecord::setGroups);
      chunks.add("mappingRules", update.getMappingRules(), PolicyUpdateRecord::setMappingRules);
      chunks.add("memberships", update.getMemberships(), PolicyUpdateRecord::setMemberships);
      chunks.add(
          "authorizations", update.getAuthorizations(), PolicyUpdateRecord::setAuthorizations);
      chunks.add(
          "authorizationDeletes",
          update.getAuthorizationDeletes(),
          PolicyUpdateRecord::setAuthorizationDeletes);
      chunks.add(
          "membershipDeletes",
          update.getMembershipDeletes(),
          PolicyUpdateRecord::setMembershipDeletes);
      chunks.add("deletes", update.getDeletes(), PolicyUpdateRecord::setDeletes);
      return Either.right(chunks.finish());
    } catch (final CannotSplitException e) {
      return Either.left(e.reason);
    }
  }

  /** Fills the chunks of one update, one after the other. */
  private final class ChunkWriter {

    private final PolicyUpdateRecord update;
    private final List<PolicyUpdateRecord> chunks = new ArrayList<>();

    /** A chunk without entries, to measure the size of one entry. */
    private final PolicyUpdateRecord probe;

    private final int probeSize;

    private PolicyUpdateRecord chunk;

    /** What the entries of the current chunk cost together. */
    private int chunkCost;

    private ChunkWriter(final PolicyUpdateRecord update) {
      this.update = update;
      probe = emptyChunk();
      probeSize = probe.getLength();
      chunk = emptyChunk();
    }

    /**
     * Adds the entries of one section to the current chunk, and starts a new chunk whenever the
     * next entry no longer fits into the budget.
     *
     * @param section the name of the section, for the error message
     * @param entries the entries of the section, in apply order
     * @param setter sets the section of a chunk to the given entries
     */
    private <T> void add(
        final String section,
        final List<T> entries,
        final BiConsumer<PolicyUpdateRecord, List<T>> setter) {
      // the entries of this section in the current chunk; earlier sections are already set on it
      var chunkEntries = new ArrayList<T>();
      for (final T entry : entries) {
        final int cost = sizeOf(entry, setter) + COMMAND_OVERHEAD;
        if (cost > chunkBudget) {
          throw new CannotSplitException(
              "Expected every entry of policy change set of policy '%s' to fit into a chunk budget of %d bytes, but an entry of section %s costs %d bytes"
                  .formatted(update.getPolicyId(), chunkBudget, section, cost));
        }
        // the chunk is full: close it with this section's entries so far, and continue the section
        // in a new chunk
        if (chunkCost + cost > chunkBudget) {
          setter.accept(chunk, chunkEntries);
          chunks.add(chunk);
          chunk = emptyChunk();
          chunkCost = 0;
          chunkEntries = new ArrayList<>();
        }
        chunkEntries.add(entry);
        chunkCost += cost;
      }
      // the chunk stays open, so that the next section can fill up the rest of it
      setter.accept(chunk, chunkEntries);
    }

    /** The chunks in index order, at least one, each knowing its index and the chunk count. */
    private List<PolicyUpdateRecord> finish() {
      chunks.add(chunk);
      for (int index = 0; index < chunks.size(); index++) {
        chunks.get(index).setChunkIndex(index).setChunkCount(chunks.size());
      }
      return chunks;
    }

    /** How many bytes the entry adds to a chunk. */
    private <T> int sizeOf(final T entry, final BiConsumer<PolicyUpdateRecord, List<T>> setter) {
      setter.accept(probe, List.of(entry));
      final int size = probe.getLength() - probeSize;
      setter.accept(probe, List.of());
      return size;
    }

    private PolicyUpdateRecord emptyChunk() {
      return new PolicyUpdateRecord()
          .setPolicyId(update.getPolicyId())
          .setPolicyVersion(update.getPolicyVersion())
          .setBasePolicyVersion(update.getBasePolicyVersion())
          .setSeqNo(update.getSeqNo())
          .setUpdateId(update.getUpdateId());
    }
  }

  /** Why the change set cannot be split into chunks within the budget. */
  private static final class CannotSplitException extends RuntimeException {
    private final String reason;

    private CannotSplitException(final String reason) {
      super(reason, null, false, false);
      this.reason = reason;
    }
  }
}
