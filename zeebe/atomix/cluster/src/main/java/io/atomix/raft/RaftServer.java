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
package io.atomix.raft;

import static com.google.common.base.Preconditions.checkNotNull;
import static io.atomix.raft.RaftException.ConfigurationException;

import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.FencedMember;
import io.atomix.raft.cluster.MemberReplicationState;
import io.atomix.raft.cluster.RaftCluster;
import io.atomix.raft.cluster.RaftConfigurationView;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.impl.DefaultRaftServer;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.partition.RaftElectionConfig;
import io.atomix.raft.partition.RaftPartitionConfig;
import io.atomix.raft.protocol.RaftServerProtocol;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.log.RaftLog;
import io.atomix.raft.zeebe.EntryValidator;
import io.atomix.raft.zeebe.EntryValidator.NoopEntryValidator;
import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.util.health.FailureListener;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;

/**
 * Provides a standalone implementation of the <a href="http://raft.github.io/">Raft consensus
 * algorithm</a>.
 *
 * <p>To create a new server, use the server {@link RaftServer.Builder}. Servers require cluster
 * membership information in order to perform communication. Each server must be provided a local
 * {@link MemberId} to which to bind the internal {@link io.atomix.raft.protocol.RaftServerProtocol}
 * and a set of addresses for other members in the cluster.
 *
 * <h2>State machines</h2>
 *
 * State machines are provided in a factory to allow servers to transition between stateful and
 * stateless states.
 *
 * <pre>{@code
 * Address address = new Address("123.456.789.0", 5000);
 * Collection<Address> members = Arrays.asList(new Address("123.456.789.1", 5000), new Address("123.456.789.2", 5000));
 *
 * RaftServer server = RaftServer.builder(address)
 *   .withStateMachine(MyStateMachine::new)
 *   .build();
 *
 * }</pre>
 *
 * Raft relies upon determinism to ensure consistency throughout the cluster, so <em>it is
 * imperative that each server in a cluster have the same state machine with the same commands.</em>
 * State machines are provided to the server as a {@link Supplier factory} to allow servers to
 * {@link RaftMember#promote(RaftMember.Type) transition} between stateful and stateless states.
 *
 * <h2>Storage</h2>
 *
 * By default, the log is stored on disk, but users can override the default {@link RaftStorage}
 * configuration via {@link RaftServer.Builder#withStorage(RaftStorage)}.
 *
 * <pre>{@code
 * RaftServer server = RaftServer.builder(address)
 *   .withStateMachine(MyStateMachine::new)
 *   .withStorage(Storage.builder()
 *     .withDirectory(new File("logs"))
 *     .build())
 *   .build();
 * }</pre>
 *
 * Servers use the {@code Storage} object to manage the storage of cluster configurations, voting
 * information, and state machine snapshots in addition to logs. See the {@link RaftStorage}
 * documentation for more information.
 *
 * <h2>Bootstrapping the cluster</h2>
 *
 * Once a server has been built, it must be {@link #bootstrap() bootstrapped} to form a new cluster.
 *
 * <pre>{@code
 * CompletableFuture<RaftServer> future = server.bootstrap();
 * future.thenRun(() -> {
 *   System.out.println("Server bootstrapped!");
 * });
 *
 * }</pre>
 *
 * Alternatively, the bootstrapped cluster can include multiple servers by providing an initial
 * configuration to the {@link #bootstrap(MemberId...)} method on each server. When bootstrapping a
 * multi-node cluster, the bootstrap configuration must be identical on all servers for safety.
 *
 * <pre>{@code
 * List<Address> cluster = Arrays.asList(
 *   new Address("123.456.789.0", 5000),
 *   new Address("123.456.789.1", 5000),
 *   new Address("123.456.789.2", 5000)
 * );
 *
 * CompletableFuture<RaftServer> future = server.bootstrap(cluster);
 * future.thenRun(() -> {
 *   System.out.println("Cluster bootstrapped");
 * });
 *
 * }</pre>
 *
 * @see RaftStorage
 */
