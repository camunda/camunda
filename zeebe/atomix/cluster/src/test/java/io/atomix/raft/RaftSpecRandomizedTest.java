/*
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.atomix.raft;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.roles.RaftRole;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Checks the properties of Figure 3 of the Raft paper after every step of random executions. */
final class RaftSpecRandomizedTest {

  private static final int RUNS = env("RAFT_SPEC_RUNS", 120);
  private static final int STEPS = env("RAFT_SPEC_STEPS", 3000);

  private static final Map<Integer, AtomicLong> TIME = new ConcurrentHashMap<>();
  @TempDir private Path root;

  private static int env(final String name, final int defaultValue) {
    final var value = System.getenv(name);
    return value == null ? defaultValue : Integer.parseInt(value);
  }

  @ParameterizedTest
  @CsvSource({
    // nodes, crashes, snapshots, duplicated and reordered messages, flush failures
    "3,false,false,false,false",
    "3,true,true,false,false",
    "5,true,true,false,false",
    "3,true,true,true,false",
    "5,true,true,true,false",
    "3,true,true,false,true",
  })
  void figure3PropertiesHold(
      final int nodes,
      final boolean crashes,
      final boolean snapshots,
      final boolean unorderedNetwork,
      final boolean flushFailures) {
    final var violations = new ConcurrentHashMap<String, List<String>>();
    final var stats = new Stats();
    final var pool = new java.util.concurrent.ForkJoinPool(6);
    pool.submit(
            () ->
                LongStream.range(0, RUNS)
                    .parallel()
                    .forEach(
                        seed -> {
                          final var name = nodes + "-" + seed + "-" + System.nanoTime();
                          try {
                            final var directory = Files.createDirectory(root.resolve(name));
                            new Run(
                                    directory,
                                    seed,
                                    nodes,
                                    crashes,
                                    snapshots,
                                    unorderedNetwork,
                                    flushFailures,
                                    stats)
                                .run();
                          } catch (final Violation v) {
                            violations
                                .computeIfAbsent(v.property, k -> new ArrayList<>())
                                .add("seed " + seed + ": " + v.getMessage());
                          } catch (final Throwable t) {
                            Throwable cause = t;
                            while (cause.getCause() != null) {
                              cause = cause.getCause();
                            }
                            violations
                                .computeIfAbsent("UNCAUGHT", k -> new ArrayList<>())
                                .add(
                                    "seed "
                                        + seed
                                        + ": "
                                        + cause.toString().replace('\n', ' ')
                                        + " at "
                                        + java.util.Arrays.stream(t.getStackTrace())
                                            .limit(8)
                                            .toList()
                                        + " / "
                                        + java.util.Arrays.stream(cause.getStackTrace())
                                            .limit(12)
                                            .toList());
                          }
                        }))
        .join();
    pool.shutdown();
    System.out.printf(
        "PROBE random nodes=%d crash=%s snapshot=%s unordered=%s flushFail=%s runs=%d steps=%d %s%n",
        nodes, crashes, snapshots, unorderedNetwork, flushFailures, RUNS, STEPS, stats);
    System.out.println(
        "PROBE time "
            + TIME.entrySet().stream()
                .filter(e -> e.getValue().get() > 1_000_000_000L)
                .map(e -> e.getKey() + "=" + e.getValue().get() / 1_000_000 + "ms")
                .toList());
    violations.forEach(
        (k, v) -> System.out.printf("PROBE   %s x%d e.g. %s%n", k, v.size(), v.getFirst()));
    Assertions.assertThat(violations).isEmpty();
  }

  private static final class Stats {
    private final AtomicInteger leaders = new AtomicInteger();
    private final AtomicLong committed = new AtomicLong();
    private final AtomicInteger crashes = new AtomicInteger();
    private final AtomicInteger installs = new AtomicInteger();
    private final AtomicLong appended = new AtomicLong();

    @Override
    public String toString() {
      return "leadersElected=%s highestIndexes=%s committedEntries=%s crashes=%s installRequests=%s"
          .formatted(leaders, appended, committed, crashes, installs);
    }
  }

