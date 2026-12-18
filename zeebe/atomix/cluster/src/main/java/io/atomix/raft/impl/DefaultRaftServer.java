/*
 * Copyright 2015-present Open Networking Foundation
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.atomix.raft.impl;

import static com.google.common.base.MoreObjects.toStringHelper;
import static com.google.common.base.Preconditions.checkNotNull;

import io.atomix.cluster.MemberId;
import io.atomix.raft.LeadershipTransferResult;
import io.atomix.raft.RaftError;
import io.atomix.raft.RaftException;
import io.atomix.raft.RaftRoleChangeListener;
import io.atomix.raft.RaftServer;
import io.atomix.raft.RaftThreadContextFactory;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.MemberReplicationState;
import io.atomix.raft.cluster.RaftCluster;
import io.atomix.raft.cluster.RaftConfigurationView;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.impl.RaftContext.State;
import io.atomix.raft.protocol.RaftResponse;
import io.atomix.raft.protocol.ReadConfigurationRequest;
import io.atomix.raft.protocol.ReadConfigurationResponse;
import io.atomix.raft.roles.LeaderRole;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.utils.concurrent.ThreadContext;
import io.camunda.zeebe.util.health.FailureListener;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Provides a standalone implementation of the <a href="http://raft.github.io/">Raft consensus
 * algorithm</a>.
 *
 * @see RaftStorage
 */
public class DefaultRaftServer implements RaftServer {
  private static final Logger LOGGER = LoggerFactory.getLogger(DefaultRaftServer.class);

  // The storage directories of the servers in this JVM that were started and not shut down, with
  // how many such servers each has.
  private static final Map<Path, Integer> OPEN_DIRECTORIES = new ConcurrentHashMap<>();

  protected final RaftContext context;
  private final AtomicReference<CompletableFuture<RaftServer>> openFutureRef =
      new AtomicReference<>();
  private final AtomicReference<CompletableFuture<Void>> shutdownFutureRef =
      new AtomicReference<>();
  private volatile boolean started;
  private volatile boolean stopped = false;
  private volatile Path ownedDirectory;
  private final Set<CompletableFuture<?>> pendingReads = ConcurrentHashMap.newKeySet();

  public DefaultRaftServer(final RaftContext context) {
    this.context = checkNotNull(context, "context cannot be null");
  }

  @Override
  public String toString() {
    return toStringHelper(this).add("name", name()).toString();
  }

  @Override
  public String name() {
    return context.getName();
  }

  @Override
  public RaftCluster cluster() {
    return context.getCluster();
  }

  @Override
  public void addRoleChangeListener(final RaftRoleChangeListener listener) {
    context.addRoleChangeListener(listener);
  }

  @Override
  public void removeRoleChangeListener(final RaftRoleChangeListener listener) {
    context.removeRoleChangeListener(listener);
  }

  @Override
  public void addFencedListener(final Runnable listener) {
    context.addFencedListener(listener);
  }

  @Override
  public void addConfigurationListener(final Consumer<RaftConfigurationView> listener) {
    context.getCluster().addConfigurationListener(listener);
  }

  @Override
  public void removeConfigurationListener(final Consumer<RaftConfigurationView> listener) {
    context.getCluster().removeConfigurationListener(listener);
  }

  @Override
  public CompletableFuture<RaftConfigurationView> configuration() {
    return readOnRaftThread(() -> context.getCluster().configurationView());
  }

  @Override
  public CompletableFuture<RaftConfigurationView> readLeaderConfiguration(final MemberId through) {
    if (!context.getCluster().isStarted()) {
      return CompletableFuture.failedFuture(
          new IllegalStateException("The server has not started"));
    }
    // Track the reply as well as dispatch: shutdown can discard either Raft-thread task.
    return trackRead(
        readOnRaftThread(
                () -> {
                  final var request =
                      ReadConfigurationRequest.builder()
                          .withFrom(context.getCluster().getLocalMember().memberId())
                          .build();
                  request.stampIncarnation(context.getLocalIncarnation());
                  return context
                      .getProtocol()
                      .readConfiguration(through, request)
                      .thenApplyAsync(
                          response -> readResponse(through, response), context.getThreadContext());
                })
            .thenCompose(reply -> reply));
  }

