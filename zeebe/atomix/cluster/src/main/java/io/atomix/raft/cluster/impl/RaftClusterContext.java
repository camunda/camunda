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
package io.atomix.raft.cluster.impl;

import static com.google.common.base.MoreObjects.toStringHelper;
import static com.google.common.base.Preconditions.checkNotNull;

import com.google.common.collect.Comparators;
import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.MemberReplicationState;
import io.atomix.raft.cluster.RaftCluster;
import io.atomix.raft.cluster.RaftConfigurationView;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.impl.ReconfigurationHelper;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.system.Configuration;
import io.atomix.raft.utils.JointConsensusVoteQuorum;
import io.atomix.raft.utils.SimpleVoteQuorum;
import io.atomix.raft.utils.VoteQuorum;
import io.camunda.zeebe.util.VisibleForTesting;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Manages the persistent state of the Raft cluster from the perspective of a single server. */
public final class RaftClusterContext implements RaftCluster, AutoCloseable {
  private static final Logger LOGGER = LoggerFactory.getLogger(RaftClusterContext.class);

  private static final SecureRandom INCARNATIONS = new SecureRandom();
  private final RaftContext raft;
  private final DefaultRaftMember localMember;
  private final Map<MemberId, RaftMemberContext> remoteMemberContexts = new HashMap<>();
  private final Set<RaftMemberContext> replicationTargets = new HashSet<>();
  private final Set<RaftMemberContext> remoteActiveMembers = new HashSet<>();
  private volatile boolean hasRemoteActiveMembers = false;
  private Configuration configuration;
  private Configuration committedConfiguration;
  // Which life of the local member this server is: the incarnation that it stamps on its requests
  // and responses, and that peers compare with the one their configuration has for it. It belongs
  // to the data of this server and is kept in the meta store, next to the term and the vote. No
  // configuration changes it: a configuration that has the member with another incarnation is about
  // another life of the member. It is null only for a server without a stored one, until it starts.
  private volatile Long localIncarnation;
  // Until the server starts, it takes no part in Raft: see RaftContext#acceptRequest.
  private volatile boolean started;
  // True from the start without a configuration until a configuration has the member.
  private volatile boolean startedWithoutConfiguration;
  private final List<Consumer<@Nullable RaftConfigurationView>> configurationListeners =
      new CopyOnWriteArrayList<>();
  private @Nullable RaftConfigurationView lastPublished;

  public RaftClusterContext(final MemberId localMemberId, final RaftContext raft) {
    final Instant time = Instant.now();
    localMember =
        new DefaultRaftMember(localMemberId, RaftMember.Type.PASSIVE, time).setCluster(this);
    this.raft = checkNotNull(raft, "context cannot be null");
    // read here and not at the start, so that what the server answers before the start already
    // carries its incarnation and does not count for another one
    final var stored = raft.getMetaStore().loadIncarnation();
    localIncarnation = stored.isPresent() ? stored.getAsLong() : null;
  }

  @Override
  public String toString() {
    return toStringHelper(this).add("server", raft.getName()).toString();
  }

  @Override
  public CompletableFuture<Void> bootstrap(final Collection<MemberId> cluster) {
    // An untyped bootstrap makes every member a voter, the local member included even if it is not
    // part of the given members.
    final var members = new HashMap<MemberId, Type>();
    cluster.forEach(member -> members.put(member, Type.ACTIVE));
    members.put(localMember.memberId(), Type.ACTIVE);
    return bootstrap(members);
  }

  @Override
  public CompletableFuture<Void> bootstrap(final Map<MemberId, Type> cluster) {
    if (cluster.keySet().stream().anyMatch(Objects::isNull)
        || cluster.values().stream().anyMatch(Objects::isNull)) {
      return invalidBootstrap(cluster, "no member id or type may be null");
    }
    if (!cluster.containsKey(localMember.memberId())) {
      return invalidBootstrap(
          cluster, "the local member %s must be one of them".formatted(localMember.memberId()));
    }
    if (!Set.of(Type.ACTIVE, Type.PASSIVE).containsAll(cluster.values())) {
      return invalidBootstrap(cluster, "every member must be ACTIVE or PASSIVE");
    }
    if (!cluster.containsValue(Type.ACTIVE)) {
      return invalidBootstrap(cluster, "at least one member must be ACTIVE");
    }
    final var members = Map.copyOf(cluster);
    final var bootstrapFuture = new CompletableFuture<Void>();
    raft.getThreadContext()
        .execute(
            () -> {
              // Start from the stored configuration, which reflects the newest committed
              // configuration, and apply any newer configuration entry from the log on top:
              // configurations take effect as soon as they are appended, so an appended but not
              // yet committed configuration must survive a restart. Only if neither source has a
              // configuration, configure the server with the user provided configuration.
              try {
                start(0);
                reloadStoredConfiguration();
                reloadConfigurationFromLog();
                if (configuration == null) {
                  createInitialConfig(members);
                }
                raft.transition(localMember.getType());
                checkFencedByCommittedConfiguration();
                completeStart();
                bootstrapFuture.complete(null);
              } catch (final Exception e) {
                bootstrapFuture.completeExceptionally(e);
              }
            });

    return bootstrapFuture;
  }

