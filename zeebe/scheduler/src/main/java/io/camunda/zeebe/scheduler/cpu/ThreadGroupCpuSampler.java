/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.cpu;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import com.sun.management.ThreadMXBean;
import io.camunda.zeebe.scheduler.CpuBudgetGate;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import org.agrona.collections.Long2LongHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Charges the CPU time of the threads of each registered {@link ThreadGroup}, and of its subgroups,
 * against a CPU budget, and closes the {@link CpuBudgetGate} of the group while it has debt. The
 * broker registers one group per physical tenant; registered groups must not be nested. Sampling a
 * group only accounts CPU time and updates the gate's state; it does not pause threads in the
 * group. Only code that explicitly checks the gate is paused, such as actor dispatch and {@link
 * io.camunda.zeebe.scheduler.CpuBudgetScheduledThreadPoolExecutor}. Threads that are only placed in
 * the group, such as Raft threads, are charged but never gated.
 *
 * <p>The budget of a sample is the time since the last sample times the quota of the group. CPU
 * time above the budget is kept as debt, up to what the group repays at its quota within the
 * maximum repay time; unused budget is not saved. Only CPU time used after registration is charged.
 * A thread whose CPU time cannot be read is charged nothing until it can be read again, from that
 * read on.
 *
 * <p>The sampler applies desired registrations after attribution. Neither publishing desired
 * registrations nor reading {@link #usage(String)} waits for a CPU read.
 */
public final class ThreadGroupCpuSampler implements AutoCloseable {

  private static final Logger LOG = LoggerFactory.getLogger(ThreadGroupCpuSampler.class);
  private static final long NO_CPU_TIME = -1;
  // a failed read drops the baseline: the next read must not charge the thread from zero
  private static final long UNREAD_CPU_TIME = -2;
  private static final int INITIAL_THREAD_CAPACITY = 64;
  private static final RegistrationSnapshot EMPTY = new RegistrationSnapshot(Map.of());

  private final Duration period;
  private final long maxRepayNanos;
  private final UnaryOperator<long[]> threadCpuNanos;
  private final LongSupplier nanoClock;
  private final ThreadGroup rootGroup = rootGroup();
  private final Logger sampleFailureLog = new ThrottledLogger(LOG, Duration.ofMinutes(1));
  private final Logger readFailureLog = new ThrottledLogger(LOG, Duration.ofMinutes(1));
  private final Map<String, Account> accounts = new ConcurrentHashMap<>();
  private volatile RegistrationSnapshot desiredRegistrations = EMPTY;
  private volatile boolean closed;

  @GuardedBy("this")
  private final Map<ThreadGroup, Account> accountsByGroup = new IdentityHashMap<>();

  @GuardedBy("this")
  private final List<Account> owners = new ArrayList<>();

  @GuardedBy("this")
  private Thread[] threads;

  @GuardedBy("this")
  private long[] ids = new long[0];

  @GuardedBy("this")
  private RegistrationSnapshot appliedRegistrations = EMPTY;

  @GuardedBy("this")
  private @Nullable ScheduledExecutorService executor;

  /**
   * @param maxRepayTime bounds the debt of a group, so that the group repays it within this time at
   *     its quota
   * @throws IllegalStateException if the JVM does not support or measure thread CPU time
   */
  public ThreadGroupCpuSampler(final Duration period, final Duration maxRepayTime) {
    this(
        period,
        maxRepayTime,
        cpuTimeSourceOf((ThreadMXBean) ManagementFactory.getThreadMXBean()),
        INITIAL_THREAD_CAPACITY,
        System::nanoTime);
  }

  /**
   * @param threadCpuNanos returns the CPU time of the threads with the given ids, in the same
   *     order, or a negative value for a thread whose CPU time cannot be read. It must not keep or
   *     modify the array.
   */
  @VisibleForTesting
  ThreadGroupCpuSampler(
      final Duration period,
      final Duration maxRepayTime,
      final UnaryOperator<long[]> threadCpuNanos,
      final int initialThreadCapacity,
      final LongSupplier nanoClock) {
    this.period = period;
    maxRepayNanos = maxRepayTime.toNanos();
    this.threadCpuNanos = threadCpuNanos;
    this.nanoClock = nanoClock;
    threads = new Thread[initialThreadCapacity];
  }

  /**
   * Publishes the complete desired registration set for the sampler to apply after attribution. A
   * single logical producer must serialize publications and stop publishing before closing the
   * sampler. Only the latest snapshot is kept: snapshots are not merged, and omitted IDs are
   * removed. Quota changes for the same group and generation preserve its baseline and debt.
   */
  public void publishRegistrations(final Map<String, Registration> desired) {
    if (closed) {
      return;
    }
    final var snapshot = Map.copyOf(desired);
    final Map<ThreadGroup, String> idsByGroup = new IdentityHashMap<>();
    snapshot.forEach(
        (id, registration) -> {
          if (idsByGroup.put(registration.target().group(), id) != null) {
            throw new IllegalArgumentException(
                "A thread group cannot be registered under multiple ids");
          }
        });
    desiredRegistrations = new RegistrationSnapshot(snapshot);
  }

  @GuardedBy("this")
  private void applyDesiredRegistrations() {
    final var snapshot = desiredRegistrations;
    if (closed || snapshot == appliedRegistrations) {
      return;
    }
    final var desired = snapshot.registrations();
    accounts.forEach(
        (id, account) -> {
          final var registration = desired.get(id);
          if (registration == null || !account.target.equals(registration.target())) {
            accounts.remove(id);
            accountsByGroup.remove(account.target.group());
            account.target.gate().setExhausted(false);
          }
        });

    final Map<String, Account> additions = new HashMap<>();
    desired.forEach(
        (id, registration) -> {
          final var account = accounts.get(id);
          if (account == null) {
            additions.put(id, new Account(registration));
          } else {
            account.update(registration);
          }
        });
    try {
      initialize(additions);
      appliedRegistrations = snapshot;
    } catch (final RuntimeException e) {
      sampleFailureLog.warn(
          "Failed to read the CPU baseline for new thread group registrations", e);
    }
  }

  private static void validateQuota(final ThreadGroup group, final double cpus) {
    if (!Double.isFinite(cpus) || cpus <= 0) {
      throw new IllegalArgumentException(
          "Cannot register thread group '%s' with a CPU quota of %s: the quota must be a positive number of CPUs"
              .formatted(group.getName(), cpus));
    }
  }

  @GuardedBy("this")
  private void initialize(final Map<String, Account> additions) {
    if (additions.isEmpty()) {
      return;
    }
    final Map<ThreadGroup, Account> groups = new IdentityHashMap<>();
    additions.values().forEach(account -> groups.put(account.target.group(), account));
    final long readNanos = readCpuNanos(groups);
    for (final var entry : additions.entrySet()) {
      final var account = entry.getValue();
      account.startFrom(readNanos);
      accountsByGroup.put(account.target.group(), account);
      accounts.put(entry.getKey(), account);
    }
  }

  /** Returns the usage of the last sample, or empty if the group was not sampled yet. */
  public Optional<CpuUsage> usage(final String id) {
    final var account = accounts.get(id);
    return account == null ? Optional.empty() : Optional.ofNullable(account.usage);
  }

  public synchronized void sampleAndApplyRegistrations() {
    try {
      if (!accountsByGroup.isEmpty()) {
        final long readNanos = readCpuNanos(accountsByGroup);
        for (final var account : accountsByGroup.values()) {
          account.sample(readNanos);
        }
      }
    } finally {
      applyDesiredRegistrations();
    }
  }

  /** Samples each period on a thread of the root group, so it is charged to no group. */
  public synchronized void start() {
    if (closed || executor != null) {
      return;
    }
    executor =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              final var thread = new Thread(rootGroup, r, "zb-cpu-sampler");
              thread.setDaemon(true);
              return thread;
            });
    executor.scheduleAtFixedRate(
        this::sampleAndLogFailure, period.toNanos(), period.toNanos(), TimeUnit.NANOSECONDS);
  }

  @Override
  public synchronized void close() {
    closed = true;
    desiredRegistrations = EMPTY;
    appliedRegistrations = EMPTY;
    accounts.values().forEach(account -> account.target.gate().setExhausted(false));
    accounts.clear();
    accountsByGroup.clear();
    if (executor != null) {
      executor.shutdownNow();
      executor = null;
    }
  }

  private void sampleAndLogFailure() {
    // a task that throws is never scheduled again
    try {
      sampleAndApplyRegistrations();
    } catch (final RuntimeException e) {
      sampleFailureLog.warn("Failed to sample the CPU time of the thread groups", e);
    }
  }

  /** Reads the CPU time of the threads of all groups into their accounts; returns the read time. */
  @GuardedBy("this")
  private long readCpuNanos(final Map<ThreadGroup, Account> groups) {
    final var readNanos = nanoClock.getAsLong();
    for (final var account : groups.values()) {
      account.startReading();
    }

    try {
      final int count = enumerateThreads();
      final int matched = matchThreadsToAccounts(count, groups);
      if (matched > 0) {
        final var cpuNanos = threadCpuNanos.apply(idsOfMatchedThreads(matched));
        final int failed = chargeOwners(cpuNanos);
        if (failed == matched) {
          readFailureLog.warn(
              "Failed to read the CPU time of all {} sampled threads; was thread CPU time measurement disabled?",
              matched);
        }
      }
      return readNanos;
    } finally {
      forgetLastRead();
    }
  }

  /** Clears the buffers of the last read, so that it keeps no ended thread or old account. */
  @GuardedBy("this")
  private void forgetLastRead() {
    Arrays.fill(threads, null);
    owners.clear();
  }

  /** Enumerates all live threads into {@code threads}; returns their number. */
  @GuardedBy("this")
  private int enumerateThreads() {
    // since JDK 21 a thread group does not track its threads, so enumerate all threads once
    int count;
    while ((count = rootGroup.enumerate(threads, true)) == threads.length) {
      threads = new Thread[threads.length * 2];
    }
    return count;
  }

  /**
   * Moves the threads of registered groups to the front of {@code threads} and adds their accounts
   * to {@code owners}, in the same order; returns their number.
   */
  @GuardedBy("this")
  private int matchThreadsToAccounts(final int count, final Map<ThreadGroup, Account> groups) {
    int matched = 0;
    for (int i = 0; i < count; i++) {
      final var account = accountOf(threads[i].getThreadGroup(), groups);
      if (account != null) {
        threads[matched++] = threads[i];
        owners.add(account);
      }
    }
    return matched;
  }

  @GuardedBy("this")
  private long[] idsOfMatchedThreads(final int matched) {
    // the source reads every id, so the array must have exactly the matched length
    if (ids.length != matched) {
      ids = new long[matched];
    }
    for (int i = 0; i < matched; i++) {
      ids[i] = threads[i].threadId();
    }
    return ids;
  }

  /** Charges each matched thread to its owner; returns the number of failed reads. */
  @GuardedBy("this")
  private int chargeOwners(final long[] cpuNanos) {
    int failed = 0;
    for (int i = 0; i < owners.size(); i++) {
      if (cpuNanos[i] >= 0) {
        owners.get(i).charge(ids[i], cpuNanos[i]);
      } else {
        owners.get(i).skipFailedRead(ids[i]);
        failed++;
      }
    }
    return failed;
  }

  @GuardedBy("this")
  private @Nullable Account accountOf(
      final @Nullable ThreadGroup group, final Map<ThreadGroup, Account> groups) {
    for (var g = group; g != null; g = g.getParent()) {
      final var account = groups.get(g);
      if (account != null) {
        return account;
      }
    }
    return null;
  }

  private static ThreadGroup rootGroup() {
    var group = Thread.currentThread().getThreadGroup();
    while (group.getParent() != null) {
      group = group.getParent();
    }
    return group;
  }

  @VisibleForTesting
  static UnaryOperator<long[]> cpuTimeSourceOf(final ThreadMXBean bean) {
    if (!bean.isThreadCpuTimeSupported() || !bean.isThreadCpuTimeEnabled()) {
      throw new IllegalStateException(
          "Cannot sample the CPU time of thread groups: thread CPU time is not supported or disabled");
    }
    return bean::getThreadCpuTime;
  }

  /**
   * Identifies one incarnation of a sampled thread group and its gate. Changing any component of
   * the target replaces the sampler's accounting state, opening the previous gate and starting a
   * fresh baseline with no debt.
   *
   * @param group thread group to sample
   * @param generation incarnation id; unchanged across quota updates, incremented to reset baseline
   *     and debt for a re-registered group
   * @param gate gate of the scheduler whose threads run in the group; a new gate needs a new
   *     generation
   */
  public record Target(ThreadGroup group, long generation, CpuBudgetGate gate) {
    public Target {
      Objects.requireNonNull(group, "group");
      Objects.requireNonNull(gate, "gate");
    }
  }

  /**
   * @param target thread group incarnation and gate to sample; changes reset baseline and debt
   * @param cpus positive, finite CPU quota in CPUs; updated in place when {@code target} is
   *     unchanged
   * @param sampleRecorder lock-free recorder invoked once per completed sample period on the
   *     sampler thread; updated in place when {@code target} is unchanged
   */
  public record Registration(Target target, double cpus, SampleRecorder sampleRecorder) {
    public Registration {
      Objects.requireNonNull(target, "target");
      Objects.requireNonNull(sampleRecorder, "sampleRecorder");
      validateQuota(target.group(), cpus);
    }

    public Registration(final Target target, final double cpus) {
      this(target, cpus, SampleRecorder.NOOP);
    }
  }

  /**
   * Receives the outcome of each completed sample period of a thread group. Called once per sample
   * period on the sampler thread; implementations must be lightweight and must not acquire locks or
   * interact with external registries.
   */
  @FunctionalInterface
  public interface SampleRecorder {
    SampleRecorder NOOP = (usedNanos, generatedDebtNanos, blockedNanos, blocked) -> {};

    /**
     * @param usedNanos CPU time charged to the group during this period, in nanoseconds
     * @param generatedDebtNanos CPU time spent above the period's budget, in nanoseconds
     * @param blockedNanos wall-clock time the group was blocked during this period, in nanoseconds
     *     (zero when {@code blocked} is {@code false})
     * @param blocked whether the group was blocked during this period
     */
    void record(long usedNanos, long generatedDebtNanos, long blockedNanos, boolean blocked);
  }

  private record RegistrationSnapshot(Map<String, Registration> registrations) {}

  /**
   * Callers already hold {@code ThreadGroupCpuSampler.this}. The methods reenter that same lock so
   * Error Prone can verify guarded field access. {@code usage} can be read without it.
   */
  private final class Account {
    private final Target target;
    private volatile @Nullable CpuUsage usage;

    @GuardedBy("ThreadGroupCpuSampler.this")
    private double cpus;

    @GuardedBy("ThreadGroupCpuSampler.this")
    private SampleRecorder sampleRecorder;

    @GuardedBy("ThreadGroupCpuSampler.this")
    private Long2LongHashMap lastCpuNanos = new Long2LongHashMap(NO_CPU_TIME);

    @GuardedBy("ThreadGroupCpuSampler.this")
    private Long2LongHashMap currentCpuNanos = new Long2LongHashMap(NO_CPU_TIME);

    @GuardedBy("ThreadGroupCpuSampler.this")
    private long usedNanos;

    @GuardedBy("ThreadGroupCpuSampler.this")
    private long lastReadNanos;

    @GuardedBy("ThreadGroupCpuSampler.this")
    private long debtNanos;

    private Account(final Registration registration) {
      target = registration.target();
      cpus = registration.cpus();
      sampleRecorder = registration.sampleRecorder();
    }

    private void update(final Registration registration) {
      synchronized (ThreadGroupCpuSampler.this) {
        cpus = registration.cpus();
        sampleRecorder = registration.sampleRecorder();
      }
    }

    private void startReading() {
      synchronized (ThreadGroupCpuSampler.this) {
        currentCpuNanos.clear();
        usedNanos = 0;
      }
    }

    private void charge(final long threadId, final long cpuNanos) {
      synchronized (ThreadGroupCpuSampler.this) {
        final var last = lastCpuNanos.get(threadId);
        currentCpuNanos.put(threadId, cpuNanos);
        if (last != UNREAD_CPU_TIME) {
          // a thread without a last read is new, so it is charged from zero
          usedNanos += cpuNanos - Math.max(0, last);
        }
      }
    }

    private void skipFailedRead(final long threadId) {
      synchronized (ThreadGroupCpuSampler.this) {
        currentCpuNanos.put(threadId, UNREAD_CPU_TIME);
      }
    }

    /** Makes the last read the baseline of the next sample. */
    private void startFrom(final long readNanos) {
      synchronized (ThreadGroupCpuSampler.this) {
        final var previous = lastCpuNanos;
        lastCpuNanos = currentCpuNanos;
        currentCpuNanos = previous;
        lastReadNanos = readNanos;
      }
    }

    private void sample(final long readNanos) {
      synchronized (ThreadGroupCpuSampler.this) {
        final long elapsedNanos = readNanos - lastReadNanos;
        final var budget = (long) (elapsedNanos * cpus);
        final var maxDebt = (long) (maxRepayNanos * cpus);
        final boolean wasBlocked = debtNanos > 0;
        final long generatedDebtNanos = Math.max(0, usedNanos - budget);
        debtNanos = Math.clamp(debtNanos + usedNanos - budget, 0, maxDebt);
        usage = new CpuUsage(usedNanos, budget, debtNanos);
        startFrom(readNanos);
        target.gate().setExhausted(debtNanos > 0);
        sampleRecorder.record(
            usedNanos, generatedDebtNanos, wasBlocked ? elapsedNanos : 0, wasBlocked);
      }
    }
  }
}
