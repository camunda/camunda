/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.clustervariable;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.record.value.ClusterVariableKind;
import io.camunda.zeebe.protocol.record.value.ClusterVariableScope;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Map;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class ClusterVariableRecordTest {

  @Test
  void shouldKeepMetadataWhenCallerReusesWrapper() {
    // given
    final var metadata = Map.of("version", "1");
    final var buffer = new UnsafeBuffer(MsgPackConverter.convertToMsgPack(metadata));
    final var record = new ClusterVariableRecord().setName("config").setMetadata(buffer);

    // when
    buffer.wrap(MsgPackConverter.convertToMsgPack(Map.of("version", "2")));
    final var decoded = new ClusterVariableRecord();
    decoded.wrap(BufferUtil.createCopy(record));

    // then
    assertThat(decoded.getMetadata()).containsExactlyEntriesOf(metadata);
  }

  @Test
  void shouldKeepValueViewWhenCallerReusesWrapper() {
    // given
    final var buffer = new UnsafeBuffer(MsgPackConverter.convertToMsgPack("123"));
    final var record = new ClusterVariableRecord().setValue(buffer);

    // when
    buffer.wrap(MsgPackConverter.convertToMsgPack("456"));

    // then
    assertThat(record.getValue()).isEqualTo("123");
  }

  @Test
  void shouldRoundTripFieldsViaMsgPack() {
    // given
    final var metadata = Map.of("credentialType", "OAUTH2", "version", "1");
    final var original =
        new ClusterVariableRecord()
            .setName("myVar")
            .setScope(ClusterVariableScope.GLOBAL)
            .setTenantId("<default>")
            .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack("\"value\"")))
            .setMetadata(new UnsafeBuffer(MsgPackConverter.convertToMsgPack(metadata)));

    // when
    final var copy = new ClusterVariableRecord();
    copy.copyFrom(original);

    // then
    assertThat(copy.getName()).isEqualTo(original.getName());
    assertThat(copy.getScope()).isEqualTo(original.getScope());
    assertThat(copy.getTenantId()).isEqualTo(original.getTenantId());
    assertThat(copy.getValue()).isEqualTo(original.getValue());
    assertThat(copy.getMetadata()).containsExactlyInAnyOrderEntriesOf(metadata);
  }

  @Test
  void shouldRoundTripKindViaMsgPack() {
    // given
    final var original =
        new ClusterVariableRecord()
            .setName("myVar")
            .setScope(ClusterVariableScope.GLOBAL)
            .setTenantId("<default>")
            .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack("\"value\"")))
            .setKind(ClusterVariableKind.SECRET_REFERENCE);

    // when
    final var copy = new ClusterVariableRecord();
    copy.copyFrom(original);

    // then
    assertThat(copy.getKind()).isEqualTo(ClusterVariableKind.SECRET_REFERENCE);
  }

  @Test
  void shouldDefaultKindToJsonWhenNotSet() {
    // given / when
    final var record = new ClusterVariableRecord();

    // then
    assertThat(record.getKind()).isEqualTo(ClusterVariableKind.JSON);
  }

  @Test
  void shouldReturnEmptyMetadataIfNotSet() {
    // given
    final var original =
        new ClusterVariableRecord()
            .setName("myVar")
            .setScope(ClusterVariableScope.GLOBAL)
            .setTenantId("<default>")
            .setValue(new UnsafeBuffer(MsgPackConverter.convertToMsgPack("\"value\"")));

    // when
    final var copy = new ClusterVariableRecord();
    copy.copyFrom(original);

    // then
    assertThat(copy.getName()).isEqualTo(original.getName());
    assertThat(copy.getScope()).isEqualTo(original.getScope());
    assertThat(copy.getTenantId()).isEqualTo(original.getTenantId());
    assertThat(copy.getValue()).isEqualTo(original.getValue());
    assertThat(copy.getMetadata()).isEmpty();
  }
}