public interface RaftServer {

  /**
   * Returns a new Raft server builder using the default host:port.
   *
   * <p>The server will be constructed at 0.0.0.0:8700.
   *
   * @return The server builder.
   */
  static Builder builder() {
    try {
      final InetAddress address = InetAddress.getByName("0.0.0.0");
      return builder(MemberId.from(address.getHostName()));
    } catch (final UnknownHostException e) {
      throw new ConfigurationException(e, "Cannot configure local node %s", e.getMessage());
    }
  }

  /**
   * Returns a new Raft server builder.
   *
   * <p>The provided {@link MemberId} is the address to which to bind the server being constructed.
   *
   * @param localMemberId The local node identifier.
   * @return The server builder.
   */
  static Builder builder(final MemberId localMemberId) {
    return new DefaultRaftServer.Builder(localMemberId);
  }

  /**
   * Returns the server name.
   *
   * <p>The server name is provided to the server via the {@link Builder#withName(String) builder
   * configuration}. The name is used internally to manage the server's on-disk state. {@link
   * RaftLog Log}, {@code snapshot}, and {@link io.atomix.raft.storage.system.MetaStore
   * configuration} files stored on disk use the server name as the prefix.
   *
   * @return The server name.
   */
  String name();

  /**
   * Returns the server's cluster configuration.
   *
   * <p>The {@link RaftCluster} is representative of the server's current view of the cluster
   * configuration. The first time the server is {@link #bootstrap() started}, the cluster
   * configuration will be initialized using the {@link MemberId} list provided to the server {@link
   * #builder(MemberId) builder}
   *
   * @return The server's cluster configuration.
   */
  RaftCluster cluster();

  /**
   * Adds a role change listener.
   *
   * @param listener The role change listener that consumes the role and the raft term.
   */
  void addRoleChangeListener(RaftRoleChangeListener listener);

  /**
   * Removes a role change listener.
   *
   * @param listener The role change listener to remove.
   */
  void removeRoleChangeListener(RaftRoleChangeListener listener);

  /**
   * Adds a listener that is called, on the Raft thread, when this member is fenced: its own
   * incarnation is on the fence list of a committed configuration of the system partition, or a
   * member rejected a request of it as fenced, or the leader sent it the fenced notice. The member
   * is inactive then.
   */
  void addFencedListener(Runnable listener);

  /**
   * Adds a listener that is called, on the Raft thread, each time the configuration of this member
   * changes: when one is appended, received, reverted or committed. It does not get the
   * configuration that the member already has; read that with {@link #configuration()}.
   *
   * <p>A joint configuration that a later one replaced before it committed is never reported as
   * committed. The listener gets null when the member drops the only configuration it had, and is
   * inactive until it is admitted again.
   */
  void addConfigurationListener(Consumer<@Nullable RaftConfigurationView> listener);

  /** Removes a configuration listener. */
  void removeConfigurationListener(Consumer<@Nullable RaftConfigurationView> listener);

  /**
   * Reads the current configuration of this member: the typed members with their incarnations, the
   * fence list, the membership version, the index, the term and, during a joint change, the old
   * members. Completes with null if the member has no configuration yet.
   */
  CompletableFuture<@Nullable RaftConfigurationView> configuration();

  /**
   * Reads the configuration of the leader of the system partition through another member, which
   * relays the request to the leader that it knows. A member of a data partition fails it.
   *
   * <p>The future fails with a {@link RaftException.NoLeader} when no leader is known, the leader
   * could not confirm its leadership with a quorum, or the answer is older than the configuration
   * that this member committed. It also fails when the member or the leader cannot be reached; a
   * member on an older version, which does not know the request, behaves like an unreachable one.
   * In all these cases the caller retries, through the same member or another one.
   *
   * <p>It fails with a {@code FencedException} when the incarnation of this member is on the
   * committed fence list; this member then becomes inactive and the fenced listeners are called.
   * For a member that left or was replaced, this is the signal that its removal has committed, as
   * only the configuration that ends the joint phase adds it to the fence list.
   *
   * @param through the member to ask, not this one
   */
  CompletableFuture<RaftConfigurationView> readLeaderConfiguration(MemberId through);

