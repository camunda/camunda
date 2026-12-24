/*
 * Copyright 2018-present Open Networking Foundation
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
package io.atomix.cluster.protocol;

import static com.google.common.base.MoreObjects.toStringHelper;
import static io.atomix.utils.concurrent.Threads.namedThreads;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import io.atomix.cluster.BootstrapService;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import io.atomix.cluster.Node;
import io.atomix.cluster.discovery.NodeDiscoveryEvent;
import io.atomix.cluster.discovery.NodeDiscoveryEventListener;
import io.atomix.cluster.discovery.NodeDiscoveryService;
import io.atomix.cluster.impl.AddressSerializer;
import io.atomix.utils.Version;
import io.atomix.utils.event.AbstractListenerManager;
import io.atomix.utils.net.Address;
import io.atomix.utils.serializer.Namespace;
import io.atomix.utils.serializer.Namespaces;
import io.atomix.utils.serializer.Serializer;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** SWIM group membership protocol implementation. */
public class SwimMembershipProtocol
    extends AbstractListenerManager<GroupMembershipEvent, GroupMembershipEventListener>
    implements GroupMembershipProtocol {

  public static final Type TYPE = new Type();

  /**
   * Reported by a member which does not know its own instance ID: this is usually sent by a node
   * with a version before this field was introduced. Note that because of gossip, information about
   * an updated node might contain this value if it was sent by a node with an older version.
   */
  static final long UNKNOWN_INSTANCE_ID = 0L;

  private static final Logger LOGGER = LoggerFactory.getLogger("io.atomix.cluster.protocol.swim");
  private static final Logger GOSSIP_LOGGER =
      LoggerFactory.getLogger("io.atomix.cluster.protocol.swim.gossip");
  private static final Logger PROBE_LOGGER =
      LoggerFactory.getLogger("io.atomix.cluster.protocol.swim.probe");
  private static final Logger SYNC_LOGGER =
      LoggerFactory.getLogger("io.atomix.cluster.protocol.swim.sync");
  private static final Duration FAILURE_LOG_INTERVAL = Duration.ofSeconds(30);

  /**
   * How long we remember the last run of a removed member, in failure timeouts. A peer which still
   * tracks an earlier run keeps passing it on until its own failure detection or a newer update
   * drops it, which takes about one or two failure timeouts. The rest is a safety margin.
   */
  private static final int REMOVED_RUN_RETENTION_FACTOR = 6;

  private static final String MEMBERSHIP_SYNC = "atomix-membership-sync";
  private static final String MEMBERSHIP_GOSSIP = "atomix-membership-gossip";
  private static final String MEMBERSHIP_PROBE = "atomix-membership-probe";
  private static final String MEMBERSHIP_PROBE_REQUEST = "atomix-membership-probe-request";
  private static final Serializer SERIALIZER =
      Serializer.using(
          new Namespace.Builder()
              .register(Namespaces.BASIC)
              .nextId(Namespaces.BEGIN_USER_CUSTOM_ID)
              .register(MemberId.class)
              .register(new AddressSerializer(), Address.class)
              .register(ImmutableMember.class)
              .register(State.class)
              .register(ImmutablePair.class)
              .name("ClusterMembershipService")
              .build());

  private final SwimMembershipProtocolConfig config;

  /**
   * Identifies this run of the local member, so that a member which restarts fast enough to keep
   * its ID and to never be reported as failed is still recognised as a new member. Held per
   * protocol instance rather than per JVM so that several members can run in one JVM, as tests do.
   */
  private final long localInstanceId;

  private final AtomicBoolean started = new AtomicBoolean();
  private final Map<MemberId, SwimMember> members = Maps.newConcurrentMap();

  /**
   * The last run of each member we removed, so that a late update about an earlier run of the same
   * member does not add it back with the values of a run that is gone.
   */
  private final Map<MemberId, RemovedRun> removedRuns = Maps.newConcurrentMap();

  private final List<SwimMember> randomMembers = Lists.newCopyOnWriteArrayList();
  private final Map<MemberId, ImmutableMember> updates = new LinkedHashMap<>();
  private final List<SwimMember> syncMembers = new ArrayList<>();
  private final ScheduledExecutorService swimScheduler;
  private final ExecutorService eventExecutor;
  private final AtomicInteger probeCounter = new AtomicInteger();

  // Probes and syncs run every few seconds or less, so a peer that stays unreachable would log a
  // warning with a stack trace each time. Each failure kind gets its own throttle so that one does
  // not hide the other, per protocol instance so that members in one JVM do not hide each other.
  private final Logger probeFailureLogger = new ThrottledLogger(PROBE_LOGGER, FAILURE_LOG_INTERVAL);
  private final Logger syncFailureLogger = new ThrottledLogger(SYNC_LOGGER, FAILURE_LOG_INTERVAL);
  private NodeDiscoveryService discoveryService;
  private BootstrapService bootstrapService;
  private SwimMember localMember;
  private volatile Properties localProperties = new Properties();
  private final Object publishedLocalMemberLock = new Object();
  private ScheduledFuture<?> gossipFuture;
  private ScheduledFuture<?> probeFuture;
  private ScheduledFuture<?> syncFuture;
  private final BiFunction<Address, byte[], CompletableFuture<byte[]>> probeRequestHandler =
      (address, payload) ->
          handleProbeRequest(SERIALIZER.decode(payload)).thenApply(SERIALIZER::encode);
  private final NodeDiscoveryEventListener discoveryEventListener = this::handleDiscoveryEvent;
  private final SwimMembershipProtocolMetrics swimMembershipProtocolMetrics;
  private final BiFunction<Address, byte[], byte[]> syncHandler =
      (address, payload) -> SERIALIZER.encode(handleSync(SERIALIZER.decode(payload)));
  private final BiConsumer<Address, byte[]> gossipListener =
      (address, payload) -> handleGossipUpdates(SERIALIZER.decode(payload));
  private final BiFunction<Address, byte[], byte[]> probeHandler =
      (address, payload) -> SERIALIZER.encode(handleProbe(SERIALIZER.decode(payload)));

  SwimMembershipProtocol(
      final SwimMembershipProtocolConfig config,
      final String actorSchedulerName,
      final MeterRegistry registry) {
    this(config, actorSchedulerName, registry, null);
  }

  /**
   * Only for tests, which need to pretend to be a member that reports no instance ID at all, i.e.
   * one running a version predating the field.
   */
  @VisibleForTesting
  SwimMembershipProtocol(
      final SwimMembershipProtocolConfig config,
      final String actorSchedulerName,
      final MeterRegistry registry,
      @Nullable final Long localInstanceId) {
    this.config = config;
    // the low bit is set so a generated instance ID can never collide with UNKNOWN_INSTANCE_ID
    this.localInstanceId =
        localInstanceId != null ? localInstanceId : ThreadLocalRandom.current().nextLong() | 1L;
    swimMembershipProtocolMetrics = new SwimMembershipProtocolMetrics(registry);

    LOGGER.debug("Starting SwimMembership protocol with instanceId {}", this.localInstanceId);

    swimScheduler =
        Executors.newSingleThreadScheduledExecutor(
            namedThreads("atomix-cluster-heartbeat-sender", LOGGER, actorSchedulerName));
    eventExecutor =
        Executors.newSingleThreadExecutor(
            namedThreads("atomix-cluster-events", LOGGER, actorSchedulerName));
  }

  private boolean reactOnStatusChange(
      final ImmutableMember member, final SwimMember swimMember, boolean updated) {
    if (member.state().ordinal() > swimMember.getState().ordinal()) {
      swimMember.setState(member.state());

      // If the updated state is SUSPECT, post a REACHABILITY_CHANGED event and record an update.
      if (member.state() == State.SUSPECT) {
        LOGGER.info("{} - Member unreachable {}", localMember.id(), swimMember);
        post(
            new GroupMembershipEvent(
                GroupMembershipEvent.Type.REACHABILITY_CHANGED, swimMember.copy()));
        if (config.isNotifySuspect()) {
          gossip(swimMember, Lists.newArrayList(swimMember.copy()));
        }
      }
      // If the updated state is DEAD, post a REACHABILITY_CHANGED event if necessary, then post a
      // MEMBER_REMOVED
      // event and record an update.
      else if (member.state() == State.DEAD) {
        tryRemoveMember(swimMember);
      }
      recordUpdate(swimMember.copy());
      updated = true;
    }
    return updated;
  }

  /**
   * Creates a new bootstrap provider builder.
   *
   * @return a new bootstrap provider builder
   */
  public static SwimMembershipProtocolBuilder builder(final MeterRegistry registry) {
    return new SwimMembershipProtocolBuilder(registry);
  }

  @Override
  public SwimMembershipProtocolConfig config() {
    return config;
  }

  @Override
  public Set<Member> getMembers() {
    return ImmutableSet.copyOf(members.values());
  }

  @Override
  public Member getMember(final MemberId memberId) {
    return members.get(memberId);
  }

  @Override
  public Member getMember(final Address address) {
    for (final SwimMember member : members.values()) {
      if (member.address().equals(address)) {
        return member;
      }
    }
    return null;
  }

  @Override
  public CompletableFuture<Void> join(
      final BootstrapService bootstrap, final NodeDiscoveryService discovery, final Member member) {
    if (started.compareAndSet(false, true)) {
      bootstrapService = bootstrap;
      discoveryService = discovery;
      localMember =
          new SwimMember(
              member.id(),
              member.nodeVersion(),
              member.address(),
              member.zone(),
              member.rack(),
              member.host(),
              member.properties(),
              member.version(),
              System.currentTimeMillis(),
              localInstanceId);
      localProperties.putAll(localMember.properties());
      discoveryService.addListener(discoveryEventListener);

      // we need to add our local node to the member list,
      // to share the mapping between node id and address in the cluster
      localMember.setState(State.ALIVE);
      members.put(localMember.id(), localMember);
      post(new GroupMembershipEvent(GroupMembershipEvent.Type.MEMBER_ADDED, localMember));

      LOGGER.debug("Nodes from discovery service {}", discoveryService.getNodes());

      registerHandlers();

      scheduleGossip();
      scheduleProbe();
      scheduleSync();

      LOGGER.info("Started");
    }
    return CompletableFuture.completedFuture(null);
  }

  @Override
  public CompletableFuture<Void> leave(final Member member) {
    if (started.compareAndSet(true, false)) {
      discoveryService.removeListener(discoveryEventListener);
      gossipFuture.cancel(false);
      probeFuture.cancel(false);
      syncFuture.cancel(false);
      swimScheduler.shutdownNow();
      eventExecutor.shutdownNow();
      LOGGER.info("{} - Member deactivated: {}", localMember.id(), localMember);
      localMember.setState(State.DEAD);
      members.clear();
      unregisterHandlers();
      LOGGER.info("Stopped");
    }
    return CompletableFuture.completedFuture(null);
  }

  @Override
  protected void post(final GroupMembershipEvent event) {
    eventExecutor.execute(() -> super.post(event));
  }

  public boolean isStarted() {
    return started.get();
  }

  /** Checks the local member metadata for changes. */
  private void checkMetadata() {
    final var liveProperties = localMember.properties();
    if (liveProperties.equals(localProperties)) {
      return;
    }

    final var currentProperties = (Properties) liveProperties.clone();
    // The properties of the local member are mutated in place by other components, e.g. to publish
    // partition roles and health. Listeners are notified asynchronously, so they must observe
    // exactly the properties we diffed against here: if they read the live properties instead, a
    // change applied and reverted before the next check is observed but never published again,
    // leaving those listeners permanently stale.
    final ImmutableMember snapshot;
    synchronized (publishedLocalMemberLock) {
      localProperties = currentProperties;
      localMember.setIncarnationNumber(localMember.getIncarnationNumber() + 1);
      snapshot = localMember.copy(currentProperties);
    }
    LOGGER.debug("{} - Detected local properties change {}", localMember.id(), currentProperties);
    post(new GroupMembershipEvent(GroupMembershipEvent.Type.METADATA_CHANGED, snapshot));
    recordUpdate(snapshot);
  }

  /**
   * Returns the local member as it was last published by {@link #checkMetadata()}. Peers adopt the
   * properties of a member only together with a higher incarnation number, so whatever we tell them
   * about ourselves, e.g. in probes and syncs which can overtake the gossip of a change, must carry
   * the properties published with our current incarnation number. Sending the live properties
   * instead could hand a peer a change which is reverted before the next check; as the revert is
   * never published, the peer would keep that intermediate value forever.
   */
  private ImmutableMember publishedLocalMember() {
    synchronized (publishedLocalMemberLock) {
      return localMember.copy(localProperties);
    }
  }

  /**
   * Updates the state for the given member. Package private so that tests can reproduce a sequence
   * which depends on the exact order updates arrive in, which gossip does not let them control.
   *
   * @param member the member for which to update the state
   * @return whether the state for the member was updated
   */
  @VisibleForTesting
  boolean updateState(final ImmutableMember member) {
    // If the member matches the local member, ignore the update.
    if (member.id().equals(localMember.id())) {
      if (member.nodeVersion() > localMember.nodeVersion()) {
        LOGGER.debug(
            "Detected higher version of the local member {} (local: {}, remote: {}). Leaving the cluster.",
            localMember.id(),
            localMember.nodeVersion(),
            member.nodeVersion());
        leave(localMember);
      }
      return false;
    }

    SwimMember swimMember = members.get(member.id());

    // If the local member is not present, add the member in the ALIVE state.
    if (swimMember == null) {
      if (member.state() == State.ALIVE) {
        if (isEarlierRunOfRemovedMember(member)) {
          LOGGER.debug(
              "{} - Ignoring update about an earlier run of removed member {}",
              localMember.id(),
              member);
          return false;
        }
        removedRuns.remove(member.id());
        swimMember = new SwimMember(member);
        members.put(swimMember.id(), swimMember);
        randomMembers.add(swimMember);
        Collections.shuffle(randomMembers);
        LOGGER.info("{} - Member added {}", localMember.id(), swimMember);
        swimMember.setState(State.ALIVE);
        post(new GroupMembershipEvent(GroupMembershipEvent.Type.MEMBER_ADDED, swimMember.copy()));
        recordUpdate(swimMember.copy());
        return true;
      } else {
        LOGGER.info(
            "{} - Ignoring update about not alive member {}. Member is already removed.",
            localMember.id(),
            member);
      }
      return false;
    } else if (member.nodeVersion() < swimMember.nodeVersion()) {
      LOGGER.debug(
          "{} - Detected lower version for member {} (local: {}, remote: {}). Ignoring the update.",
          localMember.id(),
          swimMember.id(),
          swimMember.nodeVersion(),
          member.nodeVersion());
      return false;
    } else if (member.incarnationNumber() >= swimMember.getIncarnationNumber()
        && hasRebooted(member, swimMember)) {
      return applyRebootedMember(member, swimMember);
    }
    // If the term has been increased, update the member and record a gossip event.
    else if (member.incarnationNumber() > swimMember.getIncarnationNumber()
        // Although this would not happen, we handle the case where the higher node version has a
        // lower incarnation number.
        || member.nodeVersion() > swimMember.nodeVersion()) {
      // If the member's software version or nodeVersion has changed, remove the old member and add
      // the new member.
      if (!Objects.equals(member.version(), swimMember.version())
          || member.nodeVersion() > swimMember.nodeVersion()) {
        replaceMember(member, swimMember);
      } else {
        // Update the incarnation number for the member.
        swimMember.setIncarnationNumber(member.incarnationNumber());
        // The instance ID might not be set even by the original node when the cluster is upgrading:
        // older nodes gossip that information without the instanceId. Take it from the update
        // rather than keeping the previous one, so that we never gossip an ID we were not told for
        // this incarnation number.
        swimMember.setInstanceId(member.instanceId());

        // If the state has been changed to ALIVE, trigger a REACHABILITY_CHANGED event and then
        // update metadata.
        if (member.state() == State.ALIVE && swimMember.getState() != State.ALIVE) {
          triggerReachabilityChangedEventOnAlive(member, swimMember);
        }
        // If the state has been changed to SUSPECT, update metadata and then trigger a
        // REACHABILITY_CHANGED event.
        else if (member.state() == State.SUSPECT && swimMember.getState() != State.SUSPECT) {
          triggerReachabilityEventOnSuspect(member, swimMember);
        }
        // If the state has been changed to DEAD, trigger a REACHABILITY_CHANGED event if necessary
        // and then remove
        // the member from the members list and trigger a MEMBER_REMOVED event.
        else if (member.state() == State.DEAD && swimMember.getState() != State.DEAD) {
          triggerReachabilityEventOnDeath(swimMember);
        } else if (!Objects.equals(member.properties(), swimMember.properties())) {
          swimMember.properties().putAll(member.properties());
          LOGGER.debug("{} - Member metadata changed {}", localMember.id(), swimMember);
          post(
              new GroupMembershipEvent(
                  GroupMembershipEvent.Type.METADATA_CHANGED, swimMember.copy()));
        }

        // Always enqueue an update for gossip when the term changes.
        recordUpdate(swimMember.copy());
        return true;
      }
    }
    // If the term remained the same, the update can still describe a different run, or progress the
    // state.
    else if (member.incarnationNumber() == swimMember.getIncarnationNumber()) {
      var updated = false;

      // The update can carry an instance ID we do not hold for this incarnation number, because a
      // previous update for it was relayed by an old version and lost the field. Adopt it, so that
      // we and the peers we gossip to can tell a later restart apart from this run.
      if (member.instanceId() != UNKNOWN_INSTANCE_ID
          && member.instanceId() != swimMember.instanceId()) {
        swimMember.setInstanceId(member.instanceId());
        recordUpdate(swimMember.copy());
        updated = true;
      }

      updated = reactOnStatusChange(member, swimMember, updated);

      return updated;
    }
    return false;
  }

  /**
   * Applies an update that describes a different run of a member we already track. The run we were
   * tracking is gone either way, so it is always dropped. The new run is only adopted when the
   * update says it is alive: taking on a run we were just told is unreachable would resurrect it as
   * ALIVE and swallow the suspicion, and a run that is really alive is added back by the next
   * update that says so.
   */
  private boolean applyRebootedMember(final ImmutableMember member, final SwimMember swimMember) {
    if (member.state() == State.ALIVE) {
      replaceMember(member, swimMember);
    } else {
      LOGGER.info(
          "{} - Removing member {}, its restart is reported as {}",
          localMember.id(),
          swimMember,
          member.state());
      tryRemoveMember(swimMember);
      // The update is about a later run than the one we removed, so late updates must be compared
      // with it: an update about the run we removed is then older and is ignored.
      rememberRemovedRun(
          member.id(), member.instanceId(), member.nodeVersion(), member.incarnationNumber());
      // Gossip the update on, so the death or suspicion of the new run keeps spreading instead of
      // stopping here.
      recordUpdate(member);
    }
    return true;
  }

  /**
   * Replaces the member we track with the run the update describes, as a removal and an addition.
   */
  private void replaceMember(final ImmutableMember member, final SwimMember swimMember) {
    members.remove(member.id());
    randomMembers.remove(swimMember);
    post(new GroupMembershipEvent(GroupMembershipEvent.Type.MEMBER_REMOVED, swimMember.copy()));
    final var newMember = new SwimMember(member);
    newMember.setState(State.ALIVE);
    members.put(member.id(), newMember);
    randomMembers.add(newMember);
    Collections.shuffle(randomMembers);
    LOGGER.info("{} - Evicted member for new version {}", localMember.id(), newMember);
    post(new GroupMembershipEvent(GroupMembershipEvent.Type.MEMBER_ADDED, newMember.copy()));
    recordUpdate(newMember.copy());
  }

  /**
   * Whether the update describes a different run of the member we already track. Judged against the
   * last instance ID we ever saw for the member, not the one from the most recent update: that
   * update may have lost the field in relaying, and the comparison has to survive the gap.
   *
   * <p>An {@link #UNKNOWN_INSTANCE_ID} on either side means no answer rather than a different run.
   * A member on a version predating the field always reports it, and so does an update relayed
   * through such a member, which drops the field when it re-encodes the update. Treating that as a
   * reboot would evict members repeatedly for the length of a rolling update.
   */
  private boolean hasRebooted(final ImmutableMember member, final SwimMember swimMember) {
    return member.instanceId() != UNKNOWN_INSTANCE_ID
        && swimMember.lastKnownInstanceId() != UNKNOWN_INSTANCE_ID
        && member.instanceId() != swimMember.lastKnownInstanceId();
  }

  private void triggerReachabilityEventOnDeath(final SwimMember swimMember) {
    if (swimMember.getState() == State.ALIVE) {
      swimMember.setState(State.SUSPECT);
      LOGGER.info("{} - Member unreachable {}", localMember.id(), swimMember);
      post(
          new GroupMembershipEvent(
              GroupMembershipEvent.Type.REACHABILITY_CHANGED, swimMember.copy()));
    }
    swimMember.setState(State.DEAD);
    tryRemoveMember(swimMember);
  }

  private void triggerReachabilityEventOnSuspect(
      final ImmutableMember member, final SwimMember swimMember) {
    if (!Objects.equals(member.properties(), swimMember.properties())) {
      swimMember.properties().putAll(member.properties());
      LOGGER.debug("{} - Member metadata changed {}", localMember.id(), swimMember);
      post(new GroupMembershipEvent(GroupMembershipEvent.Type.METADATA_CHANGED, swimMember.copy()));
    }
    swimMember.setState(State.SUSPECT);
    LOGGER.info("{} - Member unreachable {}", localMember.id(), swimMember);
    post(
        new GroupMembershipEvent(
            GroupMembershipEvent.Type.REACHABILITY_CHANGED, swimMember.copy()));
    if (config.isNotifySuspect()) {
      gossip(swimMember, Lists.newArrayList(swimMember.copy()));
    }
  }

  private void triggerReachabilityChangedEventOnAlive(
      final ImmutableMember member, final SwimMember swimMember) {
    swimMember.setState(State.ALIVE);
    LOGGER.info("{} - Member reachable {}", localMember.id(), swimMember);
    post(
        new GroupMembershipEvent(
            GroupMembershipEvent.Type.REACHABILITY_CHANGED, swimMember.copy()));
    if (!Objects.equals(member.properties(), swimMember.properties())) {
      swimMember.properties().putAll(member.properties());
      LOGGER.debug("{} - Member metadata changed {}", localMember.id(), swimMember);
      post(new GroupMembershipEvent(GroupMembershipEvent.Type.METADATA_CHANGED, swimMember.copy()));
    }
  }

  /**
   * Records an update as an immutable member.
   *
   * @param member the updated member
   */
  private void recordUpdate(final ImmutableMember member) {
    updates.put(member.id(), member);
    swimMembershipProtocolMetrics.updateMemberIncarnationNumber(
        member.id().id(), member.incarnationNumber);
  }

  /** Checks suspect nodes for failures. */
  private void checkFailures() {
    for (final SwimMember member : members.values()) {
      final long suspectedDuration = System.currentTimeMillis() - member.getUpdated();
      if (member.getState() == State.SUSPECT
          && suspectedDuration > config.getFailureTimeout().toMillis()) {
        LOGGER.info(
            "{} - Member {} not reachable for {}",
            localMember.id(),
            member.id(),
            Duration.ofMillis(suspectedDuration));
        member.setState(State.DEAD);

        tryRemoveMember(member);
        recordUpdate(member.copy());
      }
    }
  }

  private void tryRemoveMember(final SwimMember member) {
    final var deadMember = members.remove(member.id());
    if (deadMember != null) {
      randomMembers.remove(member);
      syncMembers.remove(member);
      Collections.shuffle(randomMembers);
      LOGGER.info("{} - Member removed {}", localMember.id(), member.id());
      post(new GroupMembershipEvent(GroupMembershipEvent.Type.MEMBER_REMOVED, member.copy()));
      rememberRemovedRun(
          member.id(),
          member.lastKnownInstanceId(),
          member.nodeVersion(),
          member.getIncarnationNumber());
    }
  }

  private void rememberRemovedRun(
      final MemberId id,
      final long instanceId,
      final long nodeVersion,
      final long incarnationNumber) {
    final long now = System.currentTimeMillis();
    removedRuns.values().removeIf(run -> isExpired(run, now));
    removedRuns.put(id, new RemovedRun(instanceId, nodeVersion, incarnationNumber, now));
  }

  /**
   * Whether the update describes a run that is older than the last run we removed of this member. A
   * peer which has not yet noticed the member restarted can still pass on such an update after we
   * removed the newer run, and adding it would bring back the values of a run that is gone.
   *
   * <p>Runs are ordered as for a member we track: a run is older when its node version is lower,
   * or, for the same node version, when its incarnation number is lower, because each run starts
   * counting from the time it started at. The removed run itself is never ignored: a member we
   * wrongly declared dead never disputes that, and it comes back only through its next update which
   * says it is alive. An {@link #UNKNOWN_INSTANCE_ID} on either side gives no answer, as in {@link
   * #hasRebooted}. A removed run is forgotten after a while, so that a run whose clock went back is
   * only held off for that long.
   */
  private boolean isEarlierRunOfRemovedMember(final ImmutableMember member) {
    final var removedRun = removedRuns.get(member.id());
    return removedRun != null
        && !isExpired(removedRun, System.currentTimeMillis())
        && member.instanceId() != UNKNOWN_INSTANCE_ID
        && removedRun.instanceId() != UNKNOWN_INSTANCE_ID
        && member.instanceId() != removedRun.instanceId()
        && (member.nodeVersion() != removedRun.nodeVersion()
            ? member.nodeVersion() < removedRun.nodeVersion()
            : member.incarnationNumber() < removedRun.incarnationNumber());
  }

  private boolean isExpired(final RemovedRun run, final long now) {
    return now - run.removedAt()
        > config.getFailureTimeout().toMillis() * REMOVED_RUN_RETENTION_FACTOR;
  }

  /**
   * Synchronizes the node state with the given peer.
   *
   * @param member the peer with which to synchronize the node state
   */
  private void sync(final ImmutableMember member) {
    SYNC_LOGGER.debug("{} - Start synchronizing membership with {}", localMember.id(), member);
    bootstrapService
        .getMessagingService()
        .sendAndReceive(
            member.address(),
            MEMBERSHIP_SYNC,
            SERIALIZER.encode(publishedLocalMember()),
            false,
            config.getProbeTimeout())
        .whenCompleteAsync(
            (response, error) -> {
              if (error == null) {
                final Collection<ImmutableMember> members = SERIALIZER.decode(response);
                SYNC_LOGGER.debug(
                    "{} - Finished synchronizing membership with {}, received: '{}'",
                    localMember.id(),
                    member,
                    members);
                members.forEach(this::updateState);
              } else {
                syncFailureLogger.warn(
                    "{} - Failed to synchronize membership with {}",
                    localMember.id(),
                    member,
                    error);
              }

              scheduleSync();
            },
            swimScheduler);
  }

  private void sync() {
    if (syncMembers.isEmpty()) {
      syncMembers.addAll(members.values());
      syncMembers.remove(localMember);
      Collections.shuffle(syncMembers);
    }

    if (!syncMembers.isEmpty()) {
      final SwimMember member = syncMembers.remove(0);
      if (member != null) {
        sync(member.copy());
      }
    } else {
      scheduleSync();
    }
  }

  /**
   * Handles a synchronize request from a peer.
   *
   * @param member the peer from which to handle the request
   */
  private Collection<ImmutableMember> handleSync(final ImmutableMember member) {
    SYNC_LOGGER.trace("{} - Received sync request from {}", localMember.id(), member);
    updateState(member);
    return members.values().stream()
        .map(known -> known == localMember ? publishedLocalMember() : known.copy())
        .collect(Collectors.toList());
  }

  /** Sends probes to all members or to the next member in round robin fashion. */
  private void probe() {
    // First get a sorted list of discovery service nodes that are not present in the SWIM members.
    // This is necessary to ensure we attempt to probe all nodes that are provided by the discovery
    // provider.
    final List<SwimMember> probeMembers =
        discoveryService.getNodes().stream()
            .map(node -> new SwimMember(MemberId.from(node.id().id()), node.address()))
            .filter(member -> !members.containsKey(member.id()))
            .filter(member -> !member.id().equals(localMember.id()))
            .filter(member -> !member.address().equals(localMember.address()))
            .sorted(Comparator.comparing(Member::id))
            .collect(Collectors.toList());

    // Then add the randomly sorted list of SWIM members.
    probeMembers.addAll(randomMembers);

    // If there are members to probe, select the next member to probe using a counter for round
    // robin probes.
    if (!probeMembers.isEmpty()) {
      PROBE_LOGGER.trace("Possible members to probe '{}'", probeMembers);
      final SwimMember probeMember =
          probeMembers.get(Math.abs(probeCounter.incrementAndGet() % probeMembers.size()));
      probe(probeMember.copy());
    } else {
      scheduleProbe();
    }
  }

  /**
   * Probes the given member.
   *
   * @param member the member to probe
   */
  private void probe(final ImmutableMember member) {
    PROBE_LOGGER.trace("{} - Probing {}", localMember.id(), member);
    bootstrapService
        .getMessagingService()
        .sendAndReceive(
            member.address(),
            MEMBERSHIP_PROBE,
            SERIALIZER.encode(Pair.of(publishedLocalMember(), member)),
            false,
            config.getProbeTimeout())
        .whenCompleteAsync(
            (response, error) -> {
              if (error == null) {
                updateState(SERIALIZER.decode(response));
              } else {
                PROBE_LOGGER.trace("{} - Failed to probe {}", localMember.id(), member, error);
                // Verify that the local member term has not changed and request probes from peers.
                final SwimMember swimMember = members.get(member.id());
                if (swimMember != null
                    && swimMember.getIncarnationNumber() == member.incarnationNumber()) {
                  probeFailureLogger.warn(
                      "{} - Failed to probe {}", localMember.id(), member.id(), error);
                  requestProbes(swimMember.copy());
                }
              }

              scheduleProbe();
            },
            swimScheduler);
  }

  /**
   * Handles a probe from another peer.
   *
   * @param members the probing member and local member info
   * @return the current term
   */
  private ImmutableMember handleProbe(final Pair<ImmutableMember, ImmutableMember> members) {
    final ImmutableMember remoteMember = members.getLeft();
    final ImmutableMember localMember = members.getRight();

    PROBE_LOGGER.trace(
        "{} - Received probe {} from {}", this.localMember.id(), localMember, remoteMember);

    if (Objects.equals(this.localMember.id(), localMember.id())) {
      // id can be just the host address if the probe uses the configured initial contact points. In
      // that case do not compare nodeVersion as it will be always 0.
      if (localMember.nodeVersion() < this.localMember.nodeVersion()) {
        LOGGER.debug(
            "Detected lower version for member {} (local: {}, remote: {}). Ignoring the probe.",
            this.localMember.id(),
            this.localMember.nodeVersion(),
            localMember.nodeVersion());
        return publishedLocalMember();
      } else if (localMember.nodeVersion() > this.localMember.nodeVersion()) {
        LOGGER.debug(
            "Detected higher version for member {} (local: {}, remote: {}). Leaving the cluster.",
            this.localMember.id(),
            this.localMember.nodeVersion(),
            localMember.nodeVersion());
        leave(this.localMember);
        return publishedLocalMember();
      }
    }

    // If the probe indicates a term greater than the local term, update the local term, increment
    // and respond.
    if (localMember.incarnationNumber() > this.localMember.getIncarnationNumber()) {
      this.localMember.setIncarnationNumber(localMember.incarnationNumber() + 1);
      if (config.isBroadcastDisputes()) {
        broadcast(publishedLocalMember());
      }
    }
    // If the probe indicates this member is suspect, increment the local term and respond.
    else if (localMember.state() == State.SUSPECT) {
      this.localMember.setIncarnationNumber(this.localMember.getIncarnationNumber() + 1);
      if (config.isBroadcastDisputes()) {
        broadcast(publishedLocalMember());
      }
    }

    // Update the state of the probing member.
    updateState(remoteMember);
    return publishedLocalMember();
  }

  /** Requests probes from n peers. */
  private void requestProbes(final ImmutableMember suspect) {
    final Collection<SwimMember> members =
        selectRandomMembers(config.getSuspectProbes() - 1, suspect);
    if (!members.isEmpty()) {
      final var counter = new AtomicInteger();
      final var succeeded = new AtomicBoolean();
      PROBE_LOGGER.debug(
          "{} - Requesting probe of {} from [{}]", localMember.id(), suspect, members);
      for (final SwimMember member : members) {
        requestProbe(member, suspect)
            .whenCompleteAsync(
                (success, error) -> {
                  final int count = counter.incrementAndGet();
                  if (error == null && success) {
                    succeeded.set(true);
                  }
                  // If the count is equal to the number of probe peers and no probe has succeeded,
                  // the node is unreachable.
                  else if (count == members.size() && !succeeded.get()) {
                    failProbes(suspect);
                  }
                },
                swimScheduler);
      }
    } else {
      failProbes(suspect);
    }
  }

  /** Marks the given member suspect after all probes failing. */
  private void failProbes(final ImmutableMember suspect) {
    final var swimMember = new SwimMember(suspect);
    PROBE_LOGGER.info(
        "{} - Failed all probes of {}. Marking as suspect.", localMember.id(), swimMember);
    swimMember.setState(State.SUSPECT);
    if (updateState(swimMember.copy()) && config.isBroadcastUpdates()) {
      broadcast(swimMember.copy());
    }
  }

  /**
   * Requests a probe of the given suspect from the given member.
   *
   * @param member the member to perform the probe
   * @param suspect the suspect member to probe
   */
  private CompletableFuture<Boolean> requestProbe(
      final SwimMember member, final ImmutableMember suspect) {
    return bootstrapService
        .getMessagingService()
        .sendAndReceive(
            member.address(),
            MEMBERSHIP_PROBE_REQUEST,
            SERIALIZER.encode(suspect),
            false,
            config.getProbeTimeout().multipliedBy(2))
        .<Boolean>thenApply(SERIALIZER::decode)
        .exceptionally(e -> false)
        .thenApply(
            succeeded -> {
              PROBE_LOGGER.debug(
                  "{} - Probe request of {} from {} {}",
                  localMember.id(),
                  suspect,
                  member,
                  succeeded ? "succeeded" : "failed");
              return succeeded;
            });
  }

  /**
   * Selects a set of random members, excluding the local member and a given member.
   *
   * @param count count the number of random members to select
   * @param exclude the member to exclude
   * @return members a set of random members
   */
  private Collection<SwimMember> selectRandomMembers(
      final int count, final ImmutableMember exclude) {
    final List<SwimMember> members =
        this.members.values().stream()
            .filter(
                member ->
                    !member.id().equals(localMember.id()) && !member.id().equals(exclude.id()))
            .collect(Collectors.toList());
    Collections.shuffle(members);
    return members.subList(0, Math.min(members.size(), count));
  }

  /**
   * Handles a probe request.
   *
   * @param member the member to probe
   */
  private CompletableFuture<Boolean> handleProbeRequest(final ImmutableMember member) {
    final CompletableFuture<Boolean> future = new CompletableFuture<>();
    swimScheduler.execute(
        () -> {
          PROBE_LOGGER.trace("{} - Probing {}", localMember.id(), member);
          bootstrapService
              .getMessagingService()
              .sendAndReceive(
                  member.address(),
                  MEMBERSHIP_PROBE,
                  SERIALIZER.encode(Pair.of(publishedLocalMember(), member)),
                  false,
                  config.getProbeTimeout())
              .whenCompleteAsync(
                  (response, error) -> {
                    if (error != null) {
                      PROBE_LOGGER.info("{} - Failed to probe {}", localMember.id(), member.id());
                      future.complete(false);
                    } else {
                      future.complete(true);
                    }
                  },
                  swimScheduler);
        });
    return future;
  }

  /**
   * Broadcasts the given update to all peers.
   *
   * @param update the update to broadcast
   */
  private void broadcast(final ImmutableMember update) {
    for (final SwimMember member : members.values()) {
      if (!localMember.id().equals(member.id())) {
        unicast(member, update);
      }
    }
  }

  /**
   * Unicasts the given update to the given member.
   *
   * @param member the member to which to unicast the update
   * @param update the update to unicast
   */
  private void unicast(final SwimMember member, final ImmutableMember update) {
    bootstrapService
        .getUnicastService()
        .unicast(
            member.address(), MEMBERSHIP_GOSSIP, SERIALIZER.encode(Lists.newArrayList(update)));
  }

  /** Gossips pending updates to the cluster. */
  private void gossip() {
    // Check suspect nodes for failure timeouts.
    checkFailures();

    // Check local metadata for changes.
    checkMetadata();

    // Copy and clear the list of pending updates.
    if (!updates.isEmpty()) {
      final List<ImmutableMember> updates = Lists.newArrayList(this.updates.values());
      this.updates.clear();

      // Gossip the pending updates to peers.
      gossip(updates);
    }

    scheduleGossip();
  }

  /**
   * Gossips this node's pending updates with a random set of peers.
   *
   * @param updates a collection of updated to gossip
   */
  private void gossip(final Collection<ImmutableMember> updates) {
    // Get a list of available peers. If peers are available, randomize the peer list and select a
    // subset of
    // peers with which to gossip updates.
    final List<SwimMember> members = Lists.newArrayList(randomMembers);
    if (!members.isEmpty()) {
      Collections.shuffle(members);
      for (int i = 0; i < Math.min(members.size(), config.getGossipFanout()); i++) {
        gossip(members.get(i), updates);
      }
    }
  }

  /**
   * Gossips this node's pending updates with the given peer.
   *
   * @param member the peer with which to gossip this node's updates
   * @param updates the updated members to gossip
   */
  private void gossip(final SwimMember member, final Collection<ImmutableMember> updates) {
    GOSSIP_LOGGER.trace("{} - Gossipping updates {} to {}", localMember.id(), updates, member);
    bootstrapService
        .getUnicastService()
        .unicast(member.address(), MEMBERSHIP_GOSSIP, SERIALIZER.encode(updates));
  }

  /** Handles a gossip message from a peer. */
  private void handleGossipUpdates(final Collection<ImmutableMember> updates) {
    for (final ImmutableMember update : updates) {
      GOSSIP_LOGGER.trace("{} - Received gossip {}", localMember.id(), update);
      updateState(update);
    }
  }

  /**
   * Handles a member location event.
   *
   * @param event the member location event
   */
  private void handleDiscoveryEvent(final NodeDiscoveryEvent event) {
    switch (event.type()) {
      case JOIN:
        handleJoinEvent(event.subject());
        break;
      case LEAVE:
        handleLeaveEvent(event.subject());
        break;
      default:
        throw new AssertionError();
    }
  }

  /** Handles a node join event. */
  private void handleJoinEvent(final Node node) {
    // just joined, there's no version yet: it will be sent afterward
    final var member = new SwimMember(MemberId.from(node.id().id()), node.address());
    if (!members.containsKey(member.id())) {
      probe(member.copy());
    }
  }

  /** Handles a node leave event. */
  private void handleLeaveEvent(final Node node) {
    final SwimMember member = members.get(MemberId.from(node.id().id()));
    if (member != null && !member.isActive()) {
      members.remove(member.id());
    }
  }

  /** Registers message handlers for the SWIM protocol. */
  private void registerHandlers() {
    // Register TCP message handlers.
    bootstrapService
        .getMessagingService()
        .registerHandler(MEMBERSHIP_SYNC, syncHandler, swimScheduler);
    bootstrapService
        .getMessagingService()
        .registerHandler(MEMBERSHIP_PROBE, probeHandler, swimScheduler);
    bootstrapService
        .getMessagingService()
        .registerHandler(MEMBERSHIP_PROBE_REQUEST, probeRequestHandler);

    // Register UDP message listeners.
    bootstrapService
        .getUnicastService()
        .addListener(MEMBERSHIP_GOSSIP, gossipListener, swimScheduler);
  }

  /** Unregisters handlers for the SWIM protocol. */
  private void unregisterHandlers() {
    // Unregister TCP message handlers.
    bootstrapService.getMessagingService().unregisterHandler(MEMBERSHIP_SYNC);
    bootstrapService.getMessagingService().unregisterHandler(MEMBERSHIP_PROBE);
    bootstrapService.getMessagingService().unregisterHandler(MEMBERSHIP_PROBE_REQUEST);

    // Unregister UDP message listeners.
    bootstrapService.getUnicastService().removeListener(MEMBERSHIP_GOSSIP, gossipListener);
  }

  private void scheduleGossip() {
    gossipFuture =
        swimScheduler.schedule(
            (Runnable) this::gossip, config.getGossipInterval().toMillis(), TimeUnit.MILLISECONDS);
  }

  private void scheduleSync() {
    syncFuture =
        swimScheduler.schedule(
            (Runnable) this::sync, config.getSyncInterval().toMillis(), TimeUnit.MILLISECONDS);
  }

  private void scheduleProbe() {
    probeFuture =
        swimScheduler.schedule(
            (Runnable) this::probe, config.getProbeInterval().toMillis(), TimeUnit.MILLISECONDS);
  }

  /** Bootstrap member location provider type. */
  public static class Type implements GroupMembershipProtocol.Type<SwimMembershipProtocolConfig> {
    private static final String NAME = "swim";

    @Override
    public String name() {
      return NAME;
    }

    @Override
    public GroupMembershipProtocol newProtocol(
        final SwimMembershipProtocolConfig config,
        final String actorSchedulerName,
        final MeterRegistry registry) {
      return new SwimMembershipProtocol(config, actorSchedulerName, registry);
    }
  }

  /**
   * Immutable member.
   *
   * <p>This class is serialized with Kryo using {@code CompatibleFieldSerializer} with chunked
   * encoding, which provides backward and forward compatibility for field changes.
   *
   * <h2>Serialization Revisions</h2>
   *
   * <ul>
   *   <li><b>Revision 1:</b> Initial version with fields: id, address, zone, rack, host,
   *       properties, version, timestamp, state, incarnationNumber
   *   <li><b>Revision 2:</b> Added {@code nodeVersion} field. Defaults to 0L when deserializing
   *       messages from older versions.
   *   <li><b>Revision 3:</b> Added {@code instanceId} field. Defaults to {@link
   *       #UNKNOWN_INSTANCE_ID} when deserializing messages from older versions.
   * </ul>
   */
  static class ImmutableMember extends Member {
    private final Version version;
    private final long timestamp;
    private final State state;
    private final long incarnationNumber;
    // revision 3:
    private final long instanceId;

    ImmutableMember(
        final MemberId id,
        final long nodeVersion,
        final Address address,
        final String zone,
        final String rack,
        final String host,
        final Properties properties,
        final Version version,
        final long timestamp,
        final State state,
        final long incarnationNumber,
        final long instanceId) {
      super(id, nodeVersion, address, zone, rack, host, properties);
      this.version = version;
      this.timestamp = timestamp;
      this.state = state;
      this.incarnationNumber = incarnationNumber;
      this.instanceId = instanceId;
    }

    @Override
    public String toString() {
      final var helper = toStringHelper(Member.class);
      helper.add("id", id());
      if (nodeVersion() > 0) {
        helper.add("nodeVersion", nodeVersion());
      }
      helper
          .add("address", address())
          .add("properties", properties())
          .add("version", version())
          .add("timestamp", timestamp())
          .add("state", state())
          .add("incarnationNumber", incarnationNumber());
      if (instanceId != UNKNOWN_INSTANCE_ID) {
        helper.add("instanceId", instanceId);
      }
      return helper.toString();
    }

    @Override
    public Version version() {
      return version;
    }

    @Override
    public long timestamp() {
      return timestamp;
    }

    /**
     * Returns the member's state.
     *
     * @return the member's state
     */
    State state() {
      return state;
    }

    /**
     * Returns the member's incarnation number.
     *
     * @return the member's incarnation number
     */
    long incarnationNumber() {
      return incarnationNumber;
    }

    /**
     * Returns the ID of the run of the member this update describes, or {@link
     * #UNKNOWN_INSTANCE_ID} if it does not report one.
     *
     * @return the member's instance ID
     */
    long instanceId() {
      return instanceId;
    }
  }

  /** A run of a member we removed, and the time we removed it at. */
  private record RemovedRun(
      long instanceId, long nodeVersion, long incarnationNumber, long removedAt) {}

  /**
   * Swim member.
   *
   * <p>This class is serialized with Kryo using {@link
   * com.esotericsoftware.kryo.serializers.CompatibleFieldSerializer} with chunked encoding, which
   * provides backward and forward compatibility for field changes.
   *
   * <h2>Serialization Revisions</h2>
   *
   * <ul>
   *   <li><b>Revision 1:</b> Initial version with fields: id, address, zone, rack, host,
   *       properties, version, timestamp, state, incarnationNumber, updated
   *   <li><b>Revision 2:</b> Added {@code nodeVersion} field. Defaults to 0L when deserializing
   *       messages from older versions.
   *   <li><b>Revision 3:</b> Added {@code instanceId} field. Defaults to {@link
   *       #UNKNOWN_INSTANCE_ID} when deserializing messages from older versions.
   * </ul>
   */
  static class SwimMember extends Member {
    private final Version version;
    private final long timestamp;
    private volatile State state;
    private volatile long incarnationNumber;
    private volatile long updated;
    // revision 3: the instance ID the most recent accepted update reported, which is what
    // copy() passes on, and the last one this member was ever seen with, which is not. They differ
    // only while the most recent update carried no ID at all.
    private volatile long instanceId;
    private volatile long lastKnownInstanceId;

    SwimMember(final MemberId id, final Address address) {
      super(id, address);
      version = null;
      timestamp = 0;
      instanceId = UNKNOWN_INSTANCE_ID;
      lastKnownInstanceId = UNKNOWN_INSTANCE_ID;
    }

    SwimMember(
        final MemberId id,
        final long nodeVersion,
        final Address address,
        final String zone,
        final String rack,
        final String host,
        final Properties properties,
        final Version version,
        final long timestamp,
        final long instanceId) {
      super(id, nodeVersion, address, zone, rack, host, properties);
      this.version = version;
      this.timestamp = timestamp;
      this.instanceId = instanceId;
      lastKnownInstanceId = instanceId;
      incarnationNumber = System.currentTimeMillis();
    }

    SwimMember(final ImmutableMember member) {
      super(
          member.id(),
          member.nodeVersion(),
          member.address(),
          member.zone(),
          member.rack(),
          member.host(),
          member.properties());
      version = member.version;
      timestamp = member.timestamp;
      state = member.state;
      incarnationNumber = member.incarnationNumber;
      instanceId = member.instanceId;
      lastKnownInstanceId = member.instanceId;
    }

    /**
     * Returns the member's state.
     *
     * @return the member's state
     */
    State getState() {
      return state;
    }

    /**
     * Changes the member's state.
     *
     * @param state the member's state
     */
    void setState(final State state) {
      if (this.state != state) {
        this.state = state;
        setUpdated(System.currentTimeMillis());
      }
    }

    /**
     * Returns the member incarnation number.
     *
     * @return the member incarnation number
     */
    long getIncarnationNumber() {
      return incarnationNumber;
    }

    /**
     * Sets the member's incarnation number.
     *
     * @param incarnationNumber the member's incarnation number
     */
    void setIncarnationNumber(final long incarnationNumber) {
      this.incarnationNumber = incarnationNumber;
    }

    /**
     * Returns the wall clock timestamp.
     *
     * @return the wall clock timestamp
     */
    long getUpdated() {
      return updated;
    }

    /**
     * Sets the wall clock timestamp.
     *
     * @param updated the wall clock timestamp
     */
    void setUpdated(final long updated) {
      this.updated = updated;
    }

    /**
     * Copies the member's state to a new object. The copy shares the properties instance with this
     * member, so it observes any later mutation of them. Use {@link #copy(Properties)} to copy with
     * a stable set of properties.
     *
     * @return the copied object
     */
    ImmutableMember copy() {
      return copy(properties());
    }

    /**
     * Copies the member's state to a new object, using the given properties instead of this
     * member's own, mutable ones.
     *
     * @param properties the properties the copy should report
     * @return the copied object
     */
    ImmutableMember copy(final Properties properties) {
      return new ImmutableMember(
          id(),
          nodeVersion(),
          address(),
          zone(),
          rack(),
          host(),
          properties,
          version(),
          timestamp(),
          state,
          incarnationNumber,
          instanceId);
    }

    /**
     * Returns the instance ID the most recent accepted update reported for this member, or {@link
     * #UNKNOWN_INSTANCE_ID} if that update carried none.
     *
     * @return this member's instance ID
     */
    long instanceId() {
      return instanceId;
    }

    /**
     * Records the instance ID an update reported for this member. {@link #UNKNOWN_INSTANCE_ID}
     * means the update carried none, which leaves {@link #lastKnownInstanceId} untouched.
     *
     * @param instanceId the instance ID the member was last reported with
     */
    void setInstanceId(final long instanceId) {
      this.instanceId = instanceId;
      if (instanceId != UNKNOWN_INSTANCE_ID) {
        lastKnownInstanceId = instanceId;
      }
    }

    /**
     * Returns the last instance ID this member was ever seen with, or {@link #UNKNOWN_INSTANCE_ID}
     * if it was never seen with one. Kept out of {@link #copy()} so that we only ever pass on an ID
     * we were actually told about.
     *
     * @return the last known instance ID of this member
     */
    long lastKnownInstanceId() {
      return lastKnownInstanceId;
    }

    @Override
    public boolean isActive() {
      return state.isActive();
    }

    @Override
    public boolean isReachable() {
      return state.isReachable();
    }

    @Override
    public Version version() {
      return version;
    }

    @Override
    public long timestamp() {
      return timestamp;
    }
  }

  /** Member states. */
  enum State {
    ALIVE(true, true),
    SUSPECT(true, false),
    DEAD(false, false);

    private final boolean active;
    private final boolean reachable;

    State(final boolean active, final boolean reachable) {
      this.active = active;
      this.reachable = reachable;
    }

    boolean isActive() {
      return active;
    }

    boolean isReachable() {
      return reachable;
    }
  }
}
