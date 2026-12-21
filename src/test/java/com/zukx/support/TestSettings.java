package com.zukx.support;

import java.io.IOException;
import java.util.Locale;
import java.util.Properties;
import java.util.function.UnaryOperator;

/**
 * Settings for tests that open their own connections instead of booting Quarkus.
 *
 * <p>They read the test {@code application.properties} with the same precedence Quarkus applies: a
 * system property beats an environment variable, which beats the file. Without this they would keep
 * using the file's database while every other test had been pointed somewhere else.
 */
public final class TestSettings {
  private final Properties file;

  private TestSettings(Properties file) {
    this.file = file;
  }

  public static TestSettings load() throws IOException {
    var file = new Properties();
    try (var input = TestSettings.class.getResourceAsStream("/application.properties")) {
      file.load(input);
    }
    return new TestSettings(file);
  }

  public String get(String key) {
    return resolve(file, key, System::getProperty, System::getenv);
  }

  static String resolve(
      Properties file,
      String key,
      UnaryOperator<String> system,
      UnaryOperator<String> environment) {
    String override = system.apply(key);
    if (override == null) {
      override = environment.apply(key.replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT));
    }
    return override == null ? file.getProperty(key) : override;
  }
}