  /**
   * Reads what the leader knows of the replication to each remote member: the match index and the
   * time of the last answer, for each member with its incarnation. The leader itself is not
   * included, and a removed member can still appear until its removal commits. Completes with an
   * empty list on a server that is not the leader, which does not replicate.
   */
  CompletableFuture<List<MemberReplicationState>> replicationState();

  /** Adds a failure listener */
  void addFailureListener(FailureListener listener);

  /** Removes a failure listener */
  void removeFailureListener(FailureListener listener);

  /**
   * Bootstraps a single-node cluster.
   *
   * <p>Bootstrapping a single-node cluster results in the server forming a new cluster to which
   * additional servers can be joined.
   *
   * <p>Only {@link RaftMember.Type#ACTIVE} members can be included in a bootstrap configuration. If
   * the local server is not initialized as an active member, it cannot be part of the bootstrap
   * configuration for the cluster.
   *
   * <p>When the cluster is bootstrapped, the local server will be transitioned into the active
   * state and begin participating in the Raft consensus algorithm. When the cluster is first
   * bootstrapped, no leader will exist. The bootstrapped members will elect a leader amongst
   * themselves.
   *
   * <p>It is critical that all servers in a bootstrap configuration be started with the same exact
   * set of members. Bootstrapping multiple servers with different configurations may result in
   * split brain.
   *
   * <p>The {@link CompletableFuture} returned by this method will be completed once the cluster has
   * been bootstrapped, a leader has been elected, and the leader has been notified of the local
   * server's client configurations.
   *
   * @return A completable future to be completed once the cluster has been bootstrapped.
   */
  default CompletableFuture<RaftServer> bootstrap() {
    return bootstrap(Collections.emptyList());
  }

  /**
   * Bootstraps the cluster using the provided cluster configuration.
   *
   * <p>Bootstrapping the cluster results in a new cluster being formed with the provided
   * configuration. The initial nodes in a cluster must always be bootstrapped. This is necessary to
   * prevent split brain. If the provided configuration is empty, the local server will form a
   * single-node cluster.
   *
   * <p>Only {@link RaftMember.Type#ACTIVE} members can be included in a bootstrap configuration. If
   * the local server is not initialized as an active member, it cannot be part of the bootstrap
   * configuration for the cluster.
   *
   * <p>When the cluster is bootstrapped, the local server will be transitioned into the active
   * state and begin participating in the Raft consensus algorithm. When the cluster is first
   * bootstrapped, no leader will exist. The bootstrapped members will elect a leader amongst
   * themselves.
   *
   * <p>It is critical that all servers in a bootstrap configuration be started with the same exact
   * set of members. Bootstrapping multiple servers with different configurations may result in
   * split brain.
   *
   * <p>The {@link CompletableFuture} returned by this method will be completed once the cluster has
   * been bootstrapped, a leader has been elected, and the leader has been notified of the local
   * server's client configurations.
   *
   * @param cluster The bootstrap cluster configuration.
   * @return A completable future to be completed once the cluster has been bootstrapped.
   */
  CompletableFuture<RaftServer> bootstrap(Collection<MemberId> cluster);

  /**
   * Bootstraps the cluster with typed members, see {@link
   * io.atomix.raft.cluster.RaftCluster#bootstrap(Map)}.
   *
   * @param members the members of the initial configuration with their types
   * @return A completable future to be completed once the cluster has been bootstrapped.
   */
  CompletableFuture<RaftServer> bootstrap(Map<MemberId, Type> members);

