/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.impl;

import io.atomix.cluster.MemberId;
import io.atomix.raft.protocol.AbstractRaftRequest;
import io.atomix.raft.protocol.AppendRequest;
import io.atomix.raft.protocol.AppendResponse;
import io.atomix.raft.protocol.ConfigureRequest;
import io.atomix.raft.protocol.ConfigureResponse;
import io.atomix.raft.protocol.ForceConfigureRequest;
import io.atomix.raft.protocol.ForceConfigureResponse;
import io.atomix.raft.protocol.InstallRequest;
import io.atomix.raft.protocol.InstallResponse;
import io.atomix.raft.protocol.JoinRequest;
import io.atomix.raft.protocol.JoinResponse;
import io.atomix.raft.protocol.LeadershipTransferInitiateRequest;
import io.atomix.raft.protocol.LeadershipTransferInitiateResponse;
import io.atomix.raft.protocol.LeadershipTransferResultRequest;
import io.atomix.raft.protocol.LeadershipTransferResultResponse;
import io.atomix.raft.protocol.LeaveRequest;
import io.atomix.raft.protocol.LeaveResponse;
import io.atomix.raft.protocol.PollRequest;
import io.atomix.raft.protocol.PollResponse;
import io.atomix.raft.protocol.RaftServerProtocol;
import io.atomix.raft.protocol.ReconfigureRequest;
import io.atomix.raft.protocol.ReconfigureResponse;
import io.atomix.raft.protocol.TimeoutNowRequest;
import io.atomix.raft.protocol.TimeoutNowResponse;
import io.atomix.raft.protocol.TransferRequest;
import io.atomix.raft.protocol.TransferResponse;
import io.atomix.raft.protocol.VersionedAppendRequest;
import io.atomix.raft.protocol.VoteRequest;
import io.atomix.raft.protocol.VoteResponse;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.jspecify.annotations.NullMarked;

/**
 * Stamps the local incarnation on requests originating at this server. A forwarded request can come
 * from an earlier incarnation of the same member, so the sender ID alone is not enough.
 */
@NullMarked
final class IncarnationStampingProtocol implements RaftServerProtocol {

  private final RaftServerProtocol delegate;
  private final MemberId localMemberId;
  private final LongSupplier localIncarnation;

  IncarnationStampingProtocol(
      final RaftServerProtocol delegate,
      final MemberId localMemberId,
      final LongSupplier localIncarnation) {
    this.delegate = delegate;
    this.localMemberId = localMemberId;
    this.localIncarnation = localIncarnation;
  }

  private <R extends AbstractRaftRequest> R stamped(final R request) {
    if (!request.isReceived() && localMemberId.equals(request.from())) {
      request.stampIncarnation(localIncarnation.getAsLong());
    }
    return request;
  }

