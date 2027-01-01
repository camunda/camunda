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
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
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

  protected final RaftContext context;
  private final AtomicReference<CompletableFuture<RaftServer>> openFutureRef =
      new AtomicReference<>();
  private final AtomicReference<CompletableFuture<Void>> shutdownFutureRef =
      new AtomicReference<>();
  private volatile boolean started;
  private volatile boolean stopped = false;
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
  public void addConfigurationListener(final Consumer<@Nullable RaftConfigurationView> listener) {
    context.getCluster().addConfigurationListener(listener);
  }

  @Override
  public void removeConfigurationListener(
      final Consumer<@Nullable RaftConfigurationView> listener) {
    context.getCluster().removeConfigurationListener(listener);
  }

  @Override
  public CompletableFuture<@Nullable RaftConfigurationView> configuration() {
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
    // A relay on the fence list is not a reason to stop the reader: another relay can answer. Only
    // a trusted FENCED response fences the reader, and responseError does it.
    if (context.isFencingEnabled()
        && context.getCluster().isFenced(through, response.incarnation())) {
      throw new RaftException.NoLeader("%s is fenced, so it cannot relay the read", through);
    }
    final var failure = context.responseError(through, response, null);
    if (failure != null && !isTrustedAnswerOfUnexpectedIncarnation(failure, response)) {
      throw new CompletionException(failure);
    }
    if (response.status() == RaftResponse.Status.OK) {
      return checkNotOlderThanCommitted(through, response.configuration());
    }
    if (isNoLeader(response)) {
      throw new RaftException.NoLeader(
          "%s knows no leader: %s", through, response.error().message());
    }
    throw response.error().createException();
  }

  /**
   * A leader that survivors left out of a forced configuration can still reach a quorum of its old
   * voters and answer with its view. The reader then knows a newer membership than the view, so the
   * view is not the one of the leader, and another member may answer.
   */
  private RaftConfigurationView checkNotOlderThanCommitted(
      final MemberId through, final RaftConfigurationView view) {
    final var committed = context.getCluster().getCommittedConfiguration();
    if (committed != null
        && Long.compareUnsigned(view.membershipVersion(), committed.membershipVersion()) < 0) {
      throw new RaftException.NoLeader(
          "%s answered with membership version %s, older than the committed %s of this member",
          through,
          Long.toUnsignedString(view.membershipVersion()),
          Long.toUnsignedString(committed.membershipVersion()));
    }
    // Fence entries are never cleared, so a view without one of them predates the committed one.
    if (committed != null && !view.fenced().containsAll(committed.fenced())) {
      throw new RaftException.NoLeader(
          "%s answered with fenced members %s, without the committed %s of this member",
          through, view.fenced(), committed.fenced());
    }
    return view;
  }

  /**
   * A lagging reader may not know a replacement relay yet. Its successful read and its retriable
   * NO_LEADER are trusted, but a fencing rejection from an unexpected incarnation is never acted
   * on.
   */
  private static boolean isTrustedAnswerOfUnexpectedIncarnation(
      final Throwable failure, final ReadConfigurationResponse response) {
    return failure instanceof RaftContext.UnexpectedIncarnationException
        && (response.status() == RaftResponse.Status.OK || isNoLeader(response));
  }

  private static boolean isNoLeader(final ReadConfigurationResponse response) {
    return response.status() == RaftResponse.Status.ERROR
        && response.error() != null
        && response.error().type() == RaftError.Type.NO_LEADER;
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
    return start(() -> cluster().bootstrap(cluster), true);
  }

  @Override
  public CompletableFuture<RaftServer> bootstrap(final Map<MemberId, Type> members) {
    return start(() -> cluster().bootstrap(members), true);
  }

  @Override
  public CompletableFuture<RaftServer> join(final Type type, final Collection<MemberId> cluster) {
    return start(() -> cluster().join(type, cluster), true);
  }

  @Override
  public CompletableFuture<RaftServer> startWithoutConfiguration() {
    return start(() -> context.getCluster().startWithoutConfiguration(), false);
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
      final long membershipVersion,
      final long basedOnConfigurationIndex) {
    return new ReconfigurationHelper(context)
        .forceConfigure(members, fenced, membershipVersion, basedOnConfigurationIndex)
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
      // another caller can have installed the shutdown after the read above
      final var installed = shutdownFutureRef.get();
      return installed != null ? installed : CompletableFuture.completedFuture(null);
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
              // a server that fails to stop still closes what it opened
              try {
                context.transition(Role.INACTIVE);
              } finally {
                context.close();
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
   * @param awaitReady if true, the returned future completes once the server is READY, which a
   *     server without a configuration is not until it gets one
   */
  private CompletableFuture<RaftServer> start(
      final Supplier<CompletableFuture<Void>> joiner, final boolean awaitReady) {
    if (started) {
      return CompletableFuture.completedFuture(this);
    }

    if (openFutureRef.compareAndSet(null, new CompletableFuture<>())) {
      stopped = false;
      joiner
          .get()
          .whenComplete(
              (result, error) -> {
                if (error != null) {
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

      final var raft =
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
