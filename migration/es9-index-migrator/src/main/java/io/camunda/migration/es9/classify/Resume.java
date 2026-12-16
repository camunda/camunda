/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.classify;

import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.model.TmpCopy;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * What a run does with an index that an earlier run may have left half done
 *
 * @param holdReason why a human is needed, set exactly when the step is {@link Step#HOLD}
 */
@NullMarked
public record Resume(Step step, @Nullable ReasonCode holdReason) {

  public Resume(final Step step) {
    this(step, null);
  }

  /** What a HOLD of the reason says about the source and its temporary copy. */
  public static String holdDetail(
      final ReasonCode reason, final String source, final String tmpName) {
    return switch (reason) {
      case UNRECOVERABLE_SWAP -> source + " is missing next to its copy " + tmpName;
      case SWAP_CONFLICT -> source + " changed since its copy " + tmpName;
      default -> source + " is a new non-empty index next to its copy " + tmpName;
    };
  }

  public static Resume start() {
    return step(Step.START);
  }

  public static Resume step(final Step step) {
    return new Resume(step);
  }

  private static Resume hold(final ReasonCode reason) {
    return new Resume(Step.HOLD, reason);
  }

  /**
   * @param marker the marker of the copy, null when it has none or none that is readable
   * @param copyExists whether the temporary copy exists
   * @param source what exists under the source's name
   */
  public static Resume of(
      final TmpCopy.@Nullable Marker marker,
      final boolean copyExists,
      final TmpCopy.Source source) {
    if (!copyExists) {
      return withoutCopy(source);
    }
    if (marker == null) {
      // not ours to continue, and it is no reason for a HOLD
      return step(Step.DELETE_COPY);
    }
    return marker.swapStarted() ? swapStarted(source) : swapNotStarted(marker, source);
  }

  private static Resume withoutCopy(final TmpCopy.Source source) {
    if (source.exists() && source.pre8()) {
      return start();
    }
    return step(source.exists() && source.cloneOfTheCopy() ? Step.STRIP_MARKER : Step.DONE);
  }

  private static Resume swapStarted(final TmpCopy.Source source) {
    if (!source.exists()) {
      return step(Step.ROLL_FORWARD);
    }
    if (source.pre8()) {
      return source.changedSinceBaselines()
          ? hold(ReasonCode.SWAP_CONFLICT)
          : step(Step.SWAP_IF_UNCHANGED);
    }
    if (source.cloneOfTheCopy()) {
      return step(Step.FINISH_CLONE);
    }
    return source.nonEmpty()
        ? hold(ReasonCode.FRESH_NONEMPTY_INDEX)
        : step(Step.DELETE_SOURCE_THEN_ROLL_FORWARD);
  }

  private static Resume swapNotStarted(final TmpCopy.Marker marker, final TmpCopy.Source source) {
    if (!source.exists()) {
      // someone else deleted it: never resurrect it from a copy that may be partial
      return hold(ReasonCode.UNRECOVERABLE_SWAP);
    }
    if (source.pre8()) {
      return step(marker.copyComplete() ? Step.CONTINUE_AFTER_COPY : Step.CONTINUE_REINDEX);
    }
    // a present ES 8 index is never overwritten by a copy that did not reach the swap
    return step(Step.DELETE_COPY);
  }

  public enum Step {
    /** The source is an old index and no copy exists: copy it from the beginning. */
    START,
    /** Nothing is left to do for the index. */
    DONE,
    /** The clone is done and the copy is deleted: remove the marker from the source. */
    STRIP_MARKER,
    /** The copy is not complete: wait for its reindex task or rerun it, then verify. */
    CONTINUE_REINDEX,
    /** The copy is complete but the swap has not started: check the source is unchanged. */
    CONTINUE_AFTER_COPY,
    /** The swap started and the old source is still there: both checks decide swap or HOLD. */
    SWAP_IF_UNCHANGED,
    /** The source is our clone: wait for it, do the post-steps, delete the copy. */
    FINISH_CLONE,
    /** The source is gone and the copy is the only one: clone it. */
    ROLL_FORWARD,
    /** An empty new index took the source's place: delete it, then clone. */
    DELETE_SOURCE_THEN_ROLL_FORWARD,
    /** The copy is not to be continued: delete it, then decide again. */
    DELETE_COPY,
    /** A human is needed, see {@link Resume#holdReason()}. */
    HOLD
  }
}
