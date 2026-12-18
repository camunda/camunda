/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import io.camunda.zeebe.cluster.gossip.GossipCodec;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import java.util.HexFormat;

/**
 * Encodes a {@link MemberType} for gossip, as one byte with a fixed code: {@code 1} for {@link
 * MemberType#BROKER} and {@code 2} for {@link MemberType#GATEWAY}. The codes are not the position
 * of the type in the enum, so reordering the enum doesn't change them. {@code 0} is not a code, so
 * that zeroed bytes never read as a type.
 *
 * <p>Decoding is strict. It throws unless the bytes are exactly one known code, and the gossiper
 * then treats the value as absent, so the member is {@link MemberType#UNKNOWN}. A code that a later
 * version adds is therefore unknown to this binary. {@link MemberType#UNKNOWN} has no code: a
 * member always knows its own type.
 *
 * <p>Members that run other versions read these codes, so never change them once 8.11.0 is
 * released. See {@code ClusterBehaviorGossipCompatibilityTest}.
 */
public final class MemberTypeGossipCodec implements GossipCodec<MemberType> {

  private static final byte BROKER = 1;
  private static final byte GATEWAY = 2;

  @Override
  public byte[] encode(final MemberType value) {
    return switch (value) {
      case BROKER -> new byte[] {BROKER};
      case GATEWAY -> new byte[] {GATEWAY};
      case UNKNOWN ->
          throw new IllegalArgumentException(
              "Expected a member type to publish, but got " + MemberType.UNKNOWN);
    };
  }

  @Override
  public MemberType decode(final byte[] bytes) {
    if (bytes.length != 1) {
      throw new IllegalArgumentException(
          "Expected one byte with a member type, but got %d bytes: '%s'"
              .formatted(bytes.length, HexFormat.of().formatHex(bytes)));
    }

    return switch (bytes[0]) {
      case BROKER -> MemberType.BROKER;
      case GATEWAY -> MemberType.GATEWAY;
      default ->
          throw new IllegalArgumentException(
              "Expected a known member type, but got the code %d".formatted(bytes[0]));
    };
  }
}
