/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.test.broker.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.AsyncRequestRecord;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.record.ImmutableProtocol;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordAssert;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.ValueTypeMapping;
import io.camunda.zeebe.protocol.record.value.ImmutableVariableSourceValue;
import io.camunda.zeebe.protocol.record.value.VariableSourceValue;
import java.util.EnumSet;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.agrona.concurrent.UnsafeBuffer;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

@Execution(ExecutionMode.CONCURRENT)
final class ProtocolFactoryTest {
  private final ProtocolFactory factory = new ProtocolFactory();

  @Test
  void shouldUseSameSeedOnConstruction() {
    // given
    final var factoryB = new ProtocolFactory();

    // when
    final var seedA = factory.getSeed();
    final var seedB = factoryB.getSeed();

    // then
    assertThat(seedA).isEqualTo(seedB);
  }

  @Test
  void shouldGenerateRecordDeterministically() {
    // given
    final var factoryB = new ProtocolFactory(factory.getSeed());

    // when
    final var recordA = factory.generateRecord();
    final var recordB = factoryB.generateRecord();

    // then
    assertThat(recordA).isEqualTo(recordB);
  }

  @Test
  void shouldGenerateRecordsDeterministically() {
    // given
    final var factoryB = new ProtocolFactory(factory.getSeed());

    // when
    final var recordsA = factory.generateRecords().limit(5).collect(Collectors.toList());
    final var recordsB = factoryB.generateRecords().limit(5).collect(Collectors.toList());

    // then
    assertThat(recordsA).containsExactlyElementsOf(recordsB);
  }

  @Test
  void shouldRandomizeRecordsWithDifferentSeeds() {
    // given
    final var factoryB = new ProtocolFactory(1L);

    // when
    final var recordA = factory.generateRecord();
    final var recordB = factoryB.generateRecord();

    // then
    assertThat(recordA).isNotEqualTo(recordB);
  }

  @Test
  void shouldRandomizeRecords() {
    // given

    // then
    assertThat(factory.generateRecord())
        .isNotEqualTo(factory.generateRecord())
        .isNotEqualTo(factory.generateRecord());
  }

  @ParameterizedTest
  @MethodSource("provideValueTypes")
  void shouldSetAllPropertiesOfGeneratedRecordValue(final ValueType valueType) {
    // given
    final var valueClass = ValueTypeMapping.get(valueType).getValueClass();

    // when
    final var recordValue = factory.generateObject(valueClass);

    // then
    assertThat(recordValue).hasNoNullFieldsOrPropertiesExcept("initShim");
  }

  @Test
  void shouldGenerateValuesWhoseGettersMatchTheirFields() {
    // given a type with several default attributes, for which Immutables generates an internal
    // init shim that must not be populated

    // when
    final var source = factory.generateObject(VariableSourceValue.class);

    // then
    final var rebuiltFromGetters = ImmutableVariableSourceValue.builder().from(source).build();
    assertThat(rebuiltFromGetters).isEqualTo(source);
  }

  @Test
  void shouldSetAllPropertiesOfGeneratedRecord() {
    // given

    // when
    final var record = factory.generateRecord();

    // then - Immutables clears its internal InitShim once the record is built
    assertThat(record).hasNoNullFieldsOrPropertiesExcept("initShim");
  }

  @Test
  void shouldGenerateForAllAcceptedValueTypes() {
    // given
    final var acceptedValueTypes = ValueTypeMapping.getAcceptedValueTypes();

    // when
    final var records = factory.generateForAllValueTypes().toList();

    // then
    assertThat(records)
        .as("should generate one record for each value type")
        .map(Record::getValueType)
        .containsExactlyInAnyOrderElementsOf(acceptedValueTypes);
  }

  @ParameterizedTest
  @MethodSource("provideValueTypes")
  void shouldGenerateRecordWithCorrectValueAndIntentTypes(final ValueType valueType) {
    // given
    final var valueTypeMapping = ValueTypeMapping.get(valueType);

    // when
    final var record = factory.generateRecord(valueType);

    // then
    RecordAssert.assertThat(record).hasValueType(valueType);
    assertThat(record.getValue()).isInstanceOf(valueTypeMapping.getValueClass());
    assertThat(record.getIntent()).isInstanceOf(valueTypeMapping.getIntentClass());
  }

  @ParameterizedTest
  @MethodSource("provideValueTypes")
  void shouldPopulateIntentForNestedValueType(final ValueType valueType) {
    // given
    final var valueTypes = ValueTypeMapping.getAcceptedValueTypes().stream().toList();
    final var random =
        new EasyRandom() {
          @Override
          public int nextInt(final int bound) {
            return bound == valueTypes.size()
                ? valueTypes.indexOf(valueType)
                : super.nextInt(bound);
          }
        };
    final var record = new AsyncRequestRecord();

    // when
    ImplRecordValuePopulator.populate(record, random);

    // then
    assertThat(record.getValueType()).isEqualTo(valueType);
    assertThat(record.getIntent()).isInstanceOf(ValueTypeMapping.get(valueType).getIntentClass());
  }