  /**
   * Starts this server without a configuration, see {@code RaftServer#startWithoutConfiguration}.
   *
   * <p>Only a stored configuration can say that the server was admitted: it is stored once
   * committed, and this server accepts only a configuration with its own incarnation. A
   * configuration entry of the log can be one that the leader replicated from before this life,
   * with an earlier incarnation of the member as a voter.
   */
  public CompletableFuture<Void> startWithoutConfiguration() {
    final var started = new CompletableFuture<Void>();
    raft.getThreadContext()
        .execute(
            () -> {
              try {
                start(newIncarnation());
                reloadStoredConfiguration();
                if (hasLocalMember(configuration)) {
                  reloadConfigurationFromLog();
                } else {
                  localMember.update(Type.INACTIVE, Instant.now());
                  startedWithoutConfiguration = true;
                }
                raft.transition(localMember.getType());
                checkFencedByCommittedConfiguration();
                completeStart();
                started.complete(null);
              } catch (final Exception e) {
                started.completeExceptionally(e);
              }
            });
    return started;
  }

  /** Never 0, the incarnation of the members that a cluster starts with. */
  private static long newIncarnation() {
    long incarnation;
    do {
      incarnation = INCARNATIONS.nextLong();
    } while (incarnation == 0);
    return incarnation;
  }

  /**
   * Returns true if this server started without a configuration and has none with the member yet.
   * Must be called on the Raft thread.
   */
  public boolean isAwaitingConfiguration() {
    return startedWithoutConfiguration && !hasLocalMember(configuration);
  }

  private boolean hasLocalMember(final Configuration configuration) {
    return configuration != null && configuration.hasMember(localMember.memberId());
  }

  @Override
  public CompletableFuture<Void> join(final Type type, final Collection<MemberId> cluster) {
    return new ReconfigurationHelper(raft)
        .join(type, cluster)
        // Usually the transition is triggered by `onConfigure` when the leader sends the updated
        // configuration. If the join is attempted again, it can be accepted without a configuration
        // change and nothing triggers the transition.
        // To avoid this, always transition to the configured role when joining completes
        // successfully. If this is the first join attempt, it's likely that this transition is from
        // inactive to inactive and the actual transition to the active role will happen when the
        // leader sends the updated configuration.
        .thenRunAsync(() -> raft.transition(localMember.getType()), raft.getThreadContext());
  }

  @Override
  public DefaultRaftMember getMember(final MemberId id) {
    if (localMember.memberId().equals(id)) {
      return localMember;
    }
    final var context = remoteMemberContexts.get(id);
    return context != null ? context.getMember() : null;
  }

  /**
   * Returns true once the server is started: it has its incarnation and the configuration it starts
   * with, and takes requests. It can be read from any thread.
   */
  public boolean isStarted() {
    return started;
  }

  /**
   * Returns the incarnation of the local member: the life of this member that a request or a
   * response of this server stands for. It is 0 for a server without a stored one until it starts,
   * when it only rejects requests. It can be read from any thread.
   */
  public long getLocalIncarnation() {
    final var incarnation = localIncarnation;
    return incarnation != null ? incarnation : 0;
  }

  /**
   * Begins the start of the server, as the incarnation that its data has. A server without one,
   * because it has no data or because a version that did not store the incarnation wrote it,
   * becomes the given incarnation and stores it before it sends or answers anything, so that it is
   * the same incarnation when it starts again. Must be called on the Raft thread, before anything
   * else of the start.
   *
   * @param incarnationWithoutData the incarnation of a server that has none yet
   */
  public void start(final long incarnationWithoutData) {
    raft.checkThread();
    if (localIncarnation == null) {
      raft.getMetaStore().storeIncarnation(incarnationWithoutData);
      localIncarnation = incarnationWithoutData;
    }
  }

  /**
   * Lets the server take requests. Must be called on the Raft thread, once the server has the
   * configuration it starts with: a start that failed to load it leaves the server closed.
   */
  public void completeStart() {
    raft.checkThread();
    started = true;
  }

  /** Replaces the incarnation of a running server, which only a test does. */
  @VisibleForTesting
  public void setLocalIncarnation(final long incarnation) {
    localIncarnation = incarnation;
  }

  /**
   * Returns the incarnation that the configuration has for a remote member, which is the one whose
   * responses count. Empty if this server has no context for the member.
   */
  public OptionalLong getExpectedIncarnation(final MemberId id) {
    final var context = remoteMemberContexts.get(id);
    return context == null
        ? OptionalLong.empty()
        : OptionalLong.of(context.getMember().incarnation());
  }