  private RaftConfigurationView readResponse(
      final MemberId through, final ReadConfigurationResponse response) {
    final var failure = context.responseError(through, response, null);
    // A lagging reader may not know a replacement relay yet. Trust its successful read, but
    // never act on a fencing rejection from an unexpected incarnation.
    if (failure != null
        && !(failure instanceof RaftContext.UnexpectedIncarnationException
            && response.status() == RaftResponse.Status.OK)) {
      throw new CompletionException(failure);
    }
    if (response.status() == RaftResponse.Status.OK) {
      return response.configuration();
    }
    if (response.error().type() == RaftError.Type.NO_LEADER) {
      throw new RaftException.NoLeader(
          "%s knows no leader: %s", through, response.error().message());
    }
    throw response.error().createException();
  }

  @Override
  public CompletableFuture<List<MemberReplicationState>> replicationState() {
    return readOnRaftThread(
        () ->
            context.getRaftRole() instanceof LeaderRole
                ? context.getCluster().replicationState()
                : List.of());
  }

  private <T> CompletableFuture<T> readOnRaftThread(final Supplier<T> read) {
    if (stopped) {
      return CompletableFuture.failedFuture(new IllegalStateException("The server is shut down"));
    }
    final var thread = context.getThreadContext();
    if (ThreadContext.currentContext() == thread) {
      try {
        return CompletableFuture.completedFuture(read.get());
      } catch (final RuntimeException error) {
        return CompletableFuture.failedFuture(error);
      }
    }
    return trackRead(CompletableFuture.supplyAsync(read, thread));
  }

  private <T> CompletableFuture<T> trackRead(final CompletableFuture<T> result) {
    // The executor silently drops queued tasks on close. Register before rechecking stopped
    // so either shutdown or the submitting thread always completes a racing read.
    pendingReads.add(result);
    result.whenComplete((ignored, error) -> pendingReads.remove(result));
    if (stopped) {
      result.completeExceptionally(new IllegalStateException("The server is shut down"));
    }
    return result;
  }

  private void stopReads() {
    stopped = true;
    pendingReads.forEach(
        read -> read.completeExceptionally(new IllegalStateException("The server is shut down")));
  }

  @Override
  public void addFailureListener(final FailureListener listener) {
    context.addFailureListener(listener);
  }

  @Override
  public void removeFailureListener(final FailureListener listener) {
    context.removeFailureListener(listener);
  }

  @Override
  public CompletableFuture<RaftServer> bootstrap(final Collection<MemberId> cluster) {
    return start(() -> cluster().bootstrap(cluster), false, true);
  }

  @Override
  public CompletableFuture<RaftServer> bootstrap(final Map<MemberId, Type> members) {
    return start(() -> cluster().bootstrap(members), false, true);
  }

  @Override
  public CompletableFuture<RaftServer> join(final Type type, final Collection<MemberId> cluster) {
    return start(() -> cluster().join(type, cluster), true, true);
  }

  @Override
  public CompletableFuture<RaftServer> startWithoutConfiguration() {
    return start(() -> context.getCluster().startWithoutConfiguration(), true, false);
  }

  @Override
  public CompletableFuture<RaftServer> leave() {
    return new ReconfigurationHelper(context).leave().thenApply(v -> this);
  }

  @Override
  public CompletableFuture<RaftServer> anoint() {
    return new ReconfigurationHelper(context).anoint().thenApply(v -> this);
  }

  @Override
  public CompletableFuture<RaftServer> forceConfigure(final Map<MemberId, Type> membersToRetain) {
    return new ReconfigurationHelper(context).forceConfigure(membersToRetain).thenApply(v -> this);
  }

  @Override
  public CompletableFuture<RaftServer> forceConfigure(
      final Collection<RaftMember> members,
      final Collection<FencedMember> fenced,
      final long membershipVersion) {
    return new ReconfigurationHelper(context)
        .forceConfigure(members, fenced, membershipVersion)
        .thenApply(v -> this);
  }