  private static final class Violation extends RuntimeException {
    private final String property;

    Violation(final String property, final String message) {
      super(message);
      this.property = property;
    }
  }

  private record Entry(long term, long checksum) {}

  private static final class Run {
    private final Random random;
    private final ControllableRaftContexts raft;
    private final List<MemberId> members;
    private final List<Runnable> operations = new ArrayList<>();
    private final Stats stats;
    private final long seed;
    private MemberId member;
    private long maxIndex;

    private final Map<Long, MemberId> leaderOfTerm = new HashMap<>();
    private final TreeMap<Long, Entry> committed = new TreeMap<>();
    // the term in which an entry was first seen committed; only leaders of later terms must have it
    private final Map<Long, Long> committedInTerm = new HashMap<>();
    private final Map<MemberId, Long> checkedCommit = new HashMap<>();
    private final Map<MemberId, Long> termOf = new HashMap<>();
    private final Map<MemberId, RaftRole> leaderRole = new HashMap<>();
    private final Map<MemberId, TreeMap<Long, Entry>> leaderLog = new HashMap<>();
    private final Map<MemberId, Long> snapshotOf = new HashMap<>();
    private final Map<String, MemberId> votes = new HashMap<>();

    Run(
        final Path directory,
        final long seed,
        final int nodes,
        final boolean crashes,
        final boolean snapshots,
        final boolean unordered,
        final boolean flushFailures,
        final Stats stats)
        throws Exception {
      this.stats = stats;
      this.seed = seed;
      random = new Random(seed);
      raft =
          new ControllableRaftContexts(
              nodes,
              config -> {
                config.setPreferSnapshotReplicationThreshold(5);
                config.setMaxQuorumResponseTimeout(Duration.ofMillis(1));
              });
      raft.setup(directory, new Random(seed));
      members = IntStream.range(0, nodes).mapToObj(i -> MemberId.from("" + i)).toList();
      add(10, () -> raft.runNextTask(member));
      add(10, () -> raft.runUntilDone(member));
      add(20, () -> raft.processNextMessage(member));
      add(8, () -> raft.tickHeartbeatTimeout(member));
      add(1, () -> raft.tickElectionTimeout(member));
      add(
          12,
          () ->
              members.stream()
                  .filter(m -> raft.getRaftContext(m).getRole() == Role.LEADER)
                  .forEach(m -> raft.clientAppend(m)));
      add(
          30,
          () -> {
            // a period without failures
            for (int i = 0; i < 4; i++) {
              raft.tickHeartbeatTimeout();
              raft.processAllMessage();
              raft.runUntilDone();
              raft.processAllMessage();
              raft.runUntilDone();
            }
          });
      add(3, () -> raft.getServerProtocol(member).dropNextMessage());
      add(1, () -> raft.transferLeadershipTo(member));
      add(1, () -> raft.getServerProtocol(member).breakLinkTo(other()));
      add(3, () -> members.forEach(m -> raft.getServerProtocol(member).repairLinkTo(m)));
      if (snapshots) {
        add(2, () -> raft.snapshotAndCompact(member));
        add(1, this::fallBehind);
      }
      if (crashes) {
        add(1, this::crash);
      }
      if (unordered) {
        add(4, () -> raft.getServerProtocol(member).duplicateNextMessage());
        add(4, () -> raft.getServerProtocol(member).delayNextMessage());
      }
      if (flushFailures) {
        add(2, () -> raft.failNextFlush(member));
      }
    }

    private void add(final int weight, final Runnable operation) {
      IntStream.range(0, weight).forEach(i -> operations.add(operation));
    }

    private MemberId other() {
      return members.get(random.nextInt(members.size()));
    }