  /**
   * Returns true if the current or the committed configuration fences the member with this id and
   * this incarnation. Another incarnation of the same member is not fenced. The committed one
   * counts too, as a pending change that is not committed yet does not undo a committed fence.
   */
  public boolean isFenced(final MemberId id, final long incarnation) {
    return fences(configuration, id, incarnation) || isCommittedFence(id, incarnation);
  }

  /** Returns true if the committed configuration fences the member with this id and incarnation. */
  public boolean isCommittedFence(final MemberId id, final long incarnation) {
    return fences(committedConfiguration, id, incarnation);
  }

  private static boolean fences(
      final Configuration configuration, final MemberId id, final long incarnation) {
    if (configuration == null) {
      return false;
    }
    for (final var fenced : configuration.fenced()) {
      if (fenced.incarnation() == incarnation && fenced.memberId().equals(id)) {
        return true;
      }
    }
    return false;
  }

  /** Whether the current configuration has been persisted as committed. */
  public boolean isConfigurationCommitted() {
    return configuration != null && configuration == committedConfiguration;
  }

  /**
   * Returns the newest configuration that is committed in the view of this member: the current one
   * if it is committed, else the stored one. Must be called on the Raft thread.
   */
  public Configuration getCommittedConfiguration() {
    return committedConfiguration;
  }

  /**
   * Returns true if the configuration has this server on its fence list with the current
   * incarnation of this server.
   */
  public boolean fencesLocalMember(final Configuration other) {
    return fences(other, localMember.memberId(), getLocalIncarnation());
  }

  /**
   * Makes the server inactive and calls the fenced listeners if the committed configuration of the
   * system partition fences this server: after the commit of a configuration, and after a start
   * from a stored configuration. Must be called on the Raft thread.
   */
  void checkFencedByCommittedConfiguration() {
    if (raft.isFencingEnabled() && fencesLocalMember(committedConfiguration)) {
      raft.onFenced(
          "the committed configuration at index %d fences it"
              .formatted(committedConfiguration.index()));
    }
  }

  @Override
  public RaftMember getLocalMember() {
    return localMember;
  }

  @Override
  public Collection<RaftMember> getMembers() {
    return configuration != null ? configuration.allMembers() : null;
  }

  private void createInitialConfig(final Map<MemberId, Type> members) {
    localMember.setType(members.get(localMember.memberId()));

    final Set<RaftMember> initialMembers =
        members.entrySet().stream()
            .map(
                m ->
                    m.getKey().equals(localMember.memberId())
                        ? localMember
                        : new DefaultRaftMember(
                            m.getKey(), m.getValue(), localMember.getLastUpdated()))
            .collect(Collectors.toSet());

    // Create a new configuration and store it on disk to ensure the cluster can fall back to the
    // configuration. The types are part of the stored configuration, so a restart keeps them.
    final var initialConfiguration =
        new Configuration(0, 0, localMember.getLastUpdated().toEpochMilli(), initialMembers);
    configure(initialConfiguration);
    commitCurrentConfiguration();
  }

  private static CompletableFuture<Void> invalidBootstrap(
      final Map<MemberId, Type> members, final String reason) {
    return CompletableFuture.failedFuture(
        new IllegalArgumentException(
            "Cannot bootstrap with members %s: %s".formatted(members, reason)));
  }

  /**
   * See {@link io.atomix.raft.RaftServer#addConfigurationListener}. Consecutive notifications of
   * the same view are suppressed.
   */
  public void addConfigurationListener(final Consumer<@Nullable RaftConfigurationView> listener) {
    configurationListeners.add(listener);
  }

  /** Removes a configuration listener. */
  public void removeConfigurationListener(
      final Consumer<@Nullable RaftConfigurationView> listener) {
    configurationListeners.remove(listener);
  }

  /**
   * Returns the current configuration of this member, or null if it has none yet. Must be called on
   * the Raft thread.
   */
  public @Nullable RaftConfigurationView configurationView() {
    final var current = configuration;
    if (current == null) {
      return null;
    }
    return new RaftConfigurationView(
        current.index(),
        getConfigurationTerm(),
        isConfigurationCommitted(),
        current.force(),
        viewMembers(current.newMembers()),
        viewMembers(current.oldMembers()),
        List.copyOf(current.fenced()),
        current.membershipVersion());
  }

  private static List<RaftConfigurationView.Member> viewMembers(
      final Collection<RaftMember> members) {
    return members.stream()
        .map(
            member ->
                new RaftConfigurationView.Member(
                    member.memberId(), member.getType(), member.incarnation()))
        .toList();
  }

  /**
   * Returns what this member knows of the replication to each remote member of the configuration.
   * It is meaningful on the leader, which is the only one that replicates. Must be called on the
   * Raft thread.
   */
  public List<MemberReplicationState> replicationState() {
    return remoteMemberContexts.values().stream()
        .map(
            context ->
                new MemberReplicationState(
                    context.getMember().memberId(),
                    context.getMember().incarnation(),
                    context.getMatchIndex(),
                    context.getResponseTime()))
        .sorted(Comparator.comparing(state -> state.memberId().id()))
        .toList();
  }

