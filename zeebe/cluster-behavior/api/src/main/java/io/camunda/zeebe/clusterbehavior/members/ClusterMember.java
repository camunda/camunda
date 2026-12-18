/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.members;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import java.util.Optional;

/**
 * A live member of the cluster, as {@link ClusterMembers#snapshot()} gives it. The type and the
 * supported set are known independently of each other.
 *
 * @param id the member's ID
 * @param type what the member says it is; {@link MemberType#UNKNOWN} when it doesn't say, or when
 *     this binary doesn't know the type or can't read the value
 * @param supported the capabilities that the member's binary supports; empty when the member
 *     doesn't give them, or when this binary can't read the value
 */
public record ClusterMember(MemberId id, MemberType type, Optional<ClusterBehavior> supported) {}
