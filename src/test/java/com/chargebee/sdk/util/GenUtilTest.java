package com.chargebee.sdk.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.chargebee.GenUtil;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import org.junit.jupiter.api.Test;

class GenUtilTest {
  @Test
  void testGetVarName() {
    assertEquals("johnDoe", GenUtil.getVarName("john", "doe"));
  }

  @Test
  void testToClazName() {
    assertEquals("JohnDoe", GenUtil.toClazName("john", "doe"));
  }

  @Test
  void testToCamelCase() {
    assertEquals("JohnDoe", GenUtil.toCamelCase("john", "doe"));
  }

  @Test
  void testToUnderScores() {
    assertEquals("john_doe", GenUtil.toUnderScores("johnDoe"));
  }

  @Test
  void testPluralize() {
    assertEquals("kites", GenUtil.pluralize("kite"));
  }

  @Test
  void hasAdditionalPropertiesIsFalseWhenAbsent() {
    assertFalse(GenUtil.hasAdditionalProperties(new ObjectSchema()));
  }

  @Test
  void hasAdditionalPropertiesFollowsBooleanValue() {
    assertTrue(GenUtil.hasAdditionalProperties(new ObjectSchema().additionalProperties(true)));
    assertFalse(GenUtil.hasAdditionalProperties(new ObjectSchema().additionalProperties(false)));
  }

  @Test
  void hasAdditionalPropertiesFollowsBooleanSchemaValue() {
    // How the parser represents `additionalProperties: true|false` in an OpenAPI 3.1 spec.
    assertTrue(
        GenUtil.hasAdditionalProperties(
            new ObjectSchema().additionalProperties(new Schema<>().booleanSchemaValue(true))));
    assertFalse(
        GenUtil.hasAdditionalProperties(
            new ObjectSchema().additionalProperties(new Schema<>().booleanSchemaValue(false))));
  }

  @Test
  void hasAdditionalPropertiesIsTrueForSchemaWithoutBooleanValue() {
    // e.g. `additionalProperties: {"example": null}` or `{"type": "string"}`: previously an NPE.
    Schema<?> exampleOnly = new Schema<>();
    exampleOnly.setExample(null);
    assertTrue(
        GenUtil.hasAdditionalProperties(new ObjectSchema().additionalProperties(exampleOnly)));
    assertTrue(
        GenUtil.hasAdditionalProperties(
            new ObjectSchema().additionalProperties(new StringSchema())));
    assertTrue(
        GenUtil.hasAdditionalProperties(
            new ObjectSchema().additionalProperties(new ObjectSchema())));
  }
}