  private void publishConfiguration() {
    // null once the member has no configuration any more, as a read gives it then
    final var view = configurationView();
    if (Objects.equals(view, lastPublished)) {
      return;
    }
    lastPublished = view;
    for (final var listener : configurationListeners) {
      try {
        listener.accept(view);
      } catch (final Exception e) {
        LOGGER.error("A configuration listener failed", e);
      }
    }
  }

  /** Returns the context for a given member. */
  public RaftMemberContext getMemberContext(final MemberId id) {
    return remoteMemberContexts.get(id);
  }

  /**
   * Calculates the smallest value that is reported for a majority of this cluster, assuming that
   * the local node always has the highest value.
   *
   * @param calculateMemberValue a function that calculates a value for a given member. Will be
   *     evaluated at least once for every remote member.
   * @return empty when no remote members are present, otherwise the smallest value that is reported
   *     by enough remote members to form a quorum with the local member.
   */
  public <T extends Comparable<T>> Optional<T> getQuorumFor(
      final Function<RaftMemberContext, T> calculateMemberValue) {
    if (configuration.requiresJointConsensus()) {
      final var oldMembers = configuration.oldMembers();
      final var newMembers = configuration.newMembers();

      final var oldQuorum = getQuorumFor(oldMembers, calculateMemberValue);
      final var newQuorum = getQuorumFor(newMembers, calculateMemberValue);
      if (oldQuorum.isPresent() && newQuorum.isPresent()) {
        return Optional.of(Comparators.min(oldQuorum.get(), newQuorum.get()));
      } else if (oldQuorum.isPresent()) {
        return oldQuorum;
      } else {
        return newQuorum;
      }
    }

    return getQuorumFor(configuration.newMembers(), calculateMemberValue);
  }

  private <T extends Comparable<T>> Optional<T> getQuorumFor(
      final Collection<RaftMember> members,
      final Function<RaftMemberContext, T> calculateMemberValue) {
    // Under joint consensus, `remoteMemberContexts` is not authoritative, because it contains
    // entries from old and new configurations. So filter for members that actually are in the
    // configuration.
    final var activeMembers =
        members.stream().filter(member -> member.getType() == Type.ACTIVE).toList();
    final var includeLocalMemberInQuorum = activeMembers.stream().anyMatch(this::isThisServer);
    // A set that has the local member with another life, as the new members of a joint
    // configuration that replaces the leader, counts it as a member that was not reached, like a
    // remote one.
    final var contexts =
        activeMembers.stream()
            .filter(Predicate.not(this::isThisServer))
            .map(this::contextForQuorum)
            .collect(Collectors.toCollection(ArrayList::new));

    if (contexts.isEmpty()) {
      return Optional.empty();
    }
    contexts.sort(Comparator.comparing(calculateMemberValue).reversed());

    final var remoteActiveMembers = contexts.size();
    final int includeLocalMember = includeLocalMemberInQuorum ? 1 : 0;
    final var totalActiveMembers = remoteActiveMembers + includeLocalMember;
    final var quorum = (totalActiveMembers / 2) + 1;

    final var remoteQuorumIndex = quorum - 1 - includeLocalMember;
    final var context = contexts.get(remoteQuorumIndex);
    return Optional.of(calculateMemberValue.apply(context));
  }

  /**
   * Returns true if the voters of the configuration, or the old voters of a joint configuration,
   * can never form a quorum: too many of them have another incarnation than the member that this
   * server replicates to.
   */
  public boolean hasUnreachableQuorum() {
    return Stream.of(configuration.newMembers(), configuration.oldMembers())
        .anyMatch(this::cannotFormQuorum);
  }

  private boolean cannotFormQuorum(final Collection<RaftMember> members) {
    final var voters = members.stream().filter(member -> member.getType() == Type.ACTIVE).toList();
    final var reachable =
        voters.stream()
            .filter(
                voter -> {
                  final var context = remoteMemberContexts.get(voter.memberId());
                  return isThisServer(voter)
                      || (context != null && context.matchesIncarnation(voter));
                })
            .count();
    return reachable < voters.size() / 2 + 1 && !voters.isEmpty();
  }

  /**
   * The context whose values count for a member of a set. The context has what the member of the
   * configuration's current incarnation reported. If the set has the member with a different
   * incarnation, which happens to the old members of a joint configuration that replaces an
   * incarnation, nothing that this incarnation reported counts for it: it counts as a member that
   * was not reached.
   */
  private RaftMemberContext contextForQuorum(final RaftMember member) {
    final var context = remoteMemberContexts.get(member.memberId());
    if (context != null && context.matchesIncarnation(member)) {
      return context;
    }
    return new RaftMemberContext(
        new DefaultRaftMember(
            member.memberId(), member.getType(), member.getLastUpdated(), member.incarnation()),
        this,
        raft.getMaxAppendsPerFollower());
  }

