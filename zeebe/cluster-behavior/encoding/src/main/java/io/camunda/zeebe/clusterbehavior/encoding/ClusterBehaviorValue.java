/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.encoding;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.LongValue;
import io.camunda.zeebe.protocol.record.value.ClusterBehaviorRecordValue.EncodedClusterBehaviorValue;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.List;

/**
 * The serialized form of a {@link ClusterBehavior}, shared by everything that stores or sends one.
 * Encode with {@link #fromClusterBehavior}, decode with {@link #toClusterBehavior()}; pass the
 * value or its bytes on without decoding.
 *
 * <p>The decoder trusts the data to be in the canonical form of {@link ClusterBehavior} and does
 * not validate it. Missing properties read as the empty set, unknown properties are ignored, and a
 * missing or unparsable behavior version reads as {@link ClusterBehavior#UNKNOWN_VERSION}. Wrapping
 * fails for data that the parser detects as malformed, such as a property of another type, but does
 * not check that the whole input was consumed. Never treat a failure as the empty set.
 *
 * <p>Compare the {@link ClusterBehavior}s, not the bytes: equal sets can have different bytes.
 * Decoding and encoding again drops unknown properties, so do not do that to forward a value.
 *
 * <p>The getters give the stored form, which is what records expose to exporters. They do not
 * decode: read the set and the behavior version with {@link #toClusterBehavior()}.
 *
 * <p>Stored values outlive binaries: only add properties, with a default. Never rename, retype,
 * reorder or remove one, and keep the canonical form and the {@code int} type of {@code
 * firstUnsupportedCapability}. See {@code ClusterBehaviorValueCompatibilityTest}.
 */
@JsonIgnoreProperties({
  // inherited from the msgpack object, without meaning in the JSON of a record
  "empty",
  "encodedLength",
  "length"
})
public final class ClusterBehaviorValue extends UnpackedObject
    implements EncodedClusterBehaviorValue {

  // the declaration order determines the bytes: do not reorder
  private final IntegerProperty firstUnsupportedCapabilityProp =
      new IntegerProperty("firstUnsupportedCapability", 0);
  private final ArrayProperty<LongValue> capabilityBitmaskProp =
      new ArrayProperty<>("capabilityBitmask", LongValue::new);
  private final StringProperty behaviorVersionProp = new StringProperty("behaviorVersion", "");

  public ClusterBehaviorValue() {
    super(3);
    declareProperty(firstUnsupportedCapabilityProp)
        .declareProperty(capabilityBitmaskProp)
        .declareProperty(behaviorVersionProp);
  }

  /** Encodes the given cluster behavior into a new value. */
  public static ClusterBehaviorValue fromClusterBehavior(final ClusterBehavior clusterBehavior) {
    return new ClusterBehaviorValue().setClusterBehavior(clusterBehavior);
  }

  /**
   * Encodes the given cluster behavior into this value, replacing all of its properties, the
   * unknown ones included.
   */
  public ClusterBehaviorValue setClusterBehavior(final ClusterBehavior clusterBehavior) {
    reset();
    firstUnsupportedCapabilityProp.setValue(clusterBehavior.firstUnsupportedCapability());
    for (final long word : clusterBehavior.capabilityBitmask()) {
      capabilityBitmaskProp.add().setValue(word);
    }
    final var behaviorVersion = clusterBehavior.behaviorVersion();
    // "" is the default, so an unknown version has a single encoding
    behaviorVersionProp.setValue(
        behaviorVersion.equals(ClusterBehavior.UNKNOWN_VERSION) ? "" : behaviorVersion.toString());
    return this;
  }

  @Override
  public int getFirstUnsupportedCapability() {
    return firstUnsupportedCapabilityProp.getValue();
  }

  @Override
  public List<Long> getCapabilityBitmask() {
    return capabilityBitmaskProp.stream().map(LongValue::getValue).toList();
  }

  @Override
  public String getBehaviorVersion() {
    return bufferAsString(behaviorVersionProp.getValue());
  }

  /** Decodes this value into a new cluster behavior. */
  public ClusterBehavior toClusterBehavior() {
    return new ClusterBehavior(
        firstUnsupportedCapabilityProp.getValue(),
        capabilityBitmaskProp.stream().mapToLong(LongValue::getValue).toArray(),
        readBehaviorVersion());
  }

  private SemanticVersion readBehaviorVersion() {
    final var rawVersion = behaviorVersionProp.getValue();
    if (rawVersion.capacity() == 0) {
      // skips the parser, which does not cache a failed parse
      return ClusterBehavior.UNKNOWN_VERSION;
    }
    try {
      return SemanticVersion.parse(bufferAsString(rawVersion))
          .orElse(ClusterBehavior.UNKNOWN_VERSION);
    } catch (final NumberFormatException e) {
      // a number does not fit an int
      return ClusterBehavior.UNKNOWN_VERSION;
    }
  }
}