  @ParameterizedTest
  @MethodSource("provideProtocolClasses")
  void shouldGenerateForAllProtocolClasses(final Class<?> protocolClass) {
    // given

    // when - Record cannot be generated directly due to its generic parameter
    final Object generatedObject =
        Record.class.equals(protocolClass)
            ? factory.generateRecord()
            : factory.generateObject(protocolClass);

    // then
    assertThat(generatedObject).isInstanceOf(protocolClass);
    assertThat(generatedObject.getClass())
        .as("should be an Immutable implementation of the protocol class")
        .isNotEqualTo(protocolClass)
        .hasAnnotation(ImmutableProtocol.Type.class);
  }

  @Test
  void shouldOnlyGeneratedAcceptedRecordType() {
    // given
    final var acceptedRecordTypes =
        EnumSet.complementOf(EnumSet.of(RecordType.NULL_VAL, RecordType.SBE_UNKNOWN));

    // when
    final var records = factory.generateRecords().limit(10).toList();

    // then
    assertThat(records).extracting(Record::getRecordType).hasSameElementsAs(acceptedRecordTypes);
  }

  @Test
  void shouldNeverProduceANegativeLong() {
    // given

    // when
    final var generatedValues =
        IntStream.range(0, 10)
            .mapToLong(ignored -> factory.generateObject(Long.class))
            .boxed()
            .toList();

    // then
    assertThat(generatedValues).allSatisfy(value -> assertThat(value).isNotNegative());
  }

  @Test
  void shouldNeverProduceANegativePrimitiveLong() {
    // given

    // when
    final var generatedValues =
        IntStream.range(0, 10)
            .mapToLong(ignored -> factory.generateObject(long.class))
            .boxed()
            .toList();

    // then
    assertThat(generatedValues).allSatisfy(value -> assertThat(value).isNotNegative());
  }

  @Test
  void shouldGeneratePositionsThatProtocolCanEncodeWithAPartitionId() {
    // given

    // when
    final var positions = factory.generateRecords().limit(1000).map(Record::getPosition).toList();

    // then
    assertThat(positions)
        .allSatisfy(position -> assertThat(Protocol.encodePartitionId(1, position)).isPositive());
  }

  private static Stream<ValueType> provideValueTypes() {
    return ValueTypeMapping.getAcceptedValueTypes().stream();
  }

  @ParameterizedTest
  @MethodSource("provideValueTypes")
  void shouldEncodeGeneratedImplementationValues(final ValueType valueType) {
    // given
    final var value = (MsgpackRecordValue) factory.generateImplRecordValue(valueType);

    // when
    final var bytes = new UnsafeBuffer(new byte[value.getLength()]);
    value.write(bytes, 0);

    final var decoded = MsgpackRecordValue.fromValueType(valueType);
    decoded.wrap(bytes, 0, bytes.capacity());
    final var encodedAgain = new UnsafeBuffer(new byte[decoded.getLength()]);
    decoded.write(encodedAgain, 0);

    // then
    assertThat(encodedAgain).isEqualTo(bytes);
  }

  @Test
  void shouldPopulateNestedObjectsInImplRecordValue() {
    // given - CommandDistributionRecord has AuthInfo which is not part of the
    // CommandDistributionRecordValue interface

    // when
    final var record =
        factory.generateRecordWithImplValue(
            ValueType.COMMAND_DISTRIBUTION, UnaryOperator.identity());

    // then
    RecordAssert.assertThat(record).hasValueType(ValueType.COMMAND_DISTRIBUTION);

    // Cast to implementation class to access AuthInfo
    final var implValue = (CommandDistributionRecord) record.getValue();
    assertThat(implValue.getIntent())
        .isInstanceOf(ValueTypeMapping.get(implValue.getValueType()).getIntentClass());

    // Verify AuthInfo is populated
    final var authInfo = implValue.getAuthInfo();
    assertThat(authInfo).isNotNull();
    assertThat(authInfo.getFormat()).isNotNull();
    assertThat(authInfo.hasAnyClaims()).isTrue();
  }

  @Test
  void shouldPopulateArrayPropertiesInImplRecordValue() {
    // given - JobRecord has array properties (tags and changedAttributes)

    // when
    final var record = factory.generateRecordWithImplValue(ValueType.JOB, UnaryOperator.identity());

    // then
    RecordAssert.assertThat(record).hasValueType(ValueType.JOB);

    // Cast to implementation class to access array properties
    final var implValue = (JobRecord) record.getValue();

    // Verify tags array is populated
    assertThat(implValue.getTags()).isNotEmpty();

    // Verify changedAttributes array is populated
    assertThat(implValue.getChangedAttributes()).isNotEmpty();

    // If arrays are populated, verify they contain valid data
    if (!implValue.getTags().isEmpty()) {
      assertThat(implValue.getTags()).allMatch(tag -> tag != null && !tag.isEmpty());
    }

    if (!implValue.getChangedAttributes().isEmpty()) {
      assertThat(implValue.getChangedAttributes())
          .allMatch(attr -> attr != null && !attr.isEmpty());
    }
  }

  private static Stream<Class<?>> provideProtocolClasses() {
    return ProtocolFactory.findProtocolTypes().loadClasses().stream();
  }
}
