/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo.processor;

import io.camunda.zeebe.msgpack.pojo.MsgpackObject;
import io.camunda.zeebe.msgpack.pojo.MsgpackValue;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.ElementFilter;
import javax.tools.Diagnostic.Kind;
import javax.tools.StandardLocation;
import org.jspecify.annotations.Nullable;

/** Generates a codec, operations and a JSON schema for every {@link MsgpackObject}. */
@SupportedAnnotationTypes({
  "io.camunda.zeebe.msgpack.pojo.MsgpackObject",
  "io.camunda.zeebe.msgpack.pojo.MsgpackValue"
})
public final class MsgpackObjectProcessor extends AbstractProcessor {

  @Override
  public SourceVersion getSupportedSourceVersion() {
    return SourceVersion.latestSupported();
  }

  @Override
  public boolean process(
      final Set<? extends TypeElement> annotations, final RoundEnvironment roundEnv) {
    for (final var element : roundEnv.getElementsAnnotatedWith(MsgpackValue.class)) {
      validateValue((TypeElement) element);
    }
    final var builder = new ModelBuilder(processingEnv);
    for (final Element element : roundEnv.getElementsAnnotatedWith(MsgpackObject.class)) {
      if (element.getKind() != ElementKind.CLASS) {
        error(element, "@MsgpackObject can only be applied to classes");
        continue;
      }
      try {
        final var model = builder.build((TypeElement) element);
        write(model.pkg(), model.name() + "Codec", CodecRenderer.codec(model), element);
        write(model.pkg(), model.name() + "Ops", OpsRenderer.ops(model), element);
        writeSchema(model, element);
      } catch (final IllegalArgumentException e) {
        error(element, String.valueOf(e.getMessage()));
      }
    }
    return true;
  }

  private void validateValue(final TypeElement type) {
    if ((type.getKind() != ElementKind.CLASS && type.getKind() != ElementKind.RECORD)
        || !type.getTypeParameters().isEmpty()
        || type.getAnnotation(MsgpackObject.class) != null) {
      error(type, "@MsgpackValue requires a non-generic class or record without @MsgpackObject");
      return;
    }
    final var elements = processingEnv.getElementUtils();
    final var reader = elements.getTypeElement("io.camunda.zeebe.msgpack.spec.MsgPackReader");
    final var writer = elements.getTypeElement("io.camunda.zeebe.msgpack.spec.MsgPackWriter");
    final var intType = processingEnv.getTypeUtils().getPrimitiveType(TypeKind.INT);
    requireMethod(type, true, type.asType(), "read", reader);
    requireMethod(type, false, intType, "write", writer);
    requireMethod(type, false, intType, "getLength", null);
  }

  private void requireMethod(
      final TypeElement type,
      final boolean isStatic,
      final TypeMirror result,
      final String name,
      final @Nullable TypeElement parameter) {
    final var types = processingEnv.getTypeUtils();
    for (final var method : ElementFilter.methodsIn(type.getEnclosedElements())) {
      final var arguments = method.getParameters();
      if (method.getSimpleName().contentEquals(name)
          && method.getModifiers().contains(Modifier.PUBLIC)
          && method.getModifiers().contains(Modifier.STATIC) == isStatic
          && types.isSameType(method.getReturnType(), result)
          && (parameter == null
              ? arguments.isEmpty()
              : arguments.size() == 1
                  && types.isSameType(arguments.getFirst().asType(), parameter.asType()))) {
        return;
      }
    }
    error(
        type,
        "@MsgpackValue requires public %s%s %s(%s)"
            .formatted(
                isStatic ? "static " : "",
                result,
                name,
                parameter == null ? "" : parameter.getSimpleName()));
  }

  private void write(
      final String pkg, final String cls, final String source, final Element origin) {
    try (final Writer writer =
        processingEnv.getFiler().createSourceFile(pkg + "." + cls, origin).openWriter()) {
      writer.write(source);
    } catch (final IOException e) {
      error(origin, "Could not write " + cls + ": " + e.getMessage());
    }
  }

  private void writeSchema(final Model model, final Element origin) {
    final var file = model.name() + ".json";
    try (final var output =
        processingEnv
            .getFiler()
            .createResource(StandardLocation.SOURCE_OUTPUT, model.pkg(), file, origin)
            .openOutputStream()) {
      output.write(SchemaRenderer.schema(model).getBytes(StandardCharsets.UTF_8));
    } catch (final IOException e) {
      error(origin, "Could not write " + file + ": " + e.getMessage());
    }
  }

  private void error(final Element element, final String message) {
    processingEnv.getMessager().printMessage(Kind.ERROR, message, element);
  }
}
