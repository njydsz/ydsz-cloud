package com.njydsz.literule.web.handler;

import java.lang.reflect.Constructor;

import org.springframework.core.env.Environment;

/** Test accessor for the package-protected exception handler constructor. */
public final class LiteruleExceptionHandlerAccessor {

  private LiteruleExceptionHandlerAccessor() {}

  public static LiteruleExceptionHandler create(Environment environment) {
    try {
      Constructor<LiteruleExceptionHandler> constructor =
          LiteruleExceptionHandler.class.getDeclaredConstructor(Environment.class);
      constructor.setAccessible(true);
      return constructor.newInstance(environment);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Unable to construct LiteruleExceptionHandler", e);
    }
  }
}
