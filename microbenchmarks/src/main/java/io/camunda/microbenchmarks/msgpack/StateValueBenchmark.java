/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.microbenchmarks.msgpack;

import io.camunda.zeebe.engine.state.variable.VariableInstance;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationChunkRecord;
import io.camunda.zeebe.protocol.impl.record.value.batchoperation.BatchOperationItem;
import io.camunda.zeebe.protocol.record.value.BatchOperationChunkRecordValue.BatchOperationItemValue;
import io.camunda.zeebe.util.buffer.BufferReader;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import org.agrona.concurrent.UnsafeBuffer;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

/**
 * Compares hand-written {@code UnpackedObject}s ({@code impl=unpacked}) with plain classes using a
 * generated codec ({@code impl=generated}) that store the same bytes, for the access patterns of
 * state values: writing a value, reading into a fresh instance, reading into a reused instance and
 * deep copying into a reused instance ({@code BufferReader.copyFrom} serializes to a new array and
 * reads it back, the generated {@code copyFrom} copies field by field).
 *
 * <p>{@code variable} compares against {@link VariableInstance}, {@code full} mixes field types,
 * and {@code big} is shaped like an element instance with 20 properties, 4 of them required. {@code
 * chunk4} and {@code chunk64} read the same {@link BatchOperationChunkRecord} bytes with 4 and 64
 * nested items. Run with the {@code gc} profiler to see allocations per operation.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 2, time = 5, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 10, timeUnit = TimeUnit.SECONDS)
@Fork(
    value = 2,
    jvmArgsAppend = {"-Xms1G", "-Xmx1G", "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED"})
public class StateValueBenchmark {

  public static void main(final String[] args) throws RunnerException {
    final Options options =
        new OptionsBuilder()
            .addProfiler("gc")
            .include(StateValueBenchmark.class.getSimpleName())
            .build();
    new Runner(options).run();
  }

  @Benchmark
  public int write(final BenchmarkState state) {
    final int i = state.nextIndex();
    return state.writers.get(i).write(state.buffers[i], 0);
  }

  @Benchmark
  public BufferReader readIntoFreshInstance(final BenchmarkState state) {
    final int i = state.nextIndex();
    final var result = state.factory.get();
    final var buffer = state.buffers[i];
    result.wrap(buffer, 0, buffer.capacity());
    return result;
  }

  @Benchmark
  public BufferReader readIntoReusedInstance(final BenchmarkState state) {
    final int i = state.nextIndex();
    final var result = state.reused;
    final var buffer = state.buffers[i];
    result.wrap(buffer, 0, buffer.capacity());
    return result;
  }

  @Benchmark
  public BufferReader copyIntoReusedInstance(final BenchmarkState state) {
    state.copyAt.accept(state.nextIndex());
    return state.reused;
  }

  @State(Scope.Thread)
  public static class BenchmarkState {

    @Param({"variable", "full", "big", "chunk4", "chunk64"})
    public String value;

    @Param({"unpacked", "generated"})
    public String impl;

    List<? extends BufferWriter> writers;
    UnsafeBuffer[] buffers;
    Supplier<BufferReader> factory;
    BufferReader reused;
    IntConsumer copyAt;
    int index;

    @Setup
    public void setup() {
      buffers = new UnsafeBuffer[value.startsWith("chunk") ? 1_000 : 10_000];

      switch (value + "/" + impl) {
        case "variable/unpacked" ->
            init(
                VariableInstance::new,
                i -> {
                  final var payload = variableValue(i);
                  return new VariableInstance()
                      .setKey(100L + i)
                      .setValue(payload, 0, payload.capacity());
                },
                VariableInstance::copyFrom);
        case "variable/generated" ->
            init(
                PojoVariable::new,
                i -> new PojoVariable().setKey(100L + i).setValue(variableValue(i)),
                PojoVariable::copyFrom);
        case "full/unpacked" ->
            init(UnpackedFull::new, i -> new UnpackedFull().fill(i), UnpackedFull::copyFrom);
        case "full/generated" ->
            init(PojoFull::new, i -> new PojoFull().fill(i), PojoFull::copyFrom);
        case "big/unpacked" ->
            init(UnpackedBig::new, i -> new UnpackedBig().fill(i), UnpackedBig::copyFrom);
        case "big/generated" -> init(PojoBig::new, i -> new PojoBig().fill(i), PojoBig::copyFrom);
        case "chunk4/unpacked", "chunk4/generated" -> initChunks(4);
        case "chunk64/unpacked", "chunk64/generated" -> initChunks(64);
        default -> throw new IllegalArgumentException(value + "/" + impl);
      }
    }

    private void initChunks(final int itemCount) {
      if ("unpacked".equals(impl)) {
        init(
            BatchOperationChunkRecord::new,
            i -> chunk(i, itemCount),
            BatchOperationChunkRecord::copyFrom);
      } else {
        init(
            PojoBatchOperationChunk::new,
            i -> {
              final var generated = new PojoBatchOperationChunk();
              generated.wrap(BufferUtil.createCopy(chunk(i, itemCount)));
              return generated;
            },
            PojoBatchOperationChunk::copyFrom);
      }
    }

    private static BatchOperationChunkRecord chunk(final int seed, final int itemCount) {
      final long key = 2_251_799_813_685_249L + (long) seed * (itemCount + 1);
      final var items = new ArrayList<BatchOperationItemValue>(itemCount);
      for (int i = 0; i < itemCount; i++) {
        final long processKey = key + i + 1;
        items.add(new BatchOperationItem(processKey, processKey, processKey, i % 3));
      }
      return new BatchOperationChunkRecord()
          .setBatchOperationKey(key)
          .setStorageOrdinal(seed % 3)
          .setItems(items);
    }

    private <T extends BufferReader & BufferWriter> void init(
        final Supplier<T> newInstance, final IntFunction<T> filled, final BiConsumer<T, T> copy) {
      factory = newInstance::get;
      final T instance = newInstance.get();
      reused = instance;
      final var sources = new ArrayList<T>(buffers.length);
      writers = sources;
      copyAt = i -> copy.accept(instance, sources.get(i));
      for (int i = 0; i < buffers.length; i++) {
        final T writer = filled.apply(i);
        sources.add(writer);
        buffers[i] = new UnsafeBuffer(new byte[writer.getLength()]);
        if (writer.write(buffers[i], 0) != buffers[i].capacity()) {
          throw new IllegalStateException("Incorrect encoded length for " + value + "/" + impl);
        }
      }
    }

    int nextIndex() {
      final int current = index;
      index = (current + 1) % buffers.length;
      return current;
    }

    private static UnsafeBuffer variableValue(final int seed) {
      return new UnsafeBuffer(MsgPackConverter.convertToMsgPack(Map.of("orderId", seed)));
    }
  }
}
