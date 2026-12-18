package org.jspecify.annotations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Target;

/** J2CL spike shim, see {@link NullMarked}. */
@Target(ElementType.TYPE_USE)
public @interface Nullable {}