  /**
   * @return true if the cluster has no remote active members and only the local member is active.
   */
  public boolean isSingleMemberCluster() {
    return !hasRemoteActiveMembers && !hasLocalVoterOfAnotherIncarnation();
  }

  // Such a voter is not this server, so this server cannot win or commit alone: the quorum
  // calculations count it as a member that was not reached.
  private boolean hasLocalVoterOfAnotherIncarnation() {
    final var current = configuration;
    return current != null
        && Stream.concat(current.newMembers().stream(), current.oldMembers().stream())
            .anyMatch(
                member ->
                    member.getType() == Type.ACTIVE
                        && member.memberId().equals(localMember.memberId())
                        && !isThisServer(member));
  }

  /**
   * Returns true if the member is this server: the local member id with the incarnation of this
   * server. The local member id with another incarnation is another life of the member.
   */
  private boolean isThisServer(final RaftMember member) {
    return member.memberId().equals(localMember.memberId())
        && member.incarnation() == getLocalIncarnation();
  }

  /**
   * @return A list remote members which participate in voting, i.e. are active.
   */
  public Set<RaftMember> getVotingMembers() {
    return remoteActiveMembers.stream()
        .map(RaftMemberContext::getMember)
        .collect(Collectors.toSet());
  }

  /**
   * @return A list of remote members that a leader should replicate to.
   */
  public Set<RaftMemberContext> getReplicationTargets() {
    return replicationTargets;
  }

  /**
   * @return true if the given member is part of the cluster, false otherwise
   */
  public boolean isMember(final MemberId memberId) {
    // Configuration-derived rather than context-derived: remoteMemberContexts keeps a removed
    // member alive as a replication target until the removal commits (see updateConfiguration),
    // but such a member must not become a valid leadership-transfer target (its only caller,
    // LeaderRole.onTransfer) during that window - membership-blind votes could actually elect it
    // into a configuration that no longer includes it.
    return localMember.memberId().equals(memberId)
        || (configuration != null && configuration.hasMember(memberId));
  }

  /**
   * @return true if the current configuration is a join consensus configuration.
   */
  public boolean inJointConsensus() {
    return configuration.requiresJointConsensus();
  }

  public Configuration getConfiguration() {
    return configuration;
  }

  /**
   * Returns the term that identifies the current configuration in a {@code ReconfigureRequest},
   * which {@code LeaderRole#onReconfigure} validates against the leader's own view of it.
   *
   * <p>{@link Configuration#term()} alone is ambiguous: a member that appended or recovered the
   * configuration entry stores the term the entry was appended in, while a member that learned the
   * configuration from a {@code ConfigureRequest} stores the leadership term it was disseminated
   * under - {@code ConfigureRequest} carries the leader's then-current term, which is also what
   * tracks the leader. Whenever an election happened between appending and disseminating a
   * configuration, the two differ, and a requester and a leader that learned the same configuration
   * in different ways would never agree on its term, so every reconfiguration would be rejected as
   * stale forever. Both sides therefore derive the term from the configuration entry in their own
   * log, which is unambiguous, and only fall back to the stored term when that entry is not
   * available - before the entry arrived, or after compaction or a snapshot install removed it.
   * Before the entry arrives, a mismatch is transient and the rejected request is safe to retry.
   * After the entry was removed, no entry can correct the stored term.
   *
   * <p>The initial configuration at index 0 has no entry, and its term is always 0. Older versions
   * can store another term for it, and no entry can correct that term. So this method returns 0.
   */
  public long getConfigurationTerm() {
    final var currentConfiguration = configuration;
    if (currentConfiguration.index() == 0) {
      return 0;
    }
    try (final var reader = raft.getLog().openUncommittedReader()) {
      reader.seek(currentConfiguration.index());
      if (reader.hasNext()) {
        final var entry = reader.next();
        if (entry.index() == currentConfiguration.index()
            && entry.entry() instanceof ConfigurationEntry) {
          return entry.term();
        }
      }
    } catch (final Exception e) {
      LOGGER.warn(
          "Failed to read the term of the configuration entry at index {}, falling back to the stored term {}",
          currentConfiguration.index(),
          currentConfiguration.term(),
          e);
    }
    return currentConfiguration.term();
  }

  public RaftContext getContext() {
    return raft;
  }

  public VoteQuorum getVoteQuorum(final Consumer<Boolean> callback) {
    final VoteQuorum quorum;
    if (configuration.requiresJointConsensus()) {
      quorum =
          JointConsensusVoteQuorum.ofMembers(
              callback,
              activeMembers(configuration.oldMembers()),
              activeMembers(configuration.newMembers()));
    } else {
      quorum = SimpleVoteQuorum.ofMembers(callback, activeMembers(configuration.newMembers()));
    }
    quorum.succeed(localMember.memberId(), getLocalIncarnation());
    return quorum;
  }