  /**
   * Bootstraps the cluster using the provided cluster configuration.
   *
   * <p>Bootstrapping the cluster results in a new cluster being formed with the provided
   * configuration. The initial nodes in a cluster must always be bootstrapped. This is necessary to
   * prevent split brain. If the provided configuration is empty, the local server will form a
   * single-node cluster.
   *
   * <p>Only {@link RaftMember.Type#ACTIVE} members can be included in a bootstrap configuration. If
   * the local server is not initialized as an active member, it cannot be part of the bootstrap
   * configuration for the cluster.
   *
   * <p>When the cluster is bootstrapped, the local server will be transitioned into the active
   * state and begin participating in the Raft consensus algorithm. When the cluster is first
   * bootstrapped, no leader will exist. The bootstrapped members will elect a leader amongst
   * themselves.
   *
   * <p>It is critical that all servers in a bootstrap configuration be started with the same exact
   * set of members. Bootstrapping multiple servers with different configurations may result in
   * split brain.
   *
   * <p>The {@link CompletableFuture} returned by this method will be completed once the cluster has
   * been bootstrapped, a leader has been elected, and the leader has been notified of the local
   * server's client configurations.
   *
   * @param members The bootstrap cluster configuration.
   * @return A completable future to be completed once the cluster has been bootstrapped.
   */
  default CompletableFuture<RaftServer> bootstrap(final MemberId... members) {
    return bootstrap(Arrays.asList(members));
  }

  /**
   * Starts this raft server by joining an existing replication group as an {@link
   * RaftMember.Type#ACTIVE} member. A {@link io.atomix.raft.protocol.JoinRequest} is sent to an
   * arbitrary member of the cluster.
   *
   * @param cluster a list of member ids that are part of the cluster and assist in joining.
   * @return A completable future to be completed once the server has joined the cluster.
   */
  default CompletableFuture<RaftServer> join(final Collection<MemberId> cluster) {
    return join(Type.ACTIVE, cluster);
  }

  /**
   * Starts this raft server by joining an existing replication group as a member of the given type.
   * A {@link io.atomix.raft.protocol.JoinRequest} is sent to an arbitrary member of the cluster.
   *
   * @param type the type the member joins as: {@link RaftMember.Type#ACTIVE} for a one-shot voting
   *     join (current production behavior), {@link RaftMember.Type#PROMOTABLE} for the two-phase
   *     learner flow where the member is caught up first and promoted to ACTIVE in a second
   *     configuration change. {@link RaftMember.Type#INACTIVE} is rejected.
   * @param cluster a list of member ids that are part of the cluster and assist in joining.
   * @return A completable future to be completed once the server has joined the cluster.
   */
  CompletableFuture<RaftServer> join(Type type, Collection<MemberId> cluster);

  /**
   * Starts this raft server without a configuration, as an {@link RaftMember.Type#INACTIVE} member
   * with an incarnation of its own. A server without data generates the incarnation and stores it
   * before it answers anything, so it has the same one when it starts again. The server does not
   * vote, poll or take entries until the leader sends it a configuration in which it is a {@link
   * RaftMember.Type#PASSIVE} member of this incarnation; it then becomes passive. It stores the
   * configuration only once it is committed: a server that restarts before that starts without a
   * configuration again. A server whose stored configuration has it starts from it instead.
   *
   * <p>The future completes when the server has started, not when it has a configuration. It fails
   * while another server of the same storage directory exists that has not been shut down.
   *
   * @return A completable future to be completed once the server has started.
   */
  CompletableFuture<RaftServer> startWithoutConfiguration();

  /**
   * Starts this raft server by joining an existing replication group as an {@link
   * RaftMember.Type#ACTIVE} member. A {@link io.atomix.raft.protocol.JoinRequest} is sent to an
   * arbitrary member of the cluster.
   *
   * @param cluster a list of member ids that are part of the cluster and assist in joining.
   * @return A completable future to be completed once the server has joined the cluster.
   */
  default CompletableFuture<RaftServer> join(final MemberId... cluster) {
    return join(Arrays.asList(cluster));
  }

  /**
   * Requests to leave the replication group by sending a {@link
   * io.atomix.raft.protocol.LeaveRequest} to an arbitrary member of the cluster, as provided by the
   * {@link ClusterMembershipService}.
   *
   * @return A future to be completed successfully once the server has left the cluster.
   */
  CompletableFuture<RaftServer> leave();

