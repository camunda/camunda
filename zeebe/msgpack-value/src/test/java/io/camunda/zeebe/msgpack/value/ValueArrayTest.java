/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.value;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class ValueArrayTest {
  @Test
  void shouldInsertNewElementsIntoTheBackingList() {
    // given
    final var elements = new ArrayList<Object>();
    final var view = ValueArray.wrap(elements, Object::new);

    // when
    final var last = view.add();
    final var first = view.add(0);

    // then
    assertThat(first).isNotSameAs(last);
    assertThat(elements).containsExactly(first, last);
    assertThat(view.remove(0)).isSameAs(first);
    assertThat(elements).containsExactly(last);
  }

  @Test
  void shouldReflectChangesToTheBackingList() {
    // given
    final var elements = new ArrayList<Object>();
    final var view = ValueArray.wrap(elements, Object::new);

    // when
    final var item = new Object();
    elements.add(item);

    // then
    assertThat(view.size()).isOne();
    assertThat(view.get(0)).isSameAs(item);
    assertThat(view).containsExactly(item);
    assertThat(view.stream()).containsExactly(item);
  }

  @Test
  void shouldPreserveReadOnlyLists() {
    // given
    final var view = ValueArray.wrap(List.of(new Object()), Object::new);

    // when / then
    assertThatThrownBy(view::add).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> view.add(0)).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> view.remove(0)).isInstanceOf(UnsupportedOperationException.class);
  }
}