  @Override
  public CompletableFuture<Void> reconfigurePriority(final int newPriority) {
    return context.reconfigurePriority(newPriority);
  }

  @Override
  public CompletableFuture<Void> flushLog() {
    return context.flushLog();
  }

  /**
   * Shuts down the server without leaving the Raft cluster.
   *
   * @return A completable future to be completed once the server has been shutdown.
   */
  @Override
  public CompletableFuture<Void> shutdown() {
    // a shutdown that has set stopped can still be closing the storage and holding the directory
    final var running = shutdownFutureRef.get();
    if (running != null) {
      return running;
    }
    if (stopped) {
      return CompletableFuture.completedFuture(null);
    }

    // one shutdown for every caller: closing the context closes its thread, which drops a second
    // shutdown that is still queued and so would never complete it
    final var shutdown = new CompletableFuture<Void>();
    if (!shutdownFutureRef.compareAndSet(null, shutdown)) {
      return shutdownFutureRef.get();
    }
    CompletableFuture.runAsync(
            () -> {
              stopReads();
              started = false;
              // a server that fails to stop still closes and gives up its directory: one that
              // keeps it prevents every later start of the partition
              try {
                context.transition(Role.INACTIVE);
              } finally {
                try {
                  context.close();
                } finally {
                  releaseDirectory();
                }
              }
            },
            context.getThreadContext())
        .whenComplete((ok, error) -> complete(shutdown, ok, error));
    return shutdown;
  }

  @Override
  public RaftContext getContext() {
    return context;
  }

  @Override
  public long getTerm() {
    return context.getTerm();
  }

  @Override
  public Role getRole() {
    return context.getRole();
  }

  /**
   * Returns a boolean indicating whether the server is running.
   *
   * @return Indicates whether the server is running.
   */
  @Override
  public boolean isRunning() {
    return started && !stopped && context.isRunning();
  }

  @Override
  public CompletableFuture<Void> stepDown() {
    return CompletableFuture.runAsync(
        () -> {
          // a passive member has no election timer and cannot lead, so there is nothing to step
          // down from; a transition to follower would let it campaign
          if (context.getCluster().getLocalMember().getType() == Type.ACTIVE) {
            context.transition(Role.FOLLOWER);
          }
        },
        context.getThreadContext());
  }

  @Override
  public CompletableFuture<LeadershipTransferResult> handOffLeadershipTo(final MemberId target) {
    final var result = new CompletableFuture<LeadershipTransferResult>();
    context
        .getThreadContext()
        .execute(
            () -> {
              if (context.getRaftRole() instanceof final LeaderRole leader) {
                leader.handOffTo(target).whenComplete((r, e) -> complete(result, r, e));
              } else {
                result.complete(LeadershipTransferResult.LEADER_CHANGED);
              }
            });
    return result;
  }

  private static <T> void complete(
      final CompletableFuture<T> future, final T value, final Throwable error) {
    if (error != null) {
      future.completeExceptionally(error);
    } else {
      future.complete(value);
    }
  }

  @Override
  public CompletableFuture<Void> disallowCampaigning() {
    return context.disallowCampaigning();
  }

