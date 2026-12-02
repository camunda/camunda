/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.protocol.record;

/**
 * Marker interface for the typed value of a record. Concrete value types (for example {@link
 * io.camunda.zeebe.protocol.record.value.JobRecordValue}) are {@code @Value.Immutable} and extend
 * this interface.
 *
 * <p>This interface deliberately carries neither {@code @Value.Immutable} nor {@link
 * ImmutableProtocol}: it declares no attributes, so its immutable mirror would be an empty class,
 * and {@link ImmutableProtocol} enables {@code deepImmutablesDetection}. Every generated builder
 * with a {@code RecordValue} attribute would then copy that attribute through {@code
 * ImmutableRecordValue.builder().from(value).build()}; copying an attribute-less type copies
 * nothing, so the builder would silently replace the supplied value with an empty one. Do not add
 * either annotation back: {@code NestedRecordValueTest} guards this behaviour. Leaving them off
 * also silences one {@code immutables:subtype} warning per {@code *RecordValue} interface.
 */
public interface RecordValue extends JsonSerializable {}
