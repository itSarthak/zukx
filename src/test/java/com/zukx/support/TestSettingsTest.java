package com.zukx.support;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

class TestSettingsTest {
  private static final String KEY = "quarkus.datasource.jdbc.url";
  private static final String ENV_KEY = "QUARKUS_DATASOURCE_JDBC_URL";

  @Test
  void usesTheFileValueWhenNothingOverridesIt() {
    assertEquals("from-file", resolve(Map.of(), Map.of()));
  }

  @Test
  void letsTheEnvironmentVariableOverrideTheFile() {
    assertEquals("from-env", resolve(Map.of(), Map.of(ENV_KEY, "from-env")));
  }

  @Test
  void letsTheSystemPropertyOverrideTheEnvironmentVariable() {
    assertEquals("from-system", resolve(Map.of(KEY, "from-system"), Map.of(ENV_KEY, "from-env")));
  }

  private static String resolve(Map<String, String> system, Map<String, String> environment) {
    var file = new Properties();
    file.setProperty(KEY, "from-file");
    return TestSettings.resolve(file, KEY, system::get, environment::get);
  }
}
