/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package dev.camunda.spike;

import org.teavm.jso.JSBody;
import org.teavm.jso.JSFunctor;
import org.teavm.jso.JSObject;

/** Installs the same {@code zeebe.PartitionDistribution} global the J2CL build exposes. */
public final class TeaVmMain {

  @JSFunctor
  public interface Distribute extends JSObject {
    String apply(int partitions, int rf, int clusterSize, String zones, boolean zoned);
  }

  @JSFunctor
  public interface Members extends JSObject {
    String apply(int clusterSize, String zones, boolean zoned);
  }

  @JSBody(
      params = {"d", "m"},
      script =
          "var g = typeof globalThis !== 'undefined' ? globalThis : window;"
              + "g.zeebe = g.zeebe || {};"
              + "g.zeebe.PartitionDistribution = {distribute: d, members: m};")
  private static native void install(Distribute d, Members m);

  public static void main(final String[] args) {
    install(PartitionDistribution::distribute, PartitionDistribution::members);
  }
}