  /**
   * Anoints the server to be leader if possible.
   *
   * @return a future to be completed once the server has been anointed
   */
  CompletableFuture<RaftServer> anoint();

  /**
   * Force configure the partition to remove all members which are not part of the given
   * membersToRetain.
   *
   * <p>This method is typically called to remove a set of unreachable members when there is no
   * leader.
   *
   * <p>In the system partition, the future fails with an {@link IllegalStateException} when the
   * member has no term yet, is fenced (its incarnation is on the fence list of the committed or the
   * pending configuration), or when the target is refused.
   *
   * @param membersToRetain The members to retain in the partition
   * @return a future to be completed once the server has been force configured
   */
  CompletableFuture<RaftServer> forceConfigure(Map<MemberId, Type> membersToRetain);

  /**
   * Force configure the partition to the given members, with their incarnations, and add the given
   * fence entries to the fence list. The fence list never shrinks. The configuration gets the given
   * membership version.
   *
   * <p>In the system partition, the request completes when the voters (the {@code ACTIVE} members
   * of the new configuration) have acknowledged it. Passive members get the request as well, but
   * their answer is not waited for, so that a passive member that is down does not stop a recovery.
   * The server that makes the call can be a passive member, and a retry with the same target is
   * accepted.
   *
   * <p>In the system partition, the future fails with an {@link IllegalStateException} when the
   * member has no term yet, is fenced (its incarnation is on the fence list of the committed or the
   * pending configuration), or when the target is refused or stale.
   *
   * <p>In the system partition, a target built from a configuration older than the own one, which
   * has the same membership version and is not forced, is a delayed one: the future completes
   * without a change if the own configuration has the same members and is committed outside a joint
   * phase, and fails otherwise, as it does while that configuration is not committed yet.
   *
   * @param members the members of the new configuration
   * @param fenced the fence entries to add
   * @param membershipVersion the membership version of the new configuration
   * @param basedOnConfigurationIndex the index of the configuration that the target was built from,
   *     which can be newer than the own one; the forced configuration gets a higher index, so that
   *     the members that have that configuration do not take the request for a delayed one. -1
   *     builds it from the own configuration; 0 is the index of the bootstrap configuration.
   * @return a future to be completed once the server has been force configured
   */
  CompletableFuture<RaftServer> forceConfigure(
      Collection<RaftMember> members,
      Collection<FencedMember> fenced,
      long membershipVersion,
      long basedOnConfigurationIndex);

  /**
   * Update priority of this server used for priority election. If priority election is not enabled,
   * this method has no effect. To get the desired result, priority of all replicas must be updated
   * accordingly. This method only updates the local server's priority.
   *
   * @param newPriority the priority to be set
   * @return a future to be completed when the new priority is applied
   */
  CompletableFuture<Void> reconfigurePriority(int newPriority);

  /**
   * Ensures that all records written to the log are flushed to disk
   *
   * @return a future which will be completed after the log is flushed to disk
   */
  CompletableFuture<Void> flushLog();

  /**
   * Shuts down the server without leaving the Raft cluster.
   *
   * @return A completable future to be completed once the server has been shutdown.
   */
  CompletableFuture<Void> shutdown();

  /**
   * Returns the current Raft context.
   *
   * @return the current Raft context
   */
  RaftContext getContext();

  /**
   * Returns the server's term.
   *
   * @return the server's term
   */
  long getTerm();

  /**
   * Returns whether the server is a follower.
   *
   * @return whether the server is a follower
   */
  default boolean isFollower() {
    return getRole() == Role.FOLLOWER;
  }

  /**
   * Returns the server role.
   *
   * <p>The initial state of a Raft server is {@link Role#INACTIVE}. Once the server is {@link
   * #bootstrap() started} and until it is explicitly shutdown, the server will be in one of the
   * active states - {@link Role#PASSIVE}, {@link Role#FOLLOWER}, {@link Role#CANDIDATE}, or {@link
   * Role#LEADER}.
   *
   * @return The server role.
   */
  Role getRole();