  private static Collection<RaftMember> activeMembers(final Collection<RaftMember> members) {
    return members.stream().filter(member -> member.getType() == Type.ACTIVE).toList();
  }

  /**
   * Applies the newest configuration entry from the log if it is newer than the current
   * configuration. Configurations take effect as soon as they are appended, so the newest
   * configuration entry in the log is authoritative, whether it is committed or not.
   */
  public void reloadConfigurationFromLog() {
    raft.checkThread();
    final var currentConfiguration = configuration;
    // Entries covered by the current configuration or the commit index can be skipped: the
    // configuration guard ignores older indexes anyway, and a committed configuration entry is
    // always persisted before the commit index that covers it, so it is already reflected in the
    // current configuration. Without a current configuration (the join path and members without a
    // meta store), the whole log has to be searched.
    final var firstIndexToSearch =
        currentConfiguration == null
            ? 0
            : Math.max(currentConfiguration.index(), raft.getCommitIndex()) + 1;
    newestConfigurationEntry(firstIndexToSearch, Long.MAX_VALUE)
        .ifPresent(
            newest -> {
              LOGGER.info(
                  "Reloading configuration {} from log entry at index {}", newest, newest.index());
              configure(newest);
            });
  }

  /**
   * Applies the stored committed configuration if there is no configuration yet, if the current one
   * is older, or if the current one is newer and so not committed. A newer one remains when the
   * whole log was reset, for example to install a snapshot: no entry remains, so every
   * configuration newer than the stored one has lost its entry, whatever its index is compared to
   * the new first index of the log.
   */
  public void reloadStoredConfiguration() {
    raft.checkThread();
    final var storedConfiguration = raft.getMetaStore().loadConfiguration();
    if (storedConfiguration == null) {
      return;
    }
    if (configuration == null || configuration.index() < storedConfiguration.index()) {
      updateConfiguration(storedConfiguration);
      committedConfiguration = storedConfiguration;
      // the stored configuration is committed, so the members it removed are gone
      pruneMembersNotInConfiguration();
      publishConfiguration();
    } else if (configuration.index() > storedConfiguration.index()) {
      revertConfiguration(storedConfiguration, true);
    }
  }

  /**
   * Drops the current configuration if the log entry it was taken from is gone, for example after
   * the log was truncated. Configurations take effect as soon as they are appended, so a
   * configuration without its entry must be dropped. Otherwise this member keeps a configuration
   * that no log contains, commits it once the commit index passes its index and reports it to the
   * leader, which ignores it and never repairs it.
   *
   * @param lastRetainedIndex the index of the last entry remaining in the log
   */
  public void dropConfigurationsWithoutLogEntry(final long lastRetainedIndex) {
    raft.checkThread();
    if (configuration == null || configuration.index() <= lastRetainedIndex) {
      return;
    }

    // Committed configurations are never truncated, so the stored configuration is always a valid
    // fallback. A newer configuration entry that is still in the log takes precedence.
    final var storedConfiguration = raft.getMetaStore().loadConfiguration();
    // A configuration is stored when it commits, so committed entries do not need to be searched.
    final var firstIndexToSearch = raft.getCommitIndex() + 1;
    final var logged =
        firstIndexToSearch <= lastRetainedIndex && !raft.getLog().isEmpty()
            ? newestConfigurationEntry(firstIndexToSearch, lastRetainedIndex)
            : Optional.<Configuration>empty();
    if (logged.isPresent()) {
      revertConfiguration(logged.get(), false);
    } else if (storedConfiguration != null) {
      revertConfiguration(storedConfiguration, true);
    } else {
      LOGGER.warn(
          "Cannot drop configuration {}, no stored or logged configuration to fall back to",
          configuration);
    }
  }

  /**
   * Returns the newest configuration entry in the log between the given indexes, both inclusive. An
   * index of 0 as first index searches from the start of the log.
   */
  private Optional<Configuration> newestConfigurationEntry(
      final long firstIndex, final long lastIndex) {
    // The reader needs to be uncommitted because the configuration entry might not be committed yet
    // on this node, but committed on the leader already.
    try (final var reader = raft.getLog().openUncommittedReader()) {
      if (firstIndex > 0) {
        reader.seek(firstIndex);
      }
      Configuration newest = null;
      while (reader.hasNext()) {
        final var entry = reader.next();
        if (entry.index() > lastIndex) {
          break;
        }
        if (entry.entry() instanceof final ConfigurationEntry configurationEntry) {
          newest =
              new Configuration(
                  entry.index(),
                  entry.term(),
                  configurationEntry.timestamp(),
                  configurationEntry.newMembers(),
                  configurationEntry.oldMembers(),
                  false,
                  configurationEntry.fenced(),
                  configurationEntry.membershipVersion());
        }
      }
      return Optional.ofNullable(newest);
    }
  }