    /** The others go on without the member and compact their logs, so that it needs a snapshot. */
    private void fallBehind() {
      final var behind = member;
      members.forEach(
          m -> {
            raft.getServerProtocol(behind).breakLinkTo(m);
            raft.getServerProtocol(m).breakLinkTo(behind);
          });
      for (int i = 0; i < 30; i++) {
        members.stream()
            .filter(m -> raft.getRaftContext(m).getRole() == Role.LEADER)
            .forEach(raft::clientAppend);
        raft.tickHeartbeatTimeout();
        raft.processAllMessage();
        raft.runUntilDone();
      }
      members.stream().filter(m -> !m.equals(behind)).forEach(raft::snapshotAndCompact);
      raft.runUntilDone();
      members.forEach(
          m -> {
            raft.getServerProtocol(behind).repairLinkTo(m);
            raft.getServerProtocol(m).repairLinkTo(behind);
          });
    }

    private void crash() {
      stats.installs.addAndGet(raft.getServerProtocol(member).getReceivedInstallRequests());
      final var before = raft.getRaftContext(member);
      final long term = before.getTerm();
      raft.crash(member, data -> {});
      stats.crashes.incrementAndGet();
      checkedCommit.remove(member);
      leaderRole.remove(member);
      if (raft.getRaftContext(member).getTerm() < term) {
        throw new Violation("DURABLE_TERM", member + " lost its term " + term);
      }
    }

    void run() throws Exception {
      try {
        for (int step = 0; step < STEPS; step++) {
          member = other();
          final int op = random.nextInt(operations.size());
          final long t0 = System.nanoTime();
          final var self = Thread.currentThread();
          final int currentStep = step;
          final var watchdog =
              Thread.ofVirtual()
                  .start(
                      () -> {
                        try {
                          Thread.sleep(120_000);
                          final var sb =
                              new StringBuilder(
                                  "seed="
                                      + seed
                                      + " nodes="
                                      + members.size()
                                      + " op="
                                      + op
                                      + " step="
                                      + currentStep
                                      + "\n");
                          for (final var f : self.getStackTrace()) {
                            sb.append("  ").append(f).append('\n');
                          }
                          Files.writeString(
                              Path.of(
                                  System.getProperty("java.io.tmpdir"),
                                  "raft-spec-hang-"
                                      + seed
                                      + "-"
                                      + members.size()
                                      + "-"
                                      + System.nanoTime()
                                      + ".txt"),
                              sb.toString());
                        } catch (final Exception ignored) {
                        }
                      });
          operations.get(op).run();
          watchdog.interrupt();
          maxIndex =
              Math.max(
                  maxIndex,
                  members.stream()
                      .mapToLong(m -> raft.getRaftContext(m).getLog().getLastIndex())
                      .max()
                      .orElse(0));
          TIME.computeIfAbsent(op, k -> new AtomicLong()).addAndGet(System.nanoTime() - t0);
          for (final var m : members) {
            check(m);
          }
          if (step % 50 == 0) {
            checkLogMatching();
          }
        }
        stats.committed.addAndGet(committed.size());
        stats.appended.addAndGet(maxIndex);
        members.forEach(
            m -> stats.installs.addAndGet(raft.getServerProtocol(m).getReceivedInstallRequests()));
      } finally {
        raft.shutdown();
      }
    }

