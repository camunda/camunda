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
package io.camunda.zeebe.exporter.api;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares which arguments of an {@link Exporter} hold credentials, such as a password or a token,
 * so that a literal value in one of them is reported like any other literal credential in the
 * configuration. Any string argument can refer to a configuration secret, whether it is declared
 * here or not.
 *
 * <pre>{@code
 * @CredentialArguments({"password", "auth.token"})
 * public final class MyExporter implements Exporter { ... }
 * }</pre>
 *
 * <p>An exporter without credential arguments declares an empty list, so that it can be told from
 * an exporter that doesn't say. A subclass of an exporter has its credential arguments, unless it
 * declares its own.
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface CredentialArguments {

  /**
   * The paths of the credential arguments in the exporter's arguments, with a dot between the keys
   * of nested maps, such as {@code auth.token}.
   */
  String[] value();
}