  private void revertConfiguration(final Configuration target, final boolean stored) {
    LOGGER.info("Reverting configuration {} to {}", configuration, target);
    final var initialType = localMember.getType();
    updateConfiguration(target);
    if (stored) {
      // The stored configuration is committed even when the commit index is below its index: a
      // forced configuration has no entry, and a crash can come between the two stores.
      committedConfiguration = target;
    }
    if (raft.getCommitIndex() >= target.index()) {
      // Prunes the members of the dropped configuration, applies the local member type and stores
      // the configuration if it is newer than the stored one.
      commitCurrentConfiguration();
    } else {
      // The members of the dropped configuration were kept as replication targets until the outcome
      // of a configuration is decided. For the dropped one it is decided now.
      pruneMembersNotInConfiguration();
      if (initialType != localMember.getType()) {
        raft.transition(localMember.getType());
      }
      publishConfiguration();
    }
  }

  /**
   * Configures the cluster state.
   *
   * @param configuration The cluster configuration.
   */
  public void configure(final Configuration configuration) {
    checkNotNull(configuration, "configuration cannot be null");

    // If the configuration index is less than the currently configured index, ignore it.
    // Configurations can be persisted and applying old configurations can revert newer
    // configurations.
    final var currentConfig = this.configuration;
    if (currentConfig != null && configuration.index() <= currentConfig.index()) {
      return;
    }

    final var initialType = localMember.getType();
    updateConfiguration(configuration);
    final var newType = localMember.getType();
    if (initialType.ordinal() < newType.ordinal()) {
      // Promotions transition at append, unlike demotions/removals which transition at commit
      // (see commitCurrentConfiguration). Delaying PASSIVE->ACTIVE to commit has a liveness
      // counterexample: if the promoted member holds the longest log and the leader dies before
      // C-new commits, C-new's majority may require the promoted member's vote, and the
      // log-up-to-date check (dissertation §4.1) makes every other member unelectable - so it
      // must be able to stand for election under its appended configuration. Likewise, deferring
      // INACTIVE->PASSIVE would stall log catch-up, since only PassiveRole accepts appends.
      raft.transition(localMember.getType());
    }

    // Store the configuration if it's already committed. A forced configuration has no log entry
    // that could commit it, so it is stored right away. Otherwise a restart forgets a force that
    // already succeeded.
    if (configuration.force() || raft.getCommitIndex() >= configuration.index()) {
      commitCurrentConfiguration();
    }
    // Published after the store: a forced configuration counts as committed, so a listener must
    // not hear of it before a restart would still have it.
    publishConfiguration();
  }

  private void updateConfiguration(final Configuration configuration) {
    final var time = Instant.ofEpochMilli(configuration.time());

    final var membersInNewConfiguration = configuration.allMembers();

    // Update the local member's type if it has changed
    if (!membersInNewConfiguration.contains(localMember)) {
      localMember.update(Type.INACTIVE, time);
    }

    final var membersToRemove =
        remoteMemberContexts.values().stream()
            .map(RaftMemberContext::getMember)
            .filter(Predicate.not(membersInNewConfiguration::contains))
            .toList();
    if (configuration.force()) {
      // A forced configuration is authoritative without waiting for a commit: the orchestrator
      // that issues it (ReconfigurationHelper.triggerForceConfigure) wins its election before this
      // server would ever reach commitCurrentConfiguration, so deferring pruning to commit would
      // keep presumably-dead members as replication targets of the new leader.
      for (final var member : membersToRemove) {
        removeMemberContext(member);
      }
    } else {
      // raft.pdf §6: servers removed by a reconfiguration may only be shut down once the new
      // configuration commits. Keep their contexts and replication targets alive here - they are
      // fully pruned in commitCurrentConfiguration() once the outcome is decided - so the leader
      // keeps replicating and heartbeating to a removed member while its fate is still undecided,
      // keeping it reachable and its election timer quiet. Only the active-voting bookkeeping,
      // which election/quorum logic reads at append time, is updated immediately.
      for (final var member : membersToRemove) {
        final var context = remoteMemberContexts.get(member.memberId());
        if (context != null && remoteActiveMembers.remove(context)) {
          hasRemoteActiveMembers = !remoteActiveMembers.isEmpty();
        }
      }
    }

    // Add or update contexts for members in the new configuration
    for (final var member : membersInNewConfiguration) {
      updateMemberContext(member, time);
    }
    // A member that the joint configuration has in the old and in the new members, with different
    // incarnations, has one context: it follows the new members.
    configuration.oldMembers().forEach(this::followIncarnation);
    configuration.newMembers().forEach(this::followIncarnation);
    this.configuration = configuration;
  }

