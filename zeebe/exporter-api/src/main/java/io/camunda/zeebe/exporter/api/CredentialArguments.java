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
 * Marks {@link Exporter} arguments as credentials. Literal values trigger a warning or, if {@code
 * camunda.secrets.reject-literal-credentials} is enabled, prevent startup.
 *
 * <p>Any string argument can reference a configuration secret, even if it's not listed here.
 *
 * <pre>{@code
 * @CredentialArguments({"password", "auth.token"})
 * public final class MyExporter implements Exporter { ... }
 * }</pre>
 *
 * <p>Subclasses inherit the declaration unless they declare their own.
 */
@Documented
@Inherited
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface CredentialArguments {

  /** Dot-separated argument paths, e.g. {@code auth.token}. */
  String[] value();
}
