package com.zukx.features.mcp;

import com.github.victools.jsonschema.generator.CustomDefinition;
import com.github.victools.jsonschema.generator.SchemaGeneratorConfigBuilder;
import io.quarkiverse.mcp.server.runtime.SchemaGeneratorConfigCustomizer;
import jakarta.inject.Singleton;

/** Lists a choice by its wire values ({@code block-quote}), not by its Java constant names. */
@Singleton
public class McpEnumSchema implements SchemaGeneratorConfigCustomizer {
  @Override
  public void customize(SchemaGeneratorConfigBuilder builder) {
    // A definition of our own, because it is asked before the generator's handling of enums.
    builder
        .forTypesInGeneral()
        .withCustomDefinitionProvider(
            (type, context) -> {
              Class<?> choices = type.getErasedType();
              if (!choices.isEnum() || !ToolChoices.WireValue.class.isAssignableFrom(choices)) {
                return null;
              }
              var schema = context.getGeneratorConfig().createObjectNode().put("type", "string");
              var values = schema.putArray("enum");
              for (Object constant : choices.getEnumConstants()) {
                values.add(((ToolChoices.WireValue) constant).value());
              }
              return new CustomDefinition(schema);
            });
  }
}