    private void check(final MemberId id) {
      final var context = raft.getRaftContext(id);
      final long term = context.getTerm();
      if (termOf.getOrDefault(id, 0L) > term) {
        throw new Violation("TERM_MONOTONIC", id + " " + termOf.get(id) + "->" + term);
      }
      termOf.put(id, term);
      final var vote = context.getLastVotedFor();
      if (vote != null) {
        final var known = votes.putIfAbsent(id + "/" + term, vote);
        if (known != null && !known.equals(vote)) {
          throw new Violation("ONE_VOTE_PER_TERM", id + " voted " + known + " and " + vote);
        }
      }
      if (snapshotOf.getOrDefault(id, 0L) < context.getCurrentSnapshotIndex()) {
        snapshotOf.put(id, context.getCurrentSnapshotIndex());
      }

      // Leader Completeness and State Machine Safety: what one member commits, no other member
      // commits differently
      final long commit = context.getCommitIndex();
      final long from = checkedCommit.getOrDefault(id, 0L);
      if (commit < from) {
        throw new Violation("COMMIT_MONOTONIC", id + " " + from + "->" + commit);
      }
      if (commit > from) {
        read(context, from + 1, commit)
            .forEach(
                (index, entry) -> {
                  final var known = committed.putIfAbsent(index, entry);
                  if (known == null) {
                    committedInTerm.put(index, context.getTerm());
                    checkDurable(index, entry);
                  } else if (!known.equals(entry)) {
                    throw new Violation(
                        "STATE_MACHINE_SAFETY",
                        "index %d is %s, on %s %s".formatted(index, known, id, entry));
                  }
                });
        checkedCommit.put(id, commit);
      }

      if (context.getRole() == Role.LEADER) {
        final var known = leaderOfTerm.putIfAbsent(term, id);
        if (known != null && !known.equals(id)) {
          throw new Violation("ELECTION_SAFETY", known + " and " + id + " lead term " + term);
        }
        final var role = context.getRaftRole();
        if (leaderRole.put(id, role) != role) {
          stats.leaders.incrementAndGet();
          final var log = read(context, 1, Long.MAX_VALUE);
          committed.forEach(
              (index, entry) -> {
                if (committedInTerm.get(index) < term
                    && index > context.getCurrentSnapshotIndex()
                    && !entry.equals(log.get(index))) {
                  throw new Violation(
                      "LEADER_COMPLETENESS",
                      "leader %s of term %d has %s and not the committed %s at %d"
                          .formatted(id, term, log.get(index), entry, index));
                }
              });
          leaderLog.put(id, log);
        } else {
          final var log = leaderLog.get(id);
          final long last = log.isEmpty() ? 0 : log.lastKey();
          final long lastNow = context.getLog().getLastIndex();
          if (lastNow < last) {
            throw new Violation("LEADER_APPEND_ONLY", id + " " + last + "->" + lastNow);
          }
          if (lastNow > last) {
            log.putAll(read(context, last, lastNow));
          }
        }
      } else {
        leaderRole.remove(id);
      }
    }

    /** At the first commit of an entry, a majority has it on disk: in the log or in a snapshot. */
    private void checkDurable(final long index, final Entry entry) {
      int durable = 0;
      for (final var id : members) {
        final var context = raft.getRaftContext(id);
        if (context.getCurrentSnapshotIndex() >= index
            || (context.getMetaStore().hasLastFlushedIndex()
                && context.getMetaStore().loadLastFlushedIndex() >= index
                && entry.equals(read(context, index, index).get(index)))) {
          durable++;
        }
      }
      if (durable <= members.size() / 2) {
        throw new Violation(
            "DURABLE_QUORUM", "index %d is committed, durable on %d".formatted(index, durable));
      }
    }

    private void checkLogMatching() {
      final var logs = new ArrayList<TreeMap<Long, Entry>>();
      members.forEach(m -> logs.add(read(raft.getRaftContext(m), 1, Long.MAX_VALUE)));
      for (int a = 0; a < logs.size(); a++) {
        for (int b = a + 1; b < logs.size(); b++) {
          boolean same = false;
          for (final var index : logs.get(a).descendingKeySet()) {
            final var left = logs.get(a).get(index);
            final var right = logs.get(b).get(index);
            if (right == null) {
              if (same) {
                break; // compacted
              }
              continue;
            }
            same |= left.term() == right.term();
            if (same && !left.equals(right)) {
              throw new Violation("LOG_MATCHING", "%d: %s and %s".formatted(index, left, right));
            }
          }
        }
      }
    }

    private static TreeMap<Long, Entry> read(
        final RaftContext context, final long from, final long to) {
      final var entries = new TreeMap<Long, Entry>();
      try (final var reader = context.getLog().openUncommittedReader()) {
        reader.seek(from);
        while (reader.hasNext()) {
          final var entry = reader.next();
          if (entry.index() > to) {
            break;
          }
          if (entry.index() >= from) {
            entries.put(
                entry.index(), new Entry(entry.term(), entry.getPersistedRaftRecord().checksum()));
          }
        }
      }
      return entries;
    }
  }
}
