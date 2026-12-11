/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.log.RetryingObjectReader.FooterOutcome;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentLevel;
import io.camunda.zeebe.backup.segment.IndexRange;
import io.camunda.zeebe.backup.segment.LogId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forward-only listing of one history's {@code .seg} objects of one log, starting at the first
 * object that can hold a given index, which selects the object to read for each next index.
 *
 * <p>Holds at most one listed page plus the footers of up to {@value
 * RetryingObjectReader#MAX_PARALLEL_FOOTER_FETCHES} objects ahead of the current object, and, if it
 * tracks where the last run of indices starts, while examining the objects after a gap, one index
 * range per further gap between them, so memory does not grow with the number of objects in the
 * history unless that is tracked. Keys that are not canonical segment keys of this log and history
 * are ignored. Selection does not depend on how keys are split into pages.
 *
 * <p>When the footer of an object is needed, a listing that reads ahead also reads the footers of
 * the following listed objects ending by the index the caller selects up to in parallel, at most
 * {@value RetryingObjectReader#MAX_PARALLEL_FOOTER_FETCHES} at a time. Only the footers of examined
 * objects are waited for, so a selection never depends on reading objects it does not examine. A
 * caller that may stop before the index it selects up to, such as one streaming up to a position,
 * reads no footers ahead, as it cannot tell which of them will be examined. {@link #close()}
 * cancels the footer reads read ahead that have not started yet.
 */
final class SegmentListing implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(SegmentListing.class);

  /** The greatest random suffix, so a key built with it sorts after every key of its index. */
  private static final String MAX_RAND = "ffffffffffff";

  private final RetryingObjectReader reader;
  private final LogId logId;
  private final UUID historyId;
  private final String prefix;
  private final int pageSize;
  private final long untilIndex;
  private final boolean readAhead;
  private final boolean trackLastRun;
  private final ArrayDeque<Listed> listed = new ArrayDeque<>();
  private final Map<String, CompletableFuture<FooterOutcome>> probedFooters = new HashMap<>();

  /** Footer reads started and not known to be done, including ones no longer needed. */
  private final List<CompletableFuture<FooterOutcome>> footerReads = new ArrayList<>();

  private @Nullable String lastExaminedKey;
  private boolean exhausted;
  private boolean candidateVanished;
  private @Nullable BackupLogException firstInvalid;

  /**
   * Creates a listing that reads footers ahead if {@code readAhead}, and that tells where the last
   * run of indices through {@code untilIndex} starts when a selection misses if {@code
   * trackLastRun}, holding one index range per gap among the objects examined after the miss.
   */
  SegmentListing(
      final RetryingObjectReader reader,
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long untilIndex,
      final int pageSize,
      final boolean readAhead,
      final boolean trackLastRun) {
    this.reader = reader;
    this.logId = logId;
    this.historyId = historyId;
    this.untilIndex = untilIndex;
    this.readAhead = readAhead;
    this.trackLastRun = trackLastRun;
    this.pageSize = pageSize;
    prefix = logId.segmentsPrefix(historyId);
    lastExaminedKey = startAfter(logId, historyId, fromIndex);
  }

  /**
   * The exclusive listing cursor right before the first object that can hold {@code index}: the
   * greatest possible key of an object ending at {@code index - 1}, or {@code null} for index 1.
   */
  static @Nullable String startAfter(final LogId logId, final UUID historyId, final long index) {
    return index > 1 ? new BackupSegmentKey(logId, historyId, index - 1, MAX_RAND).key() : null;
  }

  /** Returns the canonical segment keys of this log and history on {@code page}, in order. */
  static List<Listed> matching(
      final List<StoredObject> page, final LogId logId, final UUID historyId) {
    final List<Listed> matching = new ArrayList<>(page.size());
    for (final StoredObject object : page) {
      BackupSegmentKey.tryParse(object.key())
          .filter(key -> key.logId().equals(logId) && key.historyId().equals(historyId))
          .ifPresent(key -> matching.add(new Listed(key, object)));
    }
    return matching;
  }

  /**
   * Selects the object to read for {@code index}: among objects whose footer covers {@code index}
   * and that {@code check} accepts, those of the lowest last index that has any, preferring {@link
   * BackupSegmentLevel#ROLLUP} and then the smallest key. Objects ending before {@code index} are
   * skipped; objects listed after the selected last index are kept for the next selection. Only
   * objects preferred over the one selected so far, or starting before the next available object,
   * are checked, so the check may read from the store.
   *
   * <p>When the objects ending at the lowest last index do not cover {@code index}, for example
   * because a broker object was replaced by a wider rollup, later objects are examined until one
   * covers it or the listing ends. If none does and a listed object was deleted before its footer
   * was read or while it was checked, the objects from {@code index} on are listed once more, since
   * the rollup that replaced it may have been published after it was listed.
   *
   * <p>An examined object that is too short for a footer, has a corrupt footer, or has a footer not
   * matching its key, or that {@code check} finds invalid, is logged and ignored, so only a lack of
   * valid objects fails the selection; {@link Selection.Missing} then tells why the first of them
   * was ignored, and, if this listing tracks it, where the last run of indices through the index
   * this listing selects up to starts that the other examined objects cover, so a caller looking
   * for that run can skip every earlier gap at once. A footer that cannot be read fails the
   * selection.
   */
  Selection select(final long index, final Function<Probed, CandidateCheck> check) {
    final var selection = selectListed(index, check);
    if (selection instanceof Selection.Missing && candidateVanished) {
      listed.clear();
      cancelFooterReads();
      probedFooters.clear();
      lastExaminedKey = startAfter(logId, historyId, index);
      exhausted = false;
      return selectListed(index, check);
    }
    return selection;
  }

  /** Cancels the footer reads read ahead that have not started yet. */
  @Override
  public void close() {
    cancelFooterReads();
  }

  private void cancelFooterReads() {
    // a cancelled read that has not started never reaches the store
    footerReads.forEach(footerRead -> footerRead.cancel(true));
    footerReads.clear();
  }

  private Selection selectListed(final long index, final Function<Probed, CandidateCheck> check) {
    candidateVanished = false;
    firstInvalid = null;
    Probed selected = null;
    Probed nextAvailable = null;
    final var laterRuns = new RunsThrough(untilIndex, trackLastRun);
    for (Listed next; (next = peek()) != null; ) {
      final long lastIndex = next.key().lastIndex();
      if (lastIndex < index) {
        poll();
        continue;
      }
      if (selected != null && lastIndex != selected.key().lastIndex()) {
        break;
      }
      final var outcome = probe(next);
      poll();
      final Probed candidate;
      try {
        final var footer = outcome.footer();
        if (footer.isEmpty()) {
          candidateVanished = true;
          continue;
        }
        candidate =
            new Probed(
                next.key(), next.object(), requireMatchingFooter(next, footer.get(), historyId));
      } catch (final BackupLogException e) {
        // a failed read says nothing about the object, so it is never skipped
        if (outcome instanceof FooterOutcome.Failed) {
          throw e;
        }
        LOG.warn("Ignoring invalid segment {} of history {}", next.object().key(), historyId, e);
        ignoreInvalid(e);
        continue;
      }
      final long first = candidate.footer().indices().first();
      if (first <= index) {
        if ((selected == null || candidate.isPreferredOver(selected))
            && accepts(check, candidate)) {
          selected = candidate;
        }
      } else if (selected == null) {
        if (nextAvailable == null || first < nextAvailable.footer().indices().first()) {
          if (accepts(check, candidate)) {
            nextAvailable = candidate;
            laterRuns.add(candidate.footer().indices());
          }
        } else {
          laterRuns.add(candidate.footer().indices());
        }
      }
    }
    return selected != null
        ? new Selection.Found(selected)
        : new Selection.Missing(nextAvailable, firstInvalid, laterRuns.lastRunFrom());
  }

  private boolean accepts(final Function<Probed, CandidateCheck> check, final Probed candidate) {
    return switch (check.apply(candidate)) {
      case CandidateCheck.Accepted ignored -> true;
      case CandidateCheck.Rejected ignored -> false;
      case CandidateCheck.Invalid invalid -> {
        ignoreInvalid(invalid.error());
        yield false;
      }
      case CandidateCheck.Vanished ignored -> {
        candidateVanished = true;
        yield false;
      }
    };
  }

  private void ignoreInvalid(final BackupLogException error) {
    if (firstInvalid == null) {
      firstInvalid = error;
    }
  }

  /** Returns {@code footer} if it matches the history and last index of {@code listed}'s key. */
  static BackupSegmentFooter requireMatchingFooter(
      final Listed listed, final BackupSegmentFooter footer, final UUID historyId) {
    if (!footer.historyId().equals(historyId)
        || footer.indices().last() != listed.key().lastIndex()) {
      throw new BackupLogException(
          "Segment %s has a footer for history %s ending at index %d, which does not match its key"
              .formatted(listed.object().key(), footer.historyId(), footer.indices().last()));
    }
    return footer;
  }

  private @Nullable Listed peek() {
    while (listed.isEmpty() && !exhausted) {
      loadPage();
    }
    return listed.peekFirst();
  }

  private void poll() {
    final var removed = listed.pollFirst();
    if (removed != null) {
      final var footerRead = probedFooters.remove(removed.object().key());
      if (footerRead != null) {
        // read ahead for an object skipped without examining it
        footerRead.cancel(true);
      }
    }
  }

  /**
   * Returns the footer outcome of {@code first}, which heads the listed objects. If its footer was
   * not read ahead, starts reading it together with, if this listing reads ahead, the footers of
   * the following objects ending by {@code untilIndex}, while fewer than {@value
   * RetryingObjectReader#MAX_PARALLEL_FOOTER_FETCHES} reads run, and waits for the first only.
   */
  private FooterOutcome probe(final Listed first) {
    final var readAhead = probedFooters.get(first.object().key());
    final var footer = readAhead != null ? readAhead : startFooterReads(first);
    return reader.await(footer, footerReads);
  }

  private CompletableFuture<FooterOutcome> startFooterReads(final Listed first) {
    final var firstRead = startFooterRead(first);
    footerReads.removeIf(CompletableFuture::isDone);
    if (!readAhead) {
      // reads ahead may be of objects never examined, yet hold the only store permit or block a
      // direct executor
      return firstRead;
    }
    for (final Listed next : listed) {
      if (footerReads.size() >= RetryingObjectReader.MAX_PARALLEL_FOOTER_FETCHES
          || next.key().lastIndex() > untilIndex) {
        break;
      }
      if (!probedFooters.containsKey(next.object().key())) {
        startFooterRead(next);
      }
    }
    return firstRead;
  }

  private CompletableFuture<FooterOutcome> startFooterRead(final Listed segment) {
    final var footerRead = reader.startFooterRead(segment.object());
    probedFooters.put(segment.object().key(), footerRead);
    footerReads.add(footerRead);
    return footerRead;
  }

  private void loadPage() {
    final var page = reader.list(prefix, lastExaminedKey, pageSize);
    if (page.isEmpty()) {
      exhausted = true;
      return;
    }
    listed.addAll(matching(page, logId, historyId));
    lastExaminedKey = page.getLast().key();
    exhausted = page.size() < pageSize;
  }

  /** Whether {@link #select} may select an examined object. */
  sealed interface CandidateCheck {

    enum Accepted implements CandidateCheck {
      INSTANCE
    }

    /** The object is valid, but not suitable for the selection. */
    enum Rejected implements CandidateCheck {
      INSTANCE
    }

    /** The object is corrupt or belongs to another log, as {@code error} tells. */
    record Invalid(BackupLogException error) implements CandidateCheck {}

    /** The object was deleted, so a rollup replacing it may not be listed yet. */
    enum Vanished implements CandidateCheck {
      INSTANCE
    }
  }

  /** A listed canonical segment key of this log and history. */
  record Listed(BackupSegmentKey key, StoredObject object) {}

  /** A listed segment whose footer was read and matches its key. */
  record Probed(BackupSegmentKey key, StoredObject object, BackupSegmentFooter footer) {

    boolean isRollup() {
      return BackupSegmentLevel.ROLLUP.equals(footer.level());
    }

    boolean isPreferredOver(final Probed other) {
      if (isRollup() != other.isRollup()) {
        return isRollup();
      }
      return object.key().compareTo(other.object().key()) < 0;
    }
  }

  /** The outcome of {@link #select(long, Function)}. */
  sealed interface Selection {

    /** The object to read for the requested index. */
    record Found(Probed segment) implements Selection {}

    /**
     * No listed object covers the requested index; {@code nextAvailable} is the accepted later
     * object starting at the lowest index, if any, and {@code firstInvalid} tells why the first
     * invalid object examined was ignored, if any. {@code lastRunFrom} is the first index of the
     * run through the index the listing selects up to that the footers of the later objects not
     * found invalid cover without a gap, or that index plus one if they do not cover it or the
     * listing does not track it; objects not checked yet may still be found invalid when selecting
     * from there.
     */
    record Missing(
        @Nullable Probed nextAvailable, @Nullable BackupLogException firstInvalid, long lastRunFrom)
        implements Selection {}
  }

  /**
   * Merges index ranges, added in order of their last index, into runs without a gap, to tell where
   * the run through {@code untilIndex} starts. Holds one range per gap between the ranges added if
   * {@code tracking}, and none otherwise.
   */
  private static final class RunsThrough {

    private final long untilIndex;
    private final boolean tracking;
    private final ArrayDeque<IndexRange> runs = new ArrayDeque<>();

    private RunsThrough(final long untilIndex, final boolean tracking) {
      this.untilIndex = untilIndex;
      this.tracking = tracking;
    }

    /** Adds {@code indices}, which ends at or after every range added before. */
    void add(final IndexRange indices) {
      if (!tracking || indices.first() > untilIndex) {
        return;
      }
      long first = indices.first();
      long last = indices.last();
      for (IndexRange latest; (latest = runs.peekLast()) != null && latest.last() >= first - 1; ) {
        runs.pollLast();
        first = Math.min(first, latest.first());
        last = Math.max(last, latest.last());
      }
      runs.addLast(new IndexRange(first, last));
    }

    /** The first index of the run holding {@code untilIndex}, or {@code untilIndex + 1}. */
    long lastRunFrom() {
      final var latest = runs.peekLast();
      return latest != null && latest.last() >= untilIndex ? latest.first() : untilIndex + 1;
    }
  }
}
