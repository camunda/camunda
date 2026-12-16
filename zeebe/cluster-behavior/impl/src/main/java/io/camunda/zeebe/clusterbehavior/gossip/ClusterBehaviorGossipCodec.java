/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import io.camunda.zeebe.cluster.gossip.GossipCodec;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Encodes a {@link ClusterBehavior} for gossip. The bytes are those of a {@link
 * ClusterBehaviorValue}: the same as the body of the local view file, without its header.
 *
 * <p>Decoding is strict about the layout. It throws if the bytes are empty, are not a valid value,
 * or go on after the value, and the gossiper then treats the value as absent. It doesn't check that
 * the set is in the canonical form of {@link ClusterBehavior}: every member builds its view through
 * {@link ClusterBehavior}, so the set always is, and the connection between members is trusted to
 * deliver the bytes unchanged.
 *
 * <p>Members that run other versions read these bytes, so they follow the rules of {@link
 * ClusterBehaviorValue}. See {@code ClusterBehaviorGossipCompatibilityTest}.
 */
public final class ClusterBehaviorGossipCodec implements GossipCodec<ClusterBehavior> {

  @Override
  public byte[] encode(final ClusterBehavior value) {
    final var encoded = ClusterBehaviorValue.fromClusterBehavior(value);
    final var bytes = new byte[encoded.getLength()];
    encoded.write(new UnsafeBuffer(bytes), 0);
    return bytes;
  }

  @Override
  public ClusterBehavior decode(final byte[] bytes) {
    if (bytes.length == 0) {
      throw new IllegalArgumentException("Expected an encoded cluster behavior, but got no bytes");
    }

    final var value = new ClusterBehaviorValue();
    final var reader = new MsgPackReader().wrap(new UnsafeBuffer(bytes), 0, bytes.length);
    value.read(reader);

    // Count the bytes that were read, not getLength(): it encodes the value again, so it also
    // counts a property that the bytes don't have, such as one that a later version adds.
    final int read = reader.getOffset();
    if (read != bytes.length) {
      throw new IllegalArgumentException(
          "Expected %d bytes to hold one encoded cluster behavior, but it ends after %d bytes"
              .formatted(bytes.length, read));
    }
    return value.toClusterBehavior();
  }
}