  /**
   * Starts the server.
   *
   * @param exclusive if true, the start fails while another server of the same storage directory
   *     has not been shut down. A server that starts without data must not run next to a server
   *     that has it, as both would answer for the same member.
   * @param awaitReady if true, the returned future completes once the server is READY, which a
   *     server without a configuration is not until it gets one
   */
  private CompletableFuture<RaftServer> start(
      final Supplier<CompletableFuture<Void>> joiner,
      final boolean exclusive,
      final boolean awaitReady) {
    if (started) {
      return CompletableFuture.completedFuture(this);
    }

    if (openFutureRef.compareAndSet(null, new CompletableFuture<>())) {
      stopped = false;
      if (!claimDirectory(exclusive)) {
        final var rejection =
            new IllegalStateException(
                "Expected to start server %s without sharing the storage directory %s with a server that is not shut down, but there is one"
                    .formatted(name(), context.getStorage().directory()));
        // it never took the requests of the server that runs, and releases what it opened
        // without writing over what the running server stored
        stopReads();
        CompletableFuture.runAsync(context::closeWithoutWritingStorage, context.getThreadContext())
            .whenComplete((closed, error) -> openFutureRef.get().completeExceptionally(rejection));
      } else {
        context.registerHandlers();
        joiner
            .get()
            .whenComplete(
                (result, error) -> {
                  if (error != null) {
                    // the server keeps its directory until it is shut down, as it is still open
                    openFutureRef.get().completeExceptionally(error);
                  } else if (awaitReady) {
                    LOGGER.info("Server join completed. Waiting for the server to be READY");
                    context.addStateChangeListener(new StartedStateListener(this));
                  } else {
                    started = true;
                    openFutureRef.get().complete(this);
                  }
                });
      }
    }

    return openFutureRef
        .get()
        .whenComplete(
            (result, error) -> {
              if (error == null) {
                LOGGER.debug("Server started successfully!");
              } else if (error instanceof CancelledBootstrapException) {
                LOGGER.debug("Server bootstrap cancelled", error);
              } else {
                LOGGER.warn("Failed to start server", error);
              }
            });
  }

  /**
   * Returns true if a server of the given storage directory was started in this JVM and not shut
   * down. A caller that is about to create a server checks this first: creating the server already
   * opens the files of the directory, which the running server writes.
   */
  public static boolean isDirectoryInUse(final File directory) {
    return OPEN_DIRECTORIES.containsKey(normalized(directory));
  }

  private boolean claimDirectory(final boolean exclusive) {
    final var directory = normalized(context.getStorage().directory());
    final var claimed = new AtomicBoolean();
    OPEN_DIRECTORIES.compute(
        directory,
        (path, owners) -> {
          if (owners != null && exclusive) {
            return owners;
          }
          claimed.set(true);
          return owners == null ? 1 : owners + 1;
        });
    if (claimed.get()) {
      ownedDirectory = directory;
    }
    return claimed.get();
  }

  private void releaseDirectory() {
    final var directory = ownedDirectory;
    if (directory != null) {
      ownedDirectory = null;
      OPEN_DIRECTORIES.computeIfPresent(
          directory, (path, owners) -> owners == 1 ? null : owners - 1);
    }
  }

  private static Path normalized(final File directory) {
    try {
      return directory.getCanonicalFile().toPath();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Default Raft server builder. */
  public static class Builder extends RaftServer.Builder {

    public Builder(final MemberId localMemberId) {
      super(localMemberId);
    }

    @Override
    public RaftServer build() {

      // If the server name is null, set it to the member ID.
      if (name == null) {
        name = localMemberId.id();
      }

      // If the storage is not configured, create a new Storage instance with the configured
      // serializer.
      if (storage == null) {
        storage = RaftStorage.builder(meterRegistry).build();
      }

      final RaftThreadContextFactory singleThreadFactory =
          threadContextFactory == null
              ? new DefaultRaftSingleThreadContextFactory()
              : threadContextFactory;
      final Supplier<Random> randomSupplier = randomFactory == null ? Random::new : randomFactory;

      final RaftContext raft =
          new RaftContext(
              name,
              partitionId,
              localMemberId,
              membershipService,
              protocol,
              storage,
              singleThreadFactory,
              randomSupplier,
              electionConfig,
              partitionConfig,
              meterRegistry);
      raft.setEntryValidator(entryValidator);

      return new DefaultRaftServer(raft);
    }
  }

  private final class StartedStateListener implements Consumer<State> {

    private final RaftServer raftServer;

    private StartedStateListener(final RaftServer raftServer) {
      this.raftServer = raftServer;
    }

    @Override
    public void accept(final State state) {
      if (state == State.READY) {
        started = true;
        openFutureRef.get().complete(raftServer);
        // remove listener after starting
        context.removeStateChangeListener(this);
      } else if (state == State.LEFT) {
        started = false;
        openFutureRef
            .get()
            .completeExceptionally(
                new CancelledBootstrapException(
                    "Server left the replication group while waiting for ready."));
        context.removeStateChangeListener(this);
      }
    }
  }
}