  /**
   * Returns whether the server is the leader.
   *
   * @return whether the server is the leader
   */
  default boolean isLeader() {
    return getRole() == Role.LEADER;
  }

  /**
   * Returns a boolean indicating whether the server is running.
   *
   * @return Indicates whether the server is running.
   */
  boolean isRunning();

  /**
   * Steps down from the current leadership, which means tries to transition directly to follower.
   */
  CompletableFuture<Void> stepDown();

  /**
   * Permanently prevents this server from starting elections: it neither polls nor campaigns, nor
   * accepts a TimeoutNow or anoint request, but it still grants votes and polls of other members.
   * The setting lives in memory as long as the server and is not undone. It does not step down a
   * current leader, use {@link #stepDown()} for that.
   *
   * @return a future that completes once the setting is in effect
   */
  CompletableFuture<Void> disallowCampaigning();

  /**
   * Hands leadership over to the given member without a rebalancing coordinator: it is sent
   * TimeoutNow until it takes over. If it does not, or a coordinated transfer is already running,
   * this server steps down instead, so it is no longer leader once the future completes. Does
   * nothing if this server is not the leader.
   *
   * @param target the member that should become leader
   * @return a future with the outcome of the promotion, {@link
   *     LeadershipTransferResult#LEADER_CHANGED} if this server was not leader
   */
  CompletableFuture<LeadershipTransferResult> handOffLeadershipTo(MemberId target);

  /**
   * Builds a single-use Raft server.
   *
   * <p>This builder should be used to programmatically configure and construct a new {@link
   * RaftServer} instance. The builder provides methods for configuring all aspects of a Raft
   * server. The {@code RaftServer.Builder} class cannot be instantiated directly. To create a new
   * builder, use one of the {@link RaftServer#builder(MemberId) server builder factory} methods.
   *
   * <pre>{@code
   * RaftServer.Builder builder = RaftServer.builder(address);
   *
   * }</pre>
   *
   * Once the server has been configured, use the {@link #build()} method to build the server
   * instance:
   *
   * <pre>{@code
   * RaftServer server = RaftServer.builder(address)
   *   ...
   *   .build();
   *
   * }</pre>
   *
   * The state machine is the component of the server that stores state and reacts to commands and
   * queries submitted by clients to the cluster. State machines are provided to the server in the
   * form of a state machine {@link Supplier factory} to allow the server to reconstruct its state
   * when necessary.
   *
   * <pre>{@code
   * RaftServer server = RaftServer.builder(address)
   *   .withStateMachine(MyStateMachine::new)
   *   .build();
   *
   * }</pre>
   */
  abstract class Builder implements io.atomix.utils.Builder<RaftServer> {

    protected String name;
    protected MemberId localMemberId;
    protected ClusterMembershipService membershipService;
    protected RaftServerProtocol protocol;
    protected RaftStorage storage;
    protected RaftThreadContextFactory threadContextFactory;
    protected Supplier<Random> randomFactory;
    protected EntryValidator entryValidator = new NoopEntryValidator();
    protected RaftElectionConfig electionConfig = RaftElectionConfig.ofDefaultElection();
    protected RaftPartitionConfig partitionConfig = new RaftPartitionConfig();
    protected PartitionId partitionId =
        new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 0);
    protected MeterRegistry meterRegistry;

    protected Builder(final MemberId localMemberId) {
      this.localMemberId = checkNotNull(localMemberId, "localMemberId cannot be null");
    }

    /**
     * Sets the server name.
     *
     * <p>The server name is used to
     *
     * @param name The server name.
     * @return The server builder.
     */
    public Builder withName(final String name) {
      this.name = checkNotNull(name, "name cannot be null");
      return this;
    }

    /**
     * Sets the cluster membership service.
     *
     * @param membershipService the cluster membership service
     * @return the server builder
     */
    public Builder withMembershipService(final ClusterMembershipService membershipService) {
      this.membershipService = checkNotNull(membershipService, "membershipService cannot be null");
      return this;
    }

