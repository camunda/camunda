package org.slf4j;

/** J2CL spike shim, see {@link Logger}. */
public final class LoggerFactory {
  private LoggerFactory() {}

  public static Logger getLogger(final Class<?> clazz) {
    return (format, arg) -> {};
  }
}
