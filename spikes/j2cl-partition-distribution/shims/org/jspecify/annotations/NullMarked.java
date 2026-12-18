package org.jspecify.annotations;

import java.lang.annotation.ElementType;
import java.lang.annotation.Target;

/** J2CL spike shim: the real jspecify 1.0 annotation uses ElementType.MODULE (Java 9), which the --release=8 pipeline rejects. */
@Target({ElementType.PACKAGE, ElementType.TYPE, ElementType.METHOD, ElementType.CONSTRUCTOR})
public @interface NullMarked {}