    /**
     * Sets the server protocol.
     *
     * @param protocol The server protocol.
     * @return The server builder.
     */
    public Builder withProtocol(final RaftServerProtocol protocol) {
      this.protocol = checkNotNull(protocol, "protocol cannot be null");
      return this;
    }

    /**
     * Sets the storage module.
     *
     * @param storage The storage module.
     * @return The Raft server builder.
     * @throws NullPointerException if {@code storage} is null
     */
    public Builder withStorage(final RaftStorage storage) {
      this.storage = checkNotNull(storage, "storage cannot be null");
      return this;
    }

    /**
     * Sets the threadContextFactory used to create raft threadContext
     *
     * @param threadContextFactory The RaftThreadContextFactory
     * @return The Raft server builder.
     * @throws NullPointerException if {@code threadContextFactory} is null
     */
    public Builder withThreadContextFactory(final RaftThreadContextFactory threadContextFactory) {
      this.threadContextFactory =
          checkNotNull(threadContextFactory, "threadContextFactory cannot be null");
      return this;
    }

    public Builder withEntryValidator(final EntryValidator entryValidator) {
      this.entryValidator = entryValidator;
      return this;
    }

    public Builder withElectionConfig(final RaftElectionConfig electionConfig) {
      this.electionConfig = electionConfig;
      return this;
    }

    public Builder withPartitionConfig(final RaftPartitionConfig partitionConfig) {
      this.partitionConfig = partitionConfig;
      return this;
    }

    public Builder withPartitionId(final PartitionId partitionId) {
      this.partitionId = partitionId;
      return this;
    }

    public Builder withMeterRegistry(final MeterRegistry meterRegistry) {
      this.meterRegistry = meterRegistry;
      return this;
    }
  }

  class CancelledBootstrapException extends RuntimeException {
    public CancelledBootstrapException(final String message) {
      super(message);
    }
  }

  /**
   * Raft server state types.
   *
   * <p>States represent the context of the server's internal state machine. Throughout the lifetime
   * of a server, the server will periodically transition between states based on requests,
   * responses, and timeouts.
   *
   * @author <a href="http://github.com/kuujo">Jordan Halterman</a>
   */
  enum Role {

    /**
     * Represents the state of an inactive server.
     *
     * <p>All servers start in this state.
     */
    INACTIVE(false),

    /**
     * Represents the state of a server in the process of catching up its log.
     *
     * <p>Upon successfully joining an existing cluster, the server will transition to the passive
     * state and remain there until the leader determines that the server has caught up enough to be
     * promoted to a full member.
     */
    PASSIVE(false),

    /**
     * Represents the state of a server in the process of being promoted to an active voting member.
     */
    PROMOTABLE(false),

    /**
     * Represents the state of a server participating in normal log replication.
     *
     * <p>The follower state is a standard Raft state in which the server receives replicated log
     * entries from the leader.
     */
    FOLLOWER(true),

    /**
     * Represents the state of a server attempting to become the leader.
     *
     * <p>When a server in the follower state fails to receive communication from a valid leader for
     * some time period, the follower will transition to the candidate state. During this period,
     * the candidate requests votes from each of the other servers in the cluster. If the candidate
     * wins the election by receiving votes from a majority of the cluster, it will transition to
     * the leader state.
     */
    CANDIDATE(true),

    /**
     * Represents the state of a server which is actively coordinating and replicating logs with
     * other servers.
     *
     * <p>Leaders are responsible for handling and replicating writes from clients. Note that more
     * than one leader can exist at any given time, but Raft guarantees that no two leaders will
     * exist for the same term.
     */
    LEADER(true);

    private final boolean active;

    Role(final boolean active) {
      this.active = active;
    }

    /**
     * Returns whether the role is a voting Raft member role.
     *
     * @return whether the role is a voting member
     */
    public boolean active() {
      return active;
    }

    public boolean isLeader() {
      return this == LEADER;
    }
  }
}
