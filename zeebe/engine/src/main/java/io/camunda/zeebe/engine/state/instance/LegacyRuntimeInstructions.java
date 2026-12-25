/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceCreationRecordValue.ProcessInstanceCreationRuntimeInstructionValue;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import java.util.List;

/**
 * The runtime instructions with the two fields per instruction that released versions of the
 * runtime instructions state wrote. The released CREATED v1 and v2 event appliers must keep
 * persisting exactly these bytes on replay, so this class must not change.
 *
 * <p>It is stored in the same column family as {@link RuntimeInstructions}, which reads these bytes
 * as well: a missing {@code bpmnProcessIds} reads as an empty list, because an {@code
 * ArrayProperty} counts as set by default.
 */
final class LegacyRuntimeInstructions extends UnpackedObject implements DbValue {

  private final ArrayProperty<LegacyRuntimeInstruction> runtimeInstructions =
      new ArrayProperty<>("instructions", LegacyRuntimeInstruction::new);

  LegacyRuntimeInstructions() {
    super(1);
    declareProperty(runtimeInstructions);
  }

  void setRuntimeInstructions(
      final List<ProcessInstanceCreationRuntimeInstructionValue> instructions) {
    runtimeInstructions.reset();
    instructions.forEach(
        instruction -> {
          final var newInstruction = runtimeInstructions.add();
          newInstruction.setType(instruction.getType());
          newInstruction.setAfterElementId(instruction.getAfterElementId());
        });
  }

  private static final class LegacyRuntimeInstruction extends UnpackedObject {

    private final StringProperty afterElementIdProp = new StringProperty("afterElementId", "");
    private final EnumProperty<RuntimeInstructionType> typeProp =
        new EnumProperty<>(
            "type",
            RuntimeInstructionType.class,
            RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE);

    LegacyRuntimeInstruction() {
      super(2);
      declareProperty(afterElementIdProp);
      declareProperty(typeProp);
    }

    void setAfterElementId(final String afterElementId) {
      afterElementIdProp.setValue(afterElementId);
    }

    void setType(final RuntimeInstructionType type) {
      typeProp.setValue(type);
    }
  }
}
