package org.slf4j;

/** J2CL spike shim: the slf4j-api Logger is not transpilable (reflection/ServiceLoader); logging is a no-op. */
public interface Logger {
  void warn(String format, Object arg);
}
