/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.previousminor;

import io.camunda.zeebe.db.impl.rocksdb.ZeebeRocksDbFactory;
import java.io.File;
import java.net.URISyntaxException;
import java.util.Arrays;
import org.rocksdb.RocksDB;

/**
 * Runs in a child JVM against the previous minor's released zeebe-db and its own RocksDB binding.
 * ZeebeRocksDbPreviousMinorIT launches it as a source file: {@code java -cp <previous minor
 * classpath> PreviousMinorReader.java <command> <args>}. The build also compiles it against the
 * current code, so it may only use public API that exists in both releases.
 *
 * <p>If you changed the public API used here and this file no longer compiles, keep the old shape
 * (an extra constructor or overload, marked deprecated) until the previous minor ships the new one.
 * One source file has to compile against both.
 *
 * <p>Commands report results as {@code key=value} lines on stdout.
 */
public final class PreviousMinorReader {

  private PreviousMinorReader() {}

  public static void main(final String[] args) throws Exception {
    final String command = args.length == 0 ? "" : args[0];
    switch (command) {
      case "binding" -> reportBinding();
      default -> {
        System.err.println("Unknown command '" + command + "', args: " + Arrays.toString(args));
        System.exit(2);
      }
    }
  }

  private static void reportBinding() throws URISyntaxException {
    RocksDB.loadLibrary();
    final RocksDB.Version version = RocksDB.rocksdbVersion();
    System.out.println("rocksdb.version=" + version);
    System.out.println("rocksdbjni.location=" + location(RocksDB.class));
    System.out.println("factory.location=" + location(ZeebeRocksDbFactory.class));
    System.out.println("rocksdbjni.classpath.count=" + countRocksDbJarsOnClasspath());
  }

  private static String location(final Class<?> type) throws URISyntaxException {
    return type.getProtectionDomain().getCodeSource().getLocation().toURI().toString();
  }

  private static long countRocksDbJarsOnClasspath() {
    return Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
        .map(entry -> new File(entry).getName())
        .filter(name -> name.startsWith("rocksdbjni-") && name.endsWith(".jar"))
        .count();
  }
}
