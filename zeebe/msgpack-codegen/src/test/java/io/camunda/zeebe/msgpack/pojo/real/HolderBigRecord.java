/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.real;

import io.camunda.zeebe.msgpack.pojo.Decoding;
import io.camunda.zeebe.msgpack.pojo.MsgpackBufferValue;
import io.camunda.zeebe.msgpack.pojo.MsgpackCodec;
import io.camunda.zeebe.msgpack.pojo.MsgpackOps;
import io.camunda.zeebe.msgpack.pojo.RequiredBuffer;
import io.camunda.zeebe.msgpack.pojo.RequiredInt;
import io.camunda.zeebe.msgpack.pojo.RequiredLong;
import io.camunda.zeebe.msgpack.pojo.UnknownProperties;
import io.camunda.zeebe.msgpack.pojo.annotation.*;
import java.util.ArrayList;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The big record as a generated POJO, with both holder ({@link RequiredLong}, {@link RequiredInt})
 * and boxed ({@code @Nullable Long}, {@code @Nullable Integer}) required longs and ints.
 */
@MsgpackObject
@NullMarked
public final class HolderBigRecord extends MsgpackBufferValue<HolderBigRecord> {
  final RequiredLong key = new RequiredLong();
  @Nullable Long parentKey;
  final RequiredInt partitionId = new RequiredInt();
  @Nullable Integer index;
  @Nullable Boolean active;
  @Nullable RecordKind kind;
  @Nullable DirectBuffer name;

  @Binary final RequiredBuffer data = new RequiredBuffer();

  long flowScopeKey = -1L;
  int retries = 0;
  boolean interrupted = false;
  RecordKind state = RecordKind.ONE;
  final UnsafeBuffer tenantId = new UnsafeBuffer("<default>".getBytes());

  @Binary final RequiredBuffer payload = new RequiredBuffer();

  @Raw final RequiredBuffer raw = new RequiredBuffer();

  final List<DirectBuffer> tags = new ArrayList<>();
  final GeneratedChild nested = new GeneratedChild();
  final LegacyChild legacy = new LegacyChild();

  final UnknownProperties unknown = new UnknownProperties();

  @Override
  protected MsgpackCodec<HolderBigRecord> codec() {
    return HolderBigRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<HolderBigRecord> ops() {
    return HolderBigRecordOps.INSTANCE;
  }

  public long getKey() {
    return key.get();
  }

  public long getParentKey() {
    return Decoding.required(parentKey, "parentKey");
  }

  public int getPartitionId() {
    return partitionId.get();
  }

  public int getIndex() {
    return Decoding.required(index, "index");
  }

  public void fillExcept(final String skipped) {
    if (!"key".equals(skipped)) {
      key.set(2251799813685249L);
    }
    if (!"parentKey".equals(skipped)) {
      parentKey = Long.MIN_VALUE + 1;
    }
    if (!"partitionId".equals(skipped)) {
      partitionId.set(3);
    }
    if (!"index".equals(skipped)) {
      index = 7;
    }
    if (!"active".equals(skipped)) {
      active = true;
    }
    if (!"kind".equals(skipped)) {
      kind = RecordKind.THREE;
    }
    if (!"name".equals(skipped)) {
      name = new UnsafeBuffer("task-7".getBytes());
    }
    if (!"data".equals(skipped)) {
      data.set(new UnsafeBuffer(new byte[] {1, 2}));
    }
    flowScopeKey = 2251799813685300L;
    retries = 2;
    interrupted = true;
    state = RecordKind.TWO;
    tenantId.wrap("tenant-a".getBytes());
    if (!"payload".equals(skipped)) {
      payload.set(new UnsafeBuffer("{\"orderId\":1}".getBytes()));
    }
    if (!"raw".equals(skipped)) {
      raw.set(new UnsafeBuffer(new byte[] {(byte) 0xa3, 'a', 'b', 'c'}));
    }
    for (int i = 0; i < 3; i++) {
      tags.add(new UnsafeBuffer(("tag-" + i).getBytes()));
    }
    nested.fill(5);
    legacy.fill(6);
  }
}