  private void followIncarnation(final RaftMember member) {
    final var context = remoteMemberContexts.get(member.memberId());
    if (context != null && !context.matchesIncarnation(member)) {
      // what the context knows of the replication, it knows of the previous life of the member
      context.getMember().setIncarnation(member.incarnation());
      context.resetState(raft.getLog());
      // the new life has none of the configurations of the previous one
      context.setConfigTerm(0);
      context.setConfigIndex(0);
    }
  }

  private void removeMemberContext(final RaftMember member) {
    final var memberId = member.memberId();
    final var context = remoteMemberContexts.get(memberId);
    if (context != null) {
      context.close();
      remoteMemberContexts.remove(memberId);
      remoteActiveMembers.remove(context);
      replicationTargets.remove(context);
      hasRemoteActiveMembers = !remoteActiveMembers.isEmpty();
    }
  }

  private void updateMemberContext(final RaftMember member, final Instant time) {
    if (member.equals(localMember)) {
      localMember.update(member.getType(), time);
      return;
    }

    // Lookup context or create a new one.
    final var context =
        remoteMemberContexts.computeIfAbsent(
            member.memberId(),
            memberId ->
                new RaftMemberContext(
                    new DefaultRaftMember(memberId, member.getType(), time, member.incarnation()),
                    this,
                    raft.getMaxAppendsPerFollower()));

    // If the member type has changed, update the member type and reset its state.
    if (context.getMember().getType() != member.getType()) {
      context.getMember().update(member.getType(), time);
      context.resetState(raft.getLog());
    }

    if (member.getType() == Type.ACTIVE) {
      remoteActiveMembers.add(context);
      hasRemoteActiveMembers = true;
    } else if (remoteActiveMembers.remove(context)) {
      hasRemoteActiveMembers = !remoteActiveMembers.isEmpty();
    }

    if (member.getType() != Type.INACTIVE) {
      replicationTargets.add(context);
    }
  }

  /**
   * Configure can arrive before its entry. A different leader can commit a no-op or another
   * configuration at that index without truncating anything on this replica. Resolve the actual
   * committed membership before persisting it or acting on a fence.
   */
  private void reconcileConfigurationAtCommit(final Configuration stored) {
    final var index = configuration.index();
    if (configuration.force()
        || index == 0
        || (stored != null && stored.index() >= index)
        || index < raft.getLog().getFirstIndex()) {
      return;
    }
    final var logged = newestConfigurationEntry(index, index);
    if (logged.isPresent() && logged.get().term() == configuration.term()) {
      return;
    }

    if (startedWithoutConfiguration || (stored == null && logged.isEmpty())) {
      // The retained prefix can contain a voter from an earlier incarnation. Only a new
      // passive admission can let this replica take part again.
      configuration = null;
      localMember.update(Type.INACTIVE, Instant.now());
      return;
    }
    updateConfiguration(
        logged.orElseGet(
            () -> newestConfigurationEntry(stored.index() + 1, index - 1).orElse(stored)));
  }

  /** Commit the current configuration to disk. */
  public void commitCurrentConfiguration() {
    final var storedConfiguration = raft.getMetaStore().loadConfiguration();
    if (raft.isSystemPartition()) {
      reconcileConfigurationAtCommit(storedConfiguration);
      if (configuration == null) {
        pruneMembersNotInConfiguration();
        raft.transition(Type.INACTIVE);
        publishConfiguration();
        return;
      }
    }
    if (storedConfiguration == null || storedConfiguration.index() < configuration.index()) {
      raft.getMetaStore().storeConfiguration(configuration);
    }
    committedConfiguration = configuration;
    if (hasLocalMember(configuration)) {
      startedWithoutConfiguration = false;
    }

    // Members kept alive as replication targets while the configuration was appended but not yet
    // committed (see updateConfiguration) can finally be shut down now (raft.pdf §6). This is
    // idempotent reconciliation: a forced configuration is already pruned by the time this runs,
    // and every caller (the commit-index hook, an already-committed or forced configure(), the
    // initial config, PassiveRole/InactiveRole onConfigure) may invoke this repeatedly for the same
    // configuration.
    pruneMembersNotInConfiguration();
    // Before the transition: a single voter becomes leader in it and appends a newer configuration,
    // which would replace this one before it is told.
    publishConfiguration();

    // Apply the configuration to the local server state.
    raft.transition(localMember.getType());

    // A committed entry that fences this incarnation ends it, whatever the type in the entry says.
    checkFencedByCommittedConfiguration();
  }

  private void pruneMembersNotInConfiguration() {
    final var membersInConfiguration =
        configuration == null ? Set.<RaftMember>of() : configuration.allMembers();
    final var membersToRemove =
        remoteMemberContexts.values().stream()
            .map(RaftMemberContext::getMember)
            .filter(Predicate.not(membersInConfiguration::contains))
            .toList();
    for (final var member : membersToRemove) {
      removeMemberContext(member);
    }
  }

  @Override
  public void close() {
    remoteMemberContexts.values().forEach(RaftMemberContext::close);
    localMember.close();
  }
}