  @Override
  public CompletableFuture<ConfigureResponse> configure(
      final MemberId memberId, final ConfigureRequest request) {
    return delegate.configure(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<ReconfigureResponse> reconfigure(
      final MemberId memberId, final ReconfigureRequest request) {
    return delegate.reconfigure(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<ForceConfigureResponse> forceConfigure(
      final MemberId memberId, final ForceConfigureRequest request) {
    return delegate.forceConfigure(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<JoinResponse> join(final MemberId memberId, final JoinRequest request) {
    return delegate.join(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<LeaveResponse> leave(
      final MemberId memberId, final LeaveRequest request) {
    return delegate.leave(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<InstallResponse> install(
      final MemberId memberId, final InstallRequest request) {
    return delegate.install(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<TransferResponse> transfer(
      final MemberId memberId, final TransferRequest request) {
    return delegate.transfer(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<TimeoutNowResponse> timeoutNow(
      final MemberId memberId, final TimeoutNowRequest request) {
    return delegate.timeoutNow(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<LeadershipTransferInitiateResponse> leadershipTransferInitiate(
      final MemberId memberId, final LeadershipTransferInitiateRequest request) {
    return delegate.leadershipTransferInitiate(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<LeadershipTransferResultResponse> leadershipTransferResult(
      final MemberId memberId, final LeadershipTransferResultRequest request) {
    return delegate.leadershipTransferResult(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<PollResponse> poll(final MemberId memberId, final PollRequest request) {
    return delegate.poll(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<VoteResponse> vote(final MemberId memberId, final VoteRequest request) {
    return delegate.vote(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<AppendResponse> append(
      final MemberId memberId, final AppendRequest request) {
    return delegate.append(memberId, stamped(request));
  }

  @Override
  public CompletableFuture<AppendResponse> append(
      final MemberId memberId, final VersionedAppendRequest request) {
    return delegate.append(memberId, stamped(request));
  }

  @Override
  public void registerTransferHandler(
      final Function<TransferRequest, CompletableFuture<TransferResponse>> handler) {
    delegate.registerTransferHandler(handler);
  }

  @Override
  public void unregisterTransferHandler() {
    delegate.unregisterTransferHandler();
  }

  @Override
  public void registerTimeoutNowHandler(
      final Function<TimeoutNowRequest, CompletableFuture<TimeoutNowResponse>> handler) {
    delegate.registerTimeoutNowHandler(handler);
  }

  @Override
  public void unregisterTimeoutNowHandler() {
    delegate.unregisterTimeoutNowHandler();
  }

  @Override
  public void registerLeadershipTransferInitiateHandler(
      final Function<
              LeadershipTransferInitiateRequest,
              CompletableFuture<LeadershipTransferInitiateResponse>>
          handler) {
    delegate.registerLeadershipTransferInitiateHandler(handler);
  }

  @Override
  public void unregisterLeadershipTransferInitiateHandler() {
    delegate.unregisterLeadershipTransferInitiateHandler();
  }

  @Override
  public void registerLeadershipTransferResultHandler(
      final Function<
              LeadershipTransferResultRequest, CompletableFuture<LeadershipTransferResultResponse>>
          handler) {
    delegate.registerLeadershipTransferResultHandler(handler);
  }

  @Override
  public void unregisterLeadershipTransferResultHandler() {
    delegate.unregisterLeadershipTransferResultHandler();
  }

  @Override
  public void registerConfigureHandler(
      final Function<ConfigureRequest, CompletableFuture<ConfigureResponse>> handler) {
    delegate.registerConfigureHandler(handler);
  }

  @Override
  public void unregisterConfigureHandler() {
    delegate.unregisterConfigureHandler();
  }

  @Override
  public void registerReconfigureHandler(
      final Function<ReconfigureRequest, CompletableFuture<ReconfigureResponse>> handler) {
    delegate.registerReconfigureHandler(handler);
  }

  @Override
  public void unregisterReconfigureHandler() {
    delegate.unregisterReconfigureHandler();
  }

  @Override
  public void registerForceConfigureHandler(
      final Function<ForceConfigureRequest, CompletableFuture<ForceConfigureResponse>> handler) {
    delegate.registerForceConfigureHandler(handler);
  }

  @Override
  public void unregisterForceConfigureHandler() {
    delegate.unregisterForceConfigureHandler();
  }

  @Override
  public void registerJoinHandler(
      final Function<JoinRequest, CompletableFuture<JoinResponse>> handler) {
    delegate.registerJoinHandler(handler);
  }

  @Override
  public void unregisterJoinHandler() {
    delegate.unregisterJoinHandler();
  }

  @Override
  public void registerLeaveHandler(
      final Function<LeaveRequest, CompletableFuture<LeaveResponse>> handler) {
    delegate.registerLeaveHandler(handler);
  }

  @Override
  public void unregisterLeaveHandler() {
    delegate.unregisterLeaveHandler();
  }

  @Override
  public void registerInstallHandler(
      final Function<InstallRequest, CompletableFuture<InstallResponse>> handler) {
    delegate.registerInstallHandler(handler);
  }

  @Override
  public void unregisterInstallHandler() {
    delegate.unregisterInstallHandler();
  }

  @Override
  public void registerPollHandler(
      final Function<PollRequest, CompletableFuture<PollResponse>> handler) {
    delegate.registerPollHandler(handler);
  }

  @Override
  public void unregisterPollHandler() {
    delegate.unregisterPollHandler();
  }

  @Override
  public void registerVoteHandler(
      final Function<VoteRequest, CompletableFuture<VoteResponse>> handler) {
    delegate.registerVoteHandler(handler);
  }

  @Override
  public void unregisterVoteHandler() {
    delegate.unregisterVoteHandler();
  }

  @Override
  public void registerAppendV1Handler(
      final Function<AppendRequest, CompletableFuture<AppendResponse>> handler) {
    delegate.registerAppendV1Handler(handler);
  }

  @Override
  public void registerAppendV2Handler(
      final Function<VersionedAppendRequest, CompletableFuture<AppendResponse>> handler) {
    delegate.registerAppendV2Handler(handler);
  }

  @Override
  public void unregisterAppendHandler() {
    delegate.unregisterAppendHandler();
  }
}
