/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.mutable;

import io.camunda.zeebe.engine.state.immutable.StorageOrdinalManagementState;
import io.camunda.zeebe.engine.state.storageordinal.PersistedManagementStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;

/**
 * Write access to the cluster view of the storage ordinals and to the storage ordinal that is
 * active for a scope.
 */
public interface MutableStorageOrdinalManagementState
    extends StorageOrdinalManagementState,
        MutableStorageOrdinalState<
            StorageOrdinalManagementRecord, PersistedManagementStorageOrdinal> {}
