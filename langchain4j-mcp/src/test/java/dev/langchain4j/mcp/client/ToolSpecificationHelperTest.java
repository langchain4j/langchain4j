package dev.langchain4j.mcp.client;

import static dev.langchain4j.mcp.client.McpToolMetadataKeys.DESTRUCTIVE_HINT;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.ICONS;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.IDEMPOTENT_HINT;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.INPUT_SCHEMA;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.MCP_PARAM_HEADERS;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.OPEN_WORLD_HINT;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.OUTPUT_SCHEMA;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.READ_ONLY_HINT;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.TITLE;
import static dev.langchain4j.mcp.client.McpToolMetadataKeys.TITLE_ANNOTATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.internal.JsonSchemaElementUtils;
import dev.langchain4j.mcp.client.transport.McpJson;
import dev.langchain4j.model.chat.request.json.JsonAnyOfSchema;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNullSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonReferenceSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ToolSpecificationHelperTest {

    @Test
    void toolWithSimpleParams() throws JsonProcessingException {
        String text =
                // language=json
                """
                [ {
                      "name" : "operation",
                      "description" : "Super operation",
                      "inputSchema" : {
                        "type" : "object",
                        "properties" : {
                          "stringParameter" : {
                            "type" : "string",
                            "description" : "Message to echo"
                          },
                          "enumParameter" : {
                            "type" : "string",
                            "description" : "The protocol to use",
                            "enum": [
                                "http",
                                "https"
                            ]
                          },
                          "numberParameter": {
                            "type": "number",
                            "description": "A number"
                          },
                          "integerParameter": {
                            "type": "integer",
                            "description": "An integer"
                          },
                          "booleanParameter": {
                            "type": "boolean",
                            "description": "A boolean"
                          },
                          "arrayParameter": {
                              "type": "array",
                              "description": "An array of strings",
                              "items": {
                                "type": "string"
                              }
                          }
                        },
                        "required" : [ "stringParameter" ],
                        "additionalProperties" : false,
                        "$schema" : "http://json-schema.org/draft-07/schema#"
                      }
                    } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications).hasSize(1);
        ToolSpecification toolSpecification = toolSpecifications.get(0);
        assertThat(toolSpecification.name()).isEqualTo("operation");
        assertThat(toolSpecification.description()).isEqualTo("Super operation");

        // validate parameters
        JsonObjectSchema parameters = toolSpecification.parameters();
        assertThat(parameters.properties()).hasSize(6);
        assertThat(parameters.required()).hasSize(1);
        assertThat(parameters.required().get(0)).isEqualTo("stringParameter");

        JsonStringSchema messageParameter =
                (JsonStringSchema) parameters.properties().get("stringParameter");
        assertThat(messageParameter.description()).isEqualTo("Message to echo");

        JsonEnumSchema enumParameter = (JsonEnumSchema) parameters.properties().get("enumParameter");
        assertThat(enumParameter.description()).isEqualTo("The protocol to use");
        assertThat(enumParameter.enumValues()).containsExactly("http", "https");

        JsonNumberSchema numberParameter =
                (JsonNumberSchema) parameters.properties().get("numberParameter");
        assertThat(numberParameter.description()).isEqualTo("A number");

        JsonIntegerSchema integerParameter =
                (JsonIntegerSchema) parameters.properties().get("integerParameter");
        assertThat(integerParameter.description()).isEqualTo("An integer");

        JsonBooleanSchema booleanParameter =
                (JsonBooleanSchema) parameters.properties().get("booleanParameter");
        assertThat(booleanParameter.description()).isEqualTo("A boolean");

        JsonArraySchema arrayParameter =
                (JsonArraySchema) parameters.properties().get("arrayParameter");
        assertThat(arrayParameter.description()).isEqualTo("An array of strings");
    }

    @Test
    void toolWithObjectParam() throws JsonProcessingException {
        String text =
                // language=json
                """
                [
                  {
                    "name": "operation",
                    "description": "Super operation",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "complexParameter": {
                          "type": "object",
                          "description": "A complex parameter",
                          "properties": {
                            "nestedString": {
                              "type": "string",
                              "description": "A nested string"
                            },
                            "nestedNumber": {
                              "type": "number",
                              "description": "A nested number"
                            }
                          }
                        }
                      },
                      "additionalProperties": false
                    }
                  }
                ]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications).hasSize(1);
        ToolSpecification toolSpecification = toolSpecifications.get(0);
        assertThat(toolSpecification.name()).isEqualTo("operation");
        assertThat(toolSpecification.description()).isEqualTo("Super operation");

        // validate parameters
        JsonObjectSchema parameters = toolSpecification.parameters();
        assertThat(parameters.properties()).hasSize(1);

        JsonObjectSchema complexParameter =
                (JsonObjectSchema) parameters.properties().get("complexParameter");
        assertThat(complexParameter.description()).isEqualTo("A complex parameter");
        assertThat(complexParameter.properties()).hasSize(2);

        JsonStringSchema nestedStringParameter =
                (JsonStringSchema) complexParameter.properties().get("nestedString");
        assertThat(nestedStringParameter.description()).isEqualTo("A nested string");

        JsonNumberSchema nestedNumberParameter =
                (JsonNumberSchema) complexParameter.properties().get("nestedNumber");
        assertThat(nestedNumberParameter.description()).isEqualTo("A nested number");
    }

    @Test
    void toolWithNoParams() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name" : "getTinyImage",
                    "description" : "Returns the MCP_TINY_IMAGE",
                    "inputSchema" : {
                        "type" : "object",
                        "properties" : { },
                        "additionalProperties" : false,
                        "$schema" : "http://json-schema.org/draft-07/schema#"
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications).hasSize(1);
        ToolSpecification toolSpecification = toolSpecifications.get(0);
        assertThat(toolSpecification.name()).isEqualTo("getTinyImage");
        assertThat(toolSpecification.description()).isEqualTo("Returns the MCP_TINY_IMAGE");
        JsonObjectSchema parameters = toolSpecification.parameters();
        assertThat(parameters.properties()).isEmpty();
    }

    @Test
    void arrayWithMultipleAllowedTypes() throws JsonProcessingException {
        String text = """
                        [{
                          "name": "query",
                          "description": "Execute a SELECT query",
                          "inputSchema": {
                            "type": "object",
                            "properties": {
                              "sql": {
                                "type": "string",
                                "description": "SQL SELECT query"
                              },
                              "params": {
                                "type": "array",
                                "items": {
                                  "type": [
                                    "string",
                                    "number",
                                    "boolean",
                                    "null",
                                    "integer"
                                  ]
                                },
                                "description": "Query parameters (optional)"
                              }
                            },
                            "required": [
                              "sql"
                            ]
                          }
                        }]
                        """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications).hasSize(1);
        ToolSpecification toolSpecification = toolSpecifications.get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();
        JsonArraySchema params = (JsonArraySchema) parameters.properties().get("params");
        assertThat(params.description()).isEqualTo("Query parameters (optional)");
        assertThat(params.items()).isInstanceOf(JsonAnyOfSchema.class);
        JsonAnyOfSchema anyOf = (JsonAnyOfSchema) params.items();
        assertThat(anyOf.anyOf().get(0)).isInstanceOf(JsonStringSchema.class);
        assertThat(anyOf.anyOf().get(1)).isInstanceOf(JsonNumberSchema.class);
        assertThat(anyOf.anyOf().get(2)).isInstanceOf(JsonBooleanSchema.class);
        assertThat(anyOf.anyOf().get(3)).isInstanceOf(JsonNullSchema.class);
        assertThat(anyOf.anyOf().get(4)).isInstanceOf(JsonIntegerSchema.class);
    }

    @Test
    void arrayTypePreservesDescription() throws JsonProcessingException {
        // A property whose "type" is a union array (like ["string", "null"]) goes through the
        // type-array branch of jsonNodeToJsonSchemaElement, which builds a JsonAnyOfSchema.
        // The node's own "description" must be carried onto that anyOf schema, just like the
        // dedicated anyOf branch does. Otherwise LLMs lose the parameter's purpose entirely.
        String text = """
                [{
                  "name": "query",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "status": {
                        "type": ["string", "null"],
                        "description": "Filter by status (nullable)"
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        JsonObjectSchema parameters = toolSpecifications.get(0).parameters();
        JsonAnyOfSchema status = (JsonAnyOfSchema) parameters.properties().get("status");
        assertThat(status.description()).isEqualTo("Filter by status (nullable)");
    }

    @Test
    void arrayTypeKeepsTheKeywordsOfEachType() throws JsonProcessingException {
        // The Go and Rust MCP SDKs generate a type array with "null" for slices, pointers and
        // Option<Vec<T>>. Each listed type keeps the keywords that apply to it, as a single type does.
        String text = """
                [{
                  "name": "write_files",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "files": {
                        "type": ["null", "array"],
                        "description": "Files to write",
                        "items": {
                          "type": "object",
                          "properties": {
                            "path": {"type": "string"},
                            "content": {"type": "string"}
                          },
                          "required": ["path", "content"],
                          "additionalProperties": false
                        }
                      },
                      "options": {
                        "type": ["null", "object"],
                        "properties": {
                          "overwrite": {"type": "boolean"}
                        },
                        "required": ["overwrite"],
                        "additionalProperties": false
                      },
                      "order": {
                        "type": ["string", "null"],
                        "enum": ["asc", "desc", null]
                      },
                      "nothing": {
                        "type": ["string", "null"],
                        "enum": [null]
                      },
                      "mode": {
                        "type": ["string", "boolean"],
                        "enum": ["auto", true, false]
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        Map<String, JsonSchemaElement> properties =
                toolSpecifications.get(0).parameters().properties();

        JsonAnyOfSchema files = (JsonAnyOfSchema) properties.get("files");
        assertThat(files.description()).isEqualTo("Files to write");
        assertThat(files.anyOf())
                .containsExactly(
                        new JsonNullSchema(),
                        JsonArraySchema.builder()
                                .items(JsonObjectSchema.builder()
                                        .addStringProperty("path")
                                        .addStringProperty("content")
                                        .required("path", "content")
                                        .additionalProperties(false)
                                        .build())
                                .build());

        JsonAnyOfSchema options = (JsonAnyOfSchema) properties.get("options");
        assertThat(options.anyOf())
                .containsExactly(
                        new JsonNullSchema(),
                        JsonObjectSchema.builder()
                                .addBooleanProperty("overwrite")
                                .required("overwrite")
                                .additionalProperties(false)
                                .build());

        JsonAnyOfSchema order = (JsonAnyOfSchema) properties.get("order");
        assertThat(order.anyOf())
                .containsExactly(
                        JsonEnumSchema.builder().enumValues("asc", "desc").build(), new JsonNullSchema());

        // the enum allows only null, so the string type is left out
        JsonAnyOfSchema nothing = (JsonAnyOfSchema) properties.get("nothing");
        assertThat(nothing.anyOf()).containsExactly(new JsonNullSchema());

        JsonAnyOfSchema mode = (JsonAnyOfSchema) properties.get("mode");
        assertThat(mode.anyOf())
                .containsExactly(
                        JsonEnumSchema.builder().enumValues("auto").build(),
                        JsonBooleanSchema.builder()
                                .enumValues(List.of(true, false))
                                .build());
    }

    @Test
    void arrayTypeKeepsTheEnumValuesOfEachType() throws JsonProcessingException {
        // With a type array, "enum" lists the allowed values of all the types: each type keeps its own values.
        String text = """
                [{
                  "name": "schedule",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "priority": {
                        "type": ["integer", "null"],
                        "enum": [1, 2, 3, null]
                      },
                      "ratio": {
                        "type": ["number", "string"],
                        "enum": [0.25, 0.5, "auto"]
                      },
                      "limit": {
                        "type": ["integer", "string"],
                        "enum": ["all"]
                      },
                      "id": {
                        "type": ["integer", "null"],
                        "enum": [1, 9223372036854775808, null]
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        Map<String, JsonSchemaElement> properties =
                toolSpecifications.get(0).parameters().properties();

        assertThat(((JsonAnyOfSchema) properties.get("priority")).anyOf())
                .containsExactly(
                        JsonIntegerSchema.builder().enumValues(List.of(1, 2, 3)).build(), new JsonNullSchema());
        assertThat(((JsonAnyOfSchema) properties.get("ratio")).anyOf())
                .containsExactly(
                        JsonNumberSchema.builder()
                                .enumValues(List.of(0.25, 0.5))
                                .build(),
                        JsonEnumSchema.builder().enumValues("auto").build());
        // no integer value is listed: the enum allows only "all", so the integer type is left out
        assertThat(((JsonAnyOfSchema) properties.get("limit")).anyOf())
                .containsExactly(JsonEnumSchema.builder().enumValues("all").build());
        // a value beyond the range of long: the enum is omitted, as for a single type, rather than narrowed to [1]
        assertThat(((JsonAnyOfSchema) properties.get("id")).anyOf())
                .containsExactly(JsonIntegerSchema.builder().build(), new JsonNullSchema());
    }

    @Test
    void arrayTypeLeavesOutTheTypesThatTheEnumDoesNotList() throws JsonProcessingException {
        String text = """
                [{
                  "name": "schedule",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "order": {
                        "type": ["string", "null"],
                        "enum": ["asc", "desc"]
                      },
                      "step": {
                        "type": ["integer", "number"],
                        "enum": [1, 2.0, 2.5]
                      },
                      "unmatched": {
                        "type": ["integer", "null"],
                        "enum": ["x"]
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        Map<String, JsonSchemaElement> properties =
                toolSpecifications.get(0).parameters().properties();

        assertThat(((JsonAnyOfSchema) properties.get("order")).anyOf())
                .containsExactly(JsonEnumSchema.builder().enumValues("asc", "desc").build());
        assertThat(((JsonAnyOfSchema) properties.get("step")).anyOf())
                .containsExactly(
                        JsonIntegerSchema.builder().enumValues(List.of(1, 2)).build(),
                        JsonNumberSchema.builder()
                                .enumValues(List.of(1, 2.0, 2.5))
                                .build());
        // the enum matches none of the types: all the types are kept, without an enum
        assertThat(((JsonAnyOfSchema) properties.get("unmatched")).anyOf())
                .containsExactly(JsonIntegerSchema.builder().build(), new JsonNullSchema());
    }

    @Test
    void arrayTypeItemsCanReferenceADefinition() throws JsonProcessingException {
        String text = """
                [{
                  "name": "write_files",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "files": {
                        "type": ["null", "array"],
                        "items": {"$ref": "#/$defs/File"}
                      }
                    },
                    "$defs": {
                      "File": {
                        "type": "object",
                        "properties": {"path": {"type": "string"}}
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        JsonObjectSchema parameters =
                ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json).get(0).parameters();

        assertThat(((JsonAnyOfSchema) parameters.properties().get("files")).anyOf())
                .containsExactly(
                        new JsonNullSchema(),
                        JsonArraySchema.builder()
                                .items(JsonReferenceSchema.builder()
                                        .reference("File")
                                        .build())
                                .build());
        assertThat(parameters.definitions()).containsOnlyKeys("File");
    }

    @Test
    void repeatedTypesAreConvertedOnce() throws JsonProcessingException {
        String text = """
                [{
                  "name": "query",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "status": {"type": ["string", "string", "null"]}
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);

        assertThat(((JsonAnyOfSchema) toolSpecifications.get(0).parameters().properties().get("status")).anyOf())
                .containsExactly(JsonStringSchema.builder().build(), new JsonNullSchema());
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void repeatedTypesDoNotConvertNestedPropertiesAgain() {
        // converting the properties once for each repeat of "object" would take 2^25 conversions
        String schema = "{\"type\": \"string\"}";
        for (int i = 0; i < 25; i++) {
            schema = "{\"type\": [\"object\", \"object\"], \"properties\": {\"p\": " + schema + "}}";
        }
        String tools = toolListJson(tool("nested", "{\"type\": \"object\", \"properties\": {\"p\": " + schema + "}}"));

        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(tools)))
                .extracting(ToolSpecification::name)
                .containsExactly("nested");
    }

    @Test
    void arrayItemsThatAcceptAnyValueStayUnset() throws JsonProcessingException {
        // {} and true accept any item; the Go SDK generates the former for []any,
        // schemars the latter for Vec<serde_json::Value>.
        String text = """
                [{
                  "name": "query",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "goParams": {"type": ["null", "array"], "items": {}},
                      "rustParams": {"type": ["array", "null"], "items": true}
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        Map<String, JsonSchemaElement> properties =
                toolSpecifications.get(0).parameters().properties();

        assertThat(((JsonAnyOfSchema) properties.get("goParams")).anyOf())
                .containsExactly(new JsonNullSchema(), JsonArraySchema.builder().build());
        assertThat(((JsonAnyOfSchema) properties.get("rustParams")).anyOf())
                .containsExactly(JsonArraySchema.builder().build(), new JsonNullSchema());
    }

    @Test
    void stringEnumWithNullKeepsItsStringValues() throws JsonProcessingException {
        String text = """
                [{
                  "name": "query",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "mode": {
                        "type": "string",
                        "enum": ["fast", "slow", null]
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications.get(0).parameters().properties().get("mode"))
                .isEqualTo(JsonEnumSchema.builder().enumValues("fast", "slow").build());
    }

    @Test
    void stringEnumIgnoresValuesThatAreNotStrings() throws JsonProcessingException {
        String text = """
                [{
                  "name": "query",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "mode": {
                        "type": "string",
                        "enum": ["fast", 1, true]
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications.get(0).parameters().properties().get("mode"))
                .isEqualTo(JsonEnumSchema.builder().enumValues("fast").build());
    }

    @Test
    void arrayTypeWithUnknownTypeNameIsRejected() throws JsonProcessingException {
        String text = """
                [{
                  "name": "query",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "status": {
                        "type": ["string", "date"]
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        assertThatThrownBy(() -> ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unknown element type: date");
    }

    @Test
    void arrayTypeWithNonStringEntryIsRejected() throws JsonProcessingException {
        String text = """
                [{
                  "name": "query",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "status": {
                        "type": ["string", 1]
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        assertThatThrownBy(() -> ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json))
                .isExactlyInstanceOf(IllegalArgumentException.class)
                .hasMessage("1 is not a string");
    }

    @Test
    void objectSchemaWithSchemaTypedAdditionalPropertiesAllowsExtraProperties() throws JsonProcessingException {
        // "additionalProperties" may be a schema object (common in real MCP schemas) to say "extra
        // properties are allowed, each matching this schema". JsonObjectSchema only models it as a
        // boolean, so this must map to "allowed" (true) rather than being collapsed to false, which
        // would wrongly tell the model to reject any extra property.
        String text = """
                [{
                  "name": "query",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "filters": {
                        "type": "object",
                        "additionalProperties": {"type": "string"}
                      }
                    }
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        JsonObjectSchema filters = (JsonObjectSchema)
                toolSpecifications.get(0).parameters().properties().get("filters");
        assertThat(filters.additionalProperties()).isEqualTo(true);
    }

    @Test
    void arrayWithAnyOf() throws JsonProcessingException {
        // trimmed version of the tool from @modelcontextprotocol/server-github
        String text =
                // language=json
                """
                [{
                    "name": "create_pull_request_review",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "comments": {
                          "type": "array",
                          "items": {
                            "anyOf": [
                              {
                                "type": "object",
                                "properties": {
                                  "path": {
                                    "type": "string",
                                    "description": "The relative path to the file being commented on"
                                  },
                                  "position": {
                                    "type": "number",
                                    "description": "The position in the diff where you want to add a review comment"
                                  },
                                  "body": {
                                    "type": "string",
                                    "description": "Text of the review comment"
                                  }
                                },
                                "required": [
                                  "path",
                                  "position",
                                  "body"
                                ],
                                "additionalProperties": false
                              },
                              {
                                "type": "object",
                                "properties": {
                                  "path": {
                                    "type": "string",
                                    "description": "The relative path to the file being commented on"
                                  },
                                  "line": {
                                    "type": "number",
                                    "description": "The line number in the file where you want to add a review comment"
                                  },
                                  "body": {
                                    "type": "string",
                                    "description": "Text of the review comment"
                                  }
                                },
                                "required": [
                                  "path",
                                  "line",
                                  "body"
                                ],
                                "additionalProperties": false
                              }
                            ]
                          },
                          "description": "Comments to post as part of the review (specify either position or line, not both)"
                        }
                      },
                      "additionalProperties": false,
                      "$schema": "http://json-schema.org/draft-07/schema#"
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);

        assertThat(toolSpecifications).hasSize(1);
        ToolSpecification toolSpecification = toolSpecifications.get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();
        JsonArraySchema comments = (JsonArraySchema) parameters.properties().get("comments");
        assertThat(comments.items()).isInstanceOf(JsonAnyOfSchema.class);
        JsonAnyOfSchema anyOf = (JsonAnyOfSchema) comments.items();
        assertThat(anyOf.anyOf()).hasSize(2);

        JsonSchemaElement option1 = anyOf.anyOf().get(0);
        assertThat(option1).isInstanceOf(JsonObjectSchema.class);
        assertThat(((JsonObjectSchema) option1).properties()).containsOnlyKeys("path", "position", "body");

        JsonSchemaElement option2 = anyOf.anyOf().get(1);
        assertThat(option2).isInstanceOf(JsonObjectSchema.class);
        assertThat(((JsonObjectSchema) option2).properties()).containsOnlyKeys("path", "line", "body");
    }

    @Test
    void toolWithAnyOfAlongsideObjectTypeAtRoot() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "fetch_artifacts",
                    "description": "Fetch build artifacts",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "version": {
                          "type": "string",
                          "description": "Version identifier. Provide this, run_url, or both."
                        },
                        "run_url": {
                          "type": "string",
                          "description": "Execution run URL. Provide this, version, or both."
                        },
                        "filter": {
                          "type": "string",
                          "description": "Comma-separated list of names to fetch."
                        },
                        "signed": {
                          "type": "boolean",
                          "description": "If true, returns signed URLs."
                        }
                      },
                      "anyOf": [
                        { "required": ["version"] },
                        { "required": ["run_url"] }
                      ]
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);

        assertThat(toolSpecifications).hasSize(1);
        ToolSpecification toolSpecification = toolSpecifications.get(0);
        assertThat(toolSpecification.name()).isEqualTo("fetch_artifacts");
        JsonObjectSchema parameters = toolSpecification.parameters();
        assertThat(parameters.properties()).containsOnlyKeys("version", "run_url", "filter", "signed");
        assertThat(parameters.properties().get("version")).isInstanceOf(JsonStringSchema.class);
        assertThat(parameters.properties().get("signed")).isInstanceOf(JsonBooleanSchema.class);
    }

    @Test
    void toolWithAnyOfAlongsideObjectTypeAndPropertiesInBranches() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "fetch_by_key",
                    "inputSchema": {
                      "type": "object",
                      "anyOf": [
                        {
                          "properties": { "version": { "type": "string" } },
                          "required": ["version"]
                        },
                        {
                          "properties": { "run_url": { "type": "string" } },
                          "required": ["run_url"]
                        }
                      ]
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);

        assertThat(toolSpecifications).hasSize(1);
        assertThat(toolSpecifications.get(0).parameters()).isInstanceOf(JsonObjectSchema.class);
    }

    @Test
    void nullTypeName() throws JsonProcessingException {
        // the 'value' parameter has an empty definition, so it can be anything
        String text = """
                [{
                   "name": "set_config_value",
                   "description": "Set a specific configuration value by key",
                   "inputSchema": {
                     "type": "object",
                     "properties": {
                       "key": {
                         "type": "string"
                       },
                       "value": {}
                     },
                     "required": [
                       "key"
                     ],
                     "additionalProperties": false,
                     "$schema": "http://json-schema.org/draft-07/schema#"
                   }
                 }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications.get(0).parameters().properties().get("value"))
                .isInstanceOf(JsonObjectSchema.class);
    }

    @Test
    void nullType() throws JsonProcessingException {
        // the 'type' parameter is "null" and so most not be present
        // trimmed version from Atalassian's MCP server
        String text = """
                [{
                  "name": "createCompassCustomFieldDefinition",
                  "description": "Create a new Compass custom field definition",
                  "inputSchema": {
                    "type": "object",
                    "properties": {
                      "cloudId": {
                        "type": "string",
                        "description": "Unique identifier for an Atlassian Cloud instance in the form of a UUID. Can also be a site URL. If not working, use the 'getAccessibleAtlassianResources' tool to find accessible Cloud IDs."
                      },
                      "fieldSelections": {
                        "anyOf": [
                          {
                            "type": "object",
                            "additionalProperties": {
                              "type": "null"
                            },
                            "description": "An list of options for the custom field definition, expressed as maps. The keys should be the options, and the values should all be null. Only used for SingleSelect and MultiSelect custom field definitions."
                          },
                          {
                            "type": "null"
                          }
                        ],
                        "description": "An list of options for the custom field definition, expressed as maps. The keys should be the options, and the values should all be null. Only used for SingleSelect and MultiSelect custom field definitions."
                      }
                    },
                    "required": [
                      "cloudId"
                    ],
                    "additionalProperties": false,
                    "$schema": "http://json-schema.org/draft-07/schema#"
                  }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications.get(0).parameters().properties().get("fieldSelections"))
                .isInstanceOf(JsonAnyOfSchema.class);
        JsonAnyOfSchema jsAny = (JsonAnyOfSchema)
                toolSpecifications.get(0).parameters().properties().get("fieldSelections");
        assertThat(jsAny.description())
                .isEqualTo(
                        "An list of options for the custom field definition, expressed as maps. "
                                + "The keys should be the options, and the values should all be null. Only used for SingleSelect and MultiSelect custom field definitions.");
        assertThat(jsAny.anyOf()).hasSize(2);
        assertThat(jsAny.anyOf().get(0)).isInstanceOf(JsonObjectSchema.class);
        assertThat(jsAny.anyOf().get(1)).isInstanceOf(JsonNullSchema.class);
    }

    @Test
    void arrayWithoutSpecifiedType() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "something",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "arrayparam": {
                          "type": "array",
                          "description": "An array of whatever you like"
                        }
                      },
                      "additionalProperties": false,
                      "$schema": "http://json-schema.org/draft-07/schema#"
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);

        assertThat(toolSpecifications).hasSize(1);
        JsonSchemaElement parameter =
                toolSpecifications.get(0).parameters().properties().get("arrayparam");
        assertThat(parameter).isInstanceOf(JsonArraySchema.class);
        assertThat(((JsonArraySchema) parameter).items()).isNull();
    }

    @Test
    void toolWithAnnotations() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "something",
                    "inputSchema": {
                    },
                    "annotations": {
                      "destructiveHint": true,
                      "idempotentHint": false,
                      "openWorldHint": true,
                      "readOnlyHint": false,
                      "title": "A tool with annotations"
                    },
                    "title": "A title in the root tool object"
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        Map<String, Object> metadata = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0)
                .metadata();
        assertThat(metadata.get(TITLE_ANNOTATION)).isEqualTo("A tool with annotations");
        assertThat(metadata.get(TITLE)).isEqualTo("A title in the root tool object");
        assertThat(metadata.get(READ_ONLY_HINT)).isEqualTo(false);
        assertThat(metadata.get(DESTRUCTIVE_HINT)).isEqualTo(true);
        assertThat(metadata.get(IDEMPOTENT_HINT)).isEqualTo(false);
        assertThat(metadata.get(OPEN_WORLD_HINT)).isEqualTo(true);
    }

    @Test
    void toolWithOutputSchema() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "get_weather",
                    "description": "Get the weather for a location",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "location": { "type": "string" }
                      },
                      "required": ["location"]
                    },
                    "outputSchema": {
                      "type": "object",
                      "properties": {
                        "temperature": {
                          "type": "number",
                          "description": "Temperature in Celsius"
                        },
                        "conditions": {
                          "type": "string"
                        }
                      },
                      "required": ["temperature", "conditions"]
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        Map<String, Object> metadata = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0)
                .metadata();

        assertThat(metadata.get(OUTPUT_SCHEMA)).isInstanceOf(Map.class);
        Map<String, Object> outputSchema = (Map<String, Object>) metadata.get(OUTPUT_SCHEMA);
        assertThat(outputSchema.get("type")).isEqualTo("object");
        assertThat(outputSchema.get("required")).isEqualTo(List.of("temperature", "conditions"));
        assertThat(outputSchema.get("properties")).isInstanceOf(Map.class);
        Map<String, Object> properties = (Map<String, Object>) outputSchema.get("properties");
        assertThat(properties).containsOnlyKeys("temperature", "conditions");
    }

    @Test
    void toolWithIcons() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "get_weather",
                    "inputSchema": {
                    },
                    "icons": [
                      {
                        "src": "https://example.org/weather.png",
                        "mimeType": "image/png",
                        "sizes": ["64x64"],
                        "theme": "dark"
                      }
                    ]
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        Map<String, Object> metadata = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0)
                .metadata();

        assertThat(metadata.get(ICONS))
                .isEqualTo(List.of(new McpIcon(
                        "image/png", List.of("64x64"), "https://example.org/weather.png", McpIconTheme.DARK)));
    }

    @Test
    void toolWithoutOutputSchema() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "noop",
                    "inputSchema": {}
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        Map<String, Object> metadata = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0)
                .metadata();

        assertThat(metadata).doesNotContainKey(OUTPUT_SCHEMA);
    }

    @Test
    void toolKeepsRawInputSchema() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "lookup",
                    "description": "Look up an entity by id",
                    "inputSchema": {
                      "$defs": {
                        "identifier": {
                          "type": "string",
                          "pattern": "^[a-z][a-z0-9_-]*$"
                        }
                      },
                      "type": "object",
                      "properties": {
                        "id": { "$ref": "#/$defs/identifier" }
                      },
                      "required": ["id"],
                      "unevaluatedProperties": false
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        Map<String, Object> metadata = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0)
                .metadata();

        assertThat(metadata.get(INPUT_SCHEMA)).isInstanceOf(Map.class);
        Map<String, Object> inputSchema = (Map<String, Object>) metadata.get(INPUT_SCHEMA);
        assertThat(inputSchema)
                .containsEntry("required", List.of("id"))
                .containsEntry("unevaluatedProperties", false)
                .containsKey("$defs");
        assertThat(inputSchema.get("properties")).isInstanceOf(Map.class);
        Map<String, Object> properties = (Map<String, Object>) inputSchema.get("properties");
        assertThat(properties).containsOnlyKeys("id");
    }

    @Test
    void toolWithoutInputSchemaHasNoInputSchemaMetadata() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "noop"
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        Map<String, Object> metadata = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0)
                .metadata();

        assertThat(metadata).doesNotContainKey(INPUT_SCHEMA);
    }

    @Test
    void toolWithMetadata() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "something",
                    "inputSchema": {
                    },
                    "_meta": {
                      "example.org/array": [1, 2, 3],
                      "example.org/string": "hello",
                      "complex": {
                        "a": true
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        Map<String, Object> metadata = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0)
                .metadata();

        assertThat(metadata.get("example.org/array")).isEqualTo(List.of(1, 2, 3));
        assertThat(metadata.get("example.org/string")).isEqualTo("hello");
        assertThat(metadata.get("complex")).isInstanceOf(Map.class);
        Map<String, Object> complex = (Map<String, Object>) metadata.get("complex");
        assertThat(complex.get("a")).isEqualTo(true);
    }

    @Test
    void toolWithRefAndDefs() throws JsonProcessingException {
        // a tool whose inputSchema uses $defs and $ref for a recursive/shared type
        String text =
                // language=json
                """
                [{
                    "name": "create_node",
                    "description": "Creates a tree node",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "node": {
                          "$ref": "#/$defs/TreeNode"
                        }
                      },
                      "required": ["node"],
                      "$defs": {
                        "TreeNode": {
                          "type": "object",
                          "properties": {
                            "value": {
                              "type": "string",
                              "description": "Node value"
                            },
                            "children": {
                              "type": "array",
                              "items": {
                                "$ref": "#/$defs/TreeNode"
                              }
                            }
                          },
                          "required": ["value"]
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications).hasSize(1);
        ToolSpecification toolSpecification = toolSpecifications.get(0);
        assertThat(toolSpecification.name()).isEqualTo("create_node");

        JsonObjectSchema parameters = toolSpecification.parameters();

        // the "node" property should be a reference
        JsonSchemaElement nodeParam = parameters.properties().get("node");
        assertThat(nodeParam).isInstanceOf(JsonReferenceSchema.class);
        assertThat(((JsonReferenceSchema) nodeParam).reference()).isEqualTo("TreeNode");

        // $defs should be parsed into definitions
        assertThat(parameters.definitions()).isNotNull();
        assertThat(parameters.definitions()).containsKey("TreeNode");
        JsonObjectSchema treeNodeDef =
                (JsonObjectSchema) parameters.definitions().get("TreeNode");
        assertThat(treeNodeDef.properties()).containsOnlyKeys("value", "children");

        // the "children" items should also be a reference
        JsonArraySchema children = (JsonArraySchema) treeNodeDef.properties().get("children");
        assertThat(children.items()).isInstanceOf(JsonReferenceSchema.class);
        assertThat(((JsonReferenceSchema) children.items()).reference()).isEqualTo("TreeNode");
    }

    @Test
    void toolWithDraft07Definitions() throws JsonProcessingException {
        // uses "definitions" (draft-07) instead of "$defs" (draft 2019-09+)
        String text =
                // language=json
                """
                [{
                    "name": "send_message",
                    "description": "Sends a message",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "recipient": {
                          "$ref": "#/definitions/Contact"
                        }
                      },
                      "definitions": {
                        "Contact": {
                          "type": "object",
                          "properties": {
                            "name": {
                              "type": "string"
                            },
                            "email": {
                              "type": "string"
                            }
                          },
                          "required": ["name", "email"]
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications).hasSize(1);

        JsonObjectSchema parameters = toolSpecifications.get(0).parameters();

        // the "recipient" property should be a reference
        JsonSchemaElement recipientParam = parameters.properties().get("recipient");
        assertThat(recipientParam).isInstanceOf(JsonReferenceSchema.class);
        assertThat(((JsonReferenceSchema) recipientParam).reference()).isEqualTo("Contact");

        // definitions should be parsed
        assertThat(parameters.definitions()).containsKey("Contact");
        JsonObjectSchema contactDef =
                (JsonObjectSchema) parameters.definitions().get("Contact");
        assertThat(contactDef.properties()).containsOnlyKeys("name", "email");
        assertThat(contactDef.required()).containsExactly("name", "email");
    }

    @Test
    void toolWithRefInAnyOf() throws JsonProcessingException {
        // $ref used inside an anyOf
        String text =
                // language=json
                """
                [{
                    "name": "process",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "input": {
                          "anyOf": [
                            { "$ref": "#/$defs/TextInput" },
                            { "type": "string" }
                          ],
                          "description": "The input to process"
                        }
                      },
                      "$defs": {
                        "TextInput": {
                          "type": "object",
                          "properties": {
                            "text": { "type": "string" },
                            "language": { "type": "string" }
                          }
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(toolSpecifications).hasSize(1);

        JsonObjectSchema parameters = toolSpecifications.get(0).parameters();

        // the "input" property should be anyOf with a $ref and a string
        JsonSchemaElement inputParam = parameters.properties().get("input");
        assertThat(inputParam).isInstanceOf(JsonAnyOfSchema.class);
        JsonAnyOfSchema anyOf = (JsonAnyOfSchema) inputParam;
        assertThat(anyOf.anyOf()).hasSize(2);
        assertThat(anyOf.anyOf().get(0)).isInstanceOf(JsonReferenceSchema.class);
        assertThat(((JsonReferenceSchema) anyOf.anyOf().get(0)).reference()).isEqualTo("TextInput");
        assertThat(anyOf.anyOf().get(1)).isInstanceOf(JsonStringSchema.class);

        // $defs should be parsed into definitions
        assertThat(parameters.definitions()).containsKey("TextInput");
        JsonObjectSchema textInputDef =
                (JsonObjectSchema) parameters.definitions().get("TextInput");
        assertThat(textInputDef.properties()).containsOnlyKeys("text", "language");
    }

    @Test
    void toolWithNonDefsRefIsNotTreatedAsReference() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "send-chat-message",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "chatId": { "type": "string" },
                        "body": {
                          "type": "object",
                          "properties": {
                            "from": {
                              "type": "object",
                              "properties": {
                                "application": { "$ref": "#/properties/body/properties/from/properties/application" }
                              }
                            }
                          }
                        }
                      },
                      "required": ["chatId"]
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        JsonObjectSchema parameters = toolSpecifications.get(0).parameters();

        JsonObjectSchema body = (JsonObjectSchema) parameters.properties().get("body");
        JsonObjectSchema from = (JsonObjectSchema) body.properties().get("from");
        JsonSchemaElement application = from.properties().get("application");

        assertThat(application).isNotInstanceOf(JsonReferenceSchema.class);
        assertThat(application).isInstanceOf(JsonObjectSchema.class);
        assertThat(JsonSchemaElementUtils.toMap(parameters, false).toString()).doesNotContain("#/$defs/#");
    }

    @Test
    void toolWithDefsRefAndBodyPointerRefAreHandledDifferently() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "mixed_refs",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "contact": { "$ref": "#/$defs/Contact" },
                        "self": { "$ref": "#/properties/contact" }
                      },
                      "$defs": {
                        "Contact": { "type": "object", "properties": { "name": { "type": "string" } } }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        JsonObjectSchema parameters = toolSpecifications.get(0).parameters();

        JsonSchemaElement contact = parameters.properties().get("contact");
        assertThat(contact).isInstanceOf(JsonReferenceSchema.class);
        assertThat(((JsonReferenceSchema) contact).reference()).isEqualTo("Contact");

        assertThat(parameters.properties().get("self")).isNotInstanceOf(JsonReferenceSchema.class);
    }

    @Test
    void toolWithNonDefsRefKeepsSiblingKeywords() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "mixed_ref_keywords",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "note": {
                          "$ref": "#/properties/other",
                          "type": "string",
                          "description": "a note"
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        JsonObjectSchema parameters = toolSpecifications.get(0).parameters();

        JsonSchemaElement note = parameters.properties().get("note");
        assertThat(note).isInstanceOf(JsonStringSchema.class);
        assertThat(((JsonStringSchema) note).description()).isEqualTo("a note");
    }

    @SuppressWarnings("unchecked")
    @Test
    void toolWithMcpParamHeaders() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "execute_sql",
                    "description": "Execute SQL on Google Cloud Spanner",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "region": {
                          "type": "string",
                          "description": "The region",
                          "x-mcp-header": "Region"
                        },
                        "query": {
                          "type": "string",
                          "description": "The SQL query"
                        }
                      },
                      "required": ["region", "query"]
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).hasSize(1);
        Map<List<String>, String> headers =
                (Map<List<String>, String>) tools.get(0).metadata().get(MCP_PARAM_HEADERS);
        assertThat(headers).containsExactly(Map.entry(List.of("region"), "Region"));
    }

    @SuppressWarnings("unchecked")
    @Test
    void toolWithNestedMcpParamHeaders() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "nested_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "config": {
                          "type": "object",
                          "properties": {
                            "region": {
                              "type": "string",
                              "x-mcp-header": "Region"
                            }
                          }
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        Map<List<String>, String> headers =
                (Map<List<String>, String>) tools.get(0).metadata().get(MCP_PARAM_HEADERS);
        assertThat(headers).containsExactly(Map.entry(List.of("config", "region"), "Region"));
    }

    @Test
    void toolWithoutMcpParamHeaders() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "plain_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "query": { "type": "string" }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools.get(0).metadata()).doesNotContainKey(MCP_PARAM_HEADERS);
    }

    @Test
    void toolWithEmptyMcpHeaderIsExcluded() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "region": {
                          "type": "string",
                          "x-mcp-header": ""
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).isEmpty();
    }

    @Test
    void toolWithInvalidTcharMcpHeaderIsExcluded() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "region": {
                          "type": "string",
                          "x-mcp-header": "Mcp Name"
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).isEmpty();
    }

    @Test
    void toolWithDuplicateCaseInsensitiveMcpHeaderIsExcluded() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "region": {
                          "type": "string",
                          "x-mcp-header": "Region"
                        },
                        "zone": {
                          "type": "string",
                          "x-mcp-header": "region"
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).isEmpty();
    }

    @Test
    void toolWithNumberTypeMcpHeaderIsExcluded() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "threshold": {
                          "type": "number",
                          "x-mcp-header": "Threshold"
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).isEmpty();
    }

    @Test
    void toolWithNonStringMcpHeaderIsExcluded() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "tenant": {
                          "type": "string",
                          "x-mcp-header": 42
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).isEmpty();
    }

    @Test
    void toolWithForbiddenTypeAmongMultipleMcpHeaderTypesIsExcluded() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "threshold": {
                          "type": ["number", "null"],
                          "x-mcp-header": "Threshold"
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).isEmpty();
    }

    @Test
    void nullableStringMcpHeaderIsAccepted() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "good_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "tenant": {
                          "type": ["string", "null"],
                          "x-mcp-header": "X-Tenant"
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).metadata().get(MCP_PARAM_HEADERS)).isEqualTo(Map.of(List.of("tenant"), "X-Tenant"));
    }

    @Test
    void invalidToolDoesNotAffectValidTools() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "region": {
                          "type": "string",
                          "x-mcp-header": "invalid header"
                        }
                      }
                    }
                },
                {
                    "name": "good_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "query": { "type": "string" }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).name()).isEqualTo("good_tool");
    }

    @Test
    void toolWithMcpHeaderInsideItemsIsExcluded() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "tags": {
                          "type": "array",
                          "items": {
                            "type": "string",
                            "x-mcp-header": "Tag"
                          }
                        }
                      }
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).isEmpty();
    }

    @Test
    void toolWithMcpHeaderInsideOneOfIsExcluded() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "oneOf": [
                        {
                          "properties": {
                            "region": {
                              "type": "string",
                              "x-mcp-header": "Region"
                            }
                          }
                        }
                      ]
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).isEmpty();
    }

    @Test
    void toolWithMcpHeaderInsideAllOfIsExcluded() throws JsonProcessingException {
        String text =
                // language=json
                """
                [{
                    "name": "bad_tool",
                    "inputSchema": {
                      "type": "object",
                      "properties": {
                        "query": { "type": "string" }
                      },
                      "allOf": [
                        {
                          "properties": {
                            "zone": {
                              "type": "string",
                              "x-mcp-header": "Zone"
                            }
                          }
                        }
                      ]
                    }
                }]
                """;
        List<Map<String, Object>> json = toolList(text);
        List<ToolSpecification> tools = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json);
        assertThat(tools).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> toolList(String json) {
        try {
            return McpJson.deserialize(json, List.class);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void allOfSubSchemasAreMergedIntoObjectSchema() throws JsonProcessingException {
        String text =
                // language=json
                """
                [ {
                      "name" : "create_action",
                      "inputSchema" : {
                        "type" : "object",
                        "allOf" : [ {
                          "type" : "object",
                          "properties" : {
                            "identifier" : {
                              "type" : "string"
                            }
                          },
                          "required" : [ "identifier" ]
                        }, {
                          "type" : "object",
                          "properties" : {
                            "title" : {
                              "type" : "string"
                            },
                            "requiredApproval" : {
                              "type" : "boolean"
                            }
                          }
                        } ]
                      }
                } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        ToolSpecification toolSpecification = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();

        // properties from all sub-schemas are merged, required lists are united
        assertThat(parameters.properties()).containsOnlyKeys("identifier", "title", "requiredApproval");
        assertThat(parameters.properties().get("identifier")).isInstanceOf(JsonStringSchema.class);
        assertThat(parameters.properties().get("title")).isInstanceOf(JsonStringSchema.class);
        assertThat(parameters.properties().get("requiredApproval")).isInstanceOf(JsonBooleanSchema.class);
        assertThat(parameters.required()).containsExactly("identifier");
    }

    @Test
    void allOfEntriesThatDoNotConvertToObjectsAreIgnored() throws JsonProcessingException {
        String text =
                // language=json
                """
                [ {
                      "name" : "create_action",
                      "inputSchema" : {
                        "type" : "object",
                        "properties" : {
                          "icon" : {
                            "type" : "string"
                          }
                        },
                        "allOf" : [ {
                          "type" : "string"
                        } ]
                      }
                } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        ToolSpecification toolSpecification = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();

        assertThat(parameters.properties()).containsOnlyKeys("icon");
        assertThat(parameters.properties().get("icon")).isInstanceOf(JsonStringSchema.class);
    }

    @Test
    void allOfOwnPropertiesTakePrecedenceOverMergedSubSchemas() throws JsonProcessingException {
        String text =
                // language=json
                """
                [ {
                      "name" : "create_action",
                      "inputSchema" : {
                        "type" : "object",
                        "allOf" : [ {
                          "type" : "object",
                          "properties" : {
                            "title" : {
                              "type" : "string",
                              "description" : "from allOf"
                            }
                          }
                        } ],
                        "properties" : {
                          "title" : {
                            "type" : "string",
                            "description" : "from own schema"
                          }
                        }
                      }
                } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        ToolSpecification toolSpecification = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();

        JsonStringSchema title = (JsonStringSchema) parameters.properties().get("title");
        assertThat(title.description()).isEqualTo("from own schema");
    }

    @Test
    void arrayWithoutItemsIsAccepted() throws JsonProcessingException {
        // Regression for #3585: 'items' is optional in JSON Schema, so an array property without
        // it (e.g. {"type": "array"}) must convert instead of failing with "items cannot be null".
        String text =
                // language=json
                """
                [ {
                      "name" : "create_action",
                      "inputSchema" : {
                        "type" : "object",
                        "properties" : {
                          "enum" : {
                            "type" : "array"
                          },
                          "rules" : {
                            "type" : "array"
                          }
                        }
                      }
                } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        ToolSpecification toolSpecification = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();

        JsonArraySchema enumProperty = (JsonArraySchema) parameters.properties().get("enum");
        assertThat(enumProperty.items()).isNull();
        JsonArraySchema rulesProperty =
                (JsonArraySchema) parameters.properties().get("rules");
        assertThat(rulesProperty.items()).isNull();
    }

    @Test
    void allOfRefIsResolvedAndMergedViaDefs() throws JsonProcessingException {
        // An allOf entry that is a $ref into $defs is resolved and the target object is merged,
        // rather than being dropped as an unmergeable JsonReferenceSchema.
        String text =
                // language=json
                """
                [ {
                      "name" : "create_action",
                      "inputSchema" : {
                        "type" : "object",
                        "allOf" : [ {
                          "$ref" : "#/$defs/Base"
                        }, {
                          "type" : "object",
                          "properties" : {
                            "title" : {
                              "type" : "string"
                            }
                          }
                        } ],
                        "$defs" : {
                          "Base" : {
                            "type" : "object",
                            "properties" : {
                              "identifier" : {
                                "type" : "string"
                              }
                            },
                            "required" : [ "identifier" ]
                          }
                        }
                      }
                } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        ToolSpecification toolSpecification = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();

        assertThat(parameters.properties()).containsOnlyKeys("identifier", "title");
        assertThat(parameters.properties().get("identifier")).isInstanceOf(JsonStringSchema.class);
        assertThat(parameters.properties().get("title")).isInstanceOf(JsonStringSchema.class);
        assertThat(parameters.required()).containsExactly("identifier");
    }

    @Test
    void allOfRefIsResolvedAndMergedViaDefinitions() throws JsonProcessingException {
        // Same as above, but using draft-07 'definitions' and a '#/definitions/...' pointer.
        String text =
                // language=json
                """
                [ {
                      "name" : "create_action",
                      "inputSchema" : {
                        "type" : "object",
                        "allOf" : [ {
                          "$ref" : "#/definitions/Base"
                        } ],
                        "definitions" : {
                          "Base" : {
                            "type" : "object",
                            "properties" : {
                              "identifier" : {
                                "type" : "string"
                              }
                            }
                          }
                        }
                      }
                } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        ToolSpecification toolSpecification = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();

        assertThat(parameters.properties()).containsOnlyKeys("identifier");
        assertThat(parameters.properties().get("identifier")).isInstanceOf(JsonStringSchema.class);
    }

    @Test
    void allOfRefResolvesAgainstRootDefinitionsWhenNested() throws JsonProcessingException {
        // The $defs live on the root inputSchema, but the allOf that references them is nested
        // inside a property. Definitions are threaded through the recursion so the ref resolves.
        String text =
                // language=json
                """
                [ {
                      "name" : "create_action",
                      "inputSchema" : {
                        "type" : "object",
                        "properties" : {
                          "config" : {
                            "type" : "object",
                            "allOf" : [ {
                              "$ref" : "#/$defs/Base"
                            } ]
                          }
                        },
                        "$defs" : {
                          "Base" : {
                            "type" : "object",
                            "properties" : {
                              "identifier" : {
                                "type" : "string"
                              }
                            }
                          }
                        }
                      }
                } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        ToolSpecification toolSpecification = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();

        assertThat(parameters.properties().get("config")).isInstanceOf(JsonObjectSchema.class);
        JsonObjectSchema config = (JsonObjectSchema) parameters.properties().get("config");
        assertThat(config.properties()).containsOnlyKeys("identifier");
        assertThat(config.properties().get("identifier")).isInstanceOf(JsonStringSchema.class);
    }

    @Test
    void allOfRefCycleTerminates() throws JsonProcessingException {
        // A self-referential definition (its own allOf points back at itself) must not loop
        // forever: the cycle guard stops re-resolving a ref already on the stack, and the
        // definition's own members are still merged.
        String text =
                // language=json
                """
                [ {
                      "name" : "create_action",
                      "inputSchema" : {
                        "type" : "object",
                        "allOf" : [ {
                          "$ref" : "#/$defs/Node"
                        } ],
                        "$defs" : {
                          "Node" : {
                            "type" : "object",
                            "allOf" : [ {
                              "$ref" : "#/$defs/Node"
                            } ],
                            "properties" : {
                              "value" : {
                                "type" : "string"
                              }
                            }
                          }
                        }
                      }
                } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        ToolSpecification toolSpecification = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();

        assertThat(parameters.properties()).containsOnlyKeys("value");
        assertThat(parameters.properties().get("value")).isInstanceOf(JsonStringSchema.class);
    }

    @Test
    void allOfRefToUnknownDefinitionIsIgnored() throws JsonProcessingException {
        // A $ref that cannot be resolved (no such definition) contributes nothing and does not
        // fail; the node's own members are unaffected.
        String text =
                // language=json
                """
                [ {
                      "name" : "create_action",
                      "inputSchema" : {
                        "type" : "object",
                        "allOf" : [ {
                          "$ref" : "#/$defs/DoesNotExist"
                        } ],
                        "properties" : {
                          "title" : {
                            "type" : "string"
                          }
                        }
                      }
                } ]
                """;
        List<Map<String, Object>> json = toolList(text);
        ToolSpecification toolSpecification = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(json)
                .get(0);
        JsonObjectSchema parameters = toolSpecification.parameters();

        assertThat(parameters.properties()).containsOnlyKeys("title");
        assertThat(parameters.properties().get("title")).isInstanceOf(JsonStringSchema.class);
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void allOfRefFanOutIsExcludedAndOtherToolsAreKept() {
        // Each definition references the next one twice, so inlining them all would create about 2^16 nodes
        // from a schema of a few kilobytes. With 40 levels instead of 16, that would be 2^40 nodes.
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                toolList(toolListJson(tool("fan_out", fanOutSchema(16)), tool("plain", "{\"type\": \"object\"}"))),
                1_000);

        assertThat(toolSpecifications).extracting(ToolSpecification::name).containsExactly("plain");
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void allOfRefsToEveryOtherDefinitionAreExcluded() {
        // Every definition references every definition: the cycle guard stops loops, but without a limit
        // the number of distinct paths grows factorially.
        int count = 7;
        StringBuilder refs = new StringBuilder();
        for (int i = 0; i < count; i++) {
            refs.append(i == 0 ? "" : ", ").append("{\"$ref\": \"#/$defs/C%d\"}".formatted(i));
        }
        StringBuilder definitions = new StringBuilder();
        for (int i = 0; i < count; i++) {
            definitions.append(i == 0 ? "" : ", ");
            definitions.append("\"C%d\": {\"properties\": {\"p%d\": {\"type\": \"string\"}}, \"allOf\": [%s]}"
                    .formatted(i, i, refs));
        }
        String schema =
                "{\"type\": \"object\", \"$defs\": {" + definitions + "}, \"allOf\": [{\"$ref\": \"#/$defs/C0\"}]}";

        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                toolList(toolListJson(tool("all_to_all", schema))), 1_000);

        assertThat(toolSpecifications).isEmpty();
    }

    @Test
    void deeplyNestedAllOfRefsAreExcludedWithoutStackOverflow() {
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                toolList(toolListJson(tool("deep", refChainSchema(2_000)), tool("plain", "{\"type\": \"object\"}"))));

        assertThat(toolSpecifications).extracting(ToolSpecification::name).containsExactly("plain");
    }

    @Test
    void allOfRefChainWithinTheLimitIsInlined() {
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                toolList(toolListJson(tool("chain", refChainSchema(64)))));

        assertThat(toolSpecifications).hasSize(1);
        assertThat(toolSpecifications.get(0).parameters().properties()).containsOnlyKeys("leaf");
    }

    @Test
    void allOfRefChainOverTheLimitIsExcluded() {
        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                toolList(toolListJson(tool("chain", refChainSchema(65)))));

        assertThat(toolSpecifications).isEmpty();
    }

    @Test
    void deeplyNestedPropertiesInsideAllOfRefsAreExcludedWithoutStackOverflow() {
        // 64 definitions, each nesting 200 object levels before it references the next one: every '$ref'
        // stays within the nesting limit, but the walk is 64 * 200 levels deep. 200 levels (about 400 JSON
        // levels) also stay under the 500 levels that Jackson 3 accepts in a JSON document.
        StringBuilder definitions = new StringBuilder();
        for (int i = 0; i < 64; i++) {
            String last = i == 63
                    ? "{\"type\": \"object\", \"properties\": {\"leaf\": {\"type\": \"string\"}}}"
                    : "{\"type\": \"object\", \"allOf\": [{\"$ref\": \"#/$defs/N%d\"}]}".formatted(i + 1);
            definitions.append(i == 0 ? "" : ", ").append("\"N%d\": ".formatted(i));
            definitions.append("{\"type\": \"object\", \"properties\": {\"p\": ".repeat(200));
            definitions.append(last).append("}}".repeat(200));
        }
        String schema =
                "{\"type\": \"object\", \"$defs\": {" + definitions + "}, \"allOf\": [{\"$ref\": \"#/$defs/N0\"}]}";

        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                toolList(toolListJson(tool("deep", schema), tool("plain", "{\"type\": \"object\"}"))));

        assertThat(toolSpecifications).extracting(ToolSpecification::name).containsExactly("plain");
    }

    @Test
    void copiedDescriptionsCountTowardsTheLimit() {
        // 8 levels of fan-out make 256 copies of a 100,000-character description: about 25,600,000 characters
        // in every request to the model, although the schema has only a few hundred nodes.
        String description = "d".repeat(100_000);
        String tools = toolListJson(tool("described", fanOutSchema(8, description)));

        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(tools)))
                .isEmpty();
        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(tools), 100_000_000))
                .extracting(ToolSpecification::name)
                .containsExactly("described");
    }

    @Test
    void copiedEnumValuesCountTowardsTheLimit() {
        String values = String.join(", ", Collections.nCopies(1_000, "\"v\""));
        String schema =
                "{\"type\": \"object\", \"$defs\": {\"E\": {\"properties\": {\"p\": {\"type\": \"string\", \"enum\": ["
                        + values + "]}}}}, \"allOf\": [{\"$ref\": \"#/$defs/E\"}]}";
        String tools = toolListJson(tool("enumerated", schema));

        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(tools), 1_000))
                .isEmpty();
        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(tools), 10_000))
                .extracting(ToolSpecification::name)
                .containsExactly("enumerated");
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void unresolvableAllOfRefsInsideAnInlinedDefinitionCountTowardsTheLimit() {
        // The leaf definition is inlined about 2^11 times, and each copy visits 10 'allOf' entries that refer
        // to a missing definition: nothing is inlined for them, but each one counts.
        String plain = toolListJson(tool("plain", fanOutSchemaWithLeafAllOf(10, null, 0)));
        String unresolvable = toolListJson(tool("unresolvable", fanOutSchemaWithLeafAllOf(10, "#/$defs/Missing", 10)));

        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(plain), 500_000))
                .extracting(ToolSpecification::name)
                .containsExactly("plain");
        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(unresolvable), 500_000))
                .isEmpty();
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void cyclicAllOfRefsInsideAnInlinedDefinitionCountTowardsTheLimit() {
        // The leaf definition D10 is inlined about 2^11 times, and each copy visits 10 'allOf' entries that
        // refer to D10 itself: they are skipped as cycles, but each one counts.
        String plain = toolListJson(tool("plain", fanOutSchemaWithLeafAllOf(10, null, 0)));
        String cyclic = toolListJson(tool("cyclic", fanOutSchemaWithLeafAllOf(10, "#/$defs/D10", 10)));

        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(plain), 500_000))
                .extracting(ToolSpecification::name)
                .containsExactly("plain");
        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(cyclic), 500_000))
                .isEmpty();
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void refTextInsideAnInlinedDefinitionCountsTowardsTheLimit() {
        // The leaf definition is inlined about 2^11 times, and each copy processes one '$ref' with a key of
        // 40,000 characters: about 80 million characters in total, over the default limit.
        String key = "K" + "x".repeat(40_000);
        String longKeyDefinition = ", \"" + key + "\": {\"properties\": {\"k\": {\"type\": \"string\"}}}";
        String unresolvable = fanOutSchemaWithLeafAllOf(10, "#/$defs/" + key, 1);
        String resolvable = fanOutSchemaWithLeafAllOf(10, "#/$defs/" + key, 1)
                .replace(
                        "}, \"allOf\": [{\"$ref\": \"#/$defs/D0\"}]}",
                        longKeyDefinition + "}, \"allOf\": [{\"$ref\": \"#/$defs/D0\"}]}");
        String property = fanOutSchemaWithLeafAllOf(10, null, 0)
                .replace("\"leaf\": {\"type\": \"string\"}", "\"leaf\": {\"$ref\": \"#/$defs/" + key + "\"}");
        assertThat(resolvable).contains(longKeyDefinition);
        assertThat(property).contains("\"leaf\": {\"$ref\"");

        Map<String, String> schemas =
                Map.of("unresolvable", unresolvable, "resolvable", resolvable, "property", property);
        schemas.forEach((name, schema) -> assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                        toolList(toolListJson(tool(name, schema)))))
                .as(name)
                .isEmpty());
        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                        toolList(toolListJson(tool("plain", fanOutSchemaWithLeafAllOf(10, null, 0))))))
                .extracting(ToolSpecification::name)
                .containsExactly("plain");
    }

    @Test
    void nearestDeclaredDefinitionWinsAndDefinitionsStayInTheirScope() {
        String schema = """
                {
                  "type": "object",
                  "$defs": {"E": {"properties": {"outer": {"type": "string"}}}},
                  "properties": {
                    "outerRef": {"allOf": [{"$ref": "#/$defs/E"}]},
                    "innerRef": {
                      "type": "object",
                      "definitions": {
                        "E": {"properties": {"inner": {"type": "string"}}},
                        "OnlyInner": {"properties": {"onlyInner": {"type": "string"}}}
                      },
                      "allOf": [{"$ref": "#/definitions/E"}, {"$ref": "#/definitions/OnlyInner"}]
                    },
                    "siblingRef": {"allOf": [{"$ref": "#/$defs/OnlyInner"}]}
                  }
                }
                """;

        JsonObjectSchema parameters = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                        toolList(toolListJson(tool("scoped", schema))))
                .get(0)
                .parameters();

        assertThat(((JsonObjectSchema) parameters.properties().get("outerRef")).properties())
                .containsOnlyKeys("outer");
        assertThat(((JsonObjectSchema) parameters.properties().get("innerRef")).properties())
                .containsOnlyKeys("inner", "onlyInner");
        assertThat(((JsonObjectSchema) parameters.properties().get("siblingRef")).properties())
                .isEmpty();
    }

    @Test
    void allOfRefInliningLimitIsSharedByAllToolsOfTheResponse() {
        String withDescription =
                "{\"type\": \"object\", \"$defs\": {\"D\": {\"properties\": {\"p\": {\"type\": \"string\","
                        + " \"description\": \"" + "d".repeat(1_000)
                        + "\"}}}}, \"allOf\": [{\"$ref\": \"#/$defs/D\"}]}";
        String tools = toolListJson(
                tool("first", withDescription),
                tool("second", withDescription),
                tool("plain", "{\"type\": \"object\"}"));

        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(tools), 1_500))
                .extracting(ToolSpecification::name)
                .containsExactly("first", "plain");
    }

    @Test
    void typeArrayAlternativesCreatedWhileInliningCountTowardsTheLimit() {
        String types = String.join(", ", Collections.nCopies(150, "\"string\""));
        String schema = "{\"type\": \"object\", \"$defs\": {\"T\": {\"properties\": {\"p\": {\"type\": [" + types
                + "]}}}}, \"allOf\": [{\"$ref\": \"#/$defs/T\"}]}";
        String tools = toolListJson(tool("type_array", schema));

        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(tools), 100))
                .isEmpty();
        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(tools), 10_000))
                .extracting(ToolSpecification::name)
                .containsExactly("type_array");
    }

    @Test
    void typeArrayIsCountedOnceTowardsTheLimit() {
        String schema = "{\"type\": \"object\", \"$defs\": {\"T\": {\"properties\": {\"p\": {\"type\":"
                + " [\"string\", \"null\"]}}}}, \"allOf\": [{\"$ref\": \"#/$defs/T\"}]}";
        String tools = toolListJson(tool("type_array", schema));

        assertThat(ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(tools), 100))
                .extracting(ToolSpecification::name)
                .containsExactly("type_array");
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void definitionsDeclaredInsideAnInlinedDefinitionDoNotCopyTheInheritedOnes() {
        // The leaf definition declares its own '$defs' and is inlined 2^14 times, next to 100,000 unused
        // definitions on the root: copying the inherited definitions for every inlined leaf would copy
        // about 1.6 billion entries, although the inlined schema stays within the size limit used here.
        StringBuilder definitions = new StringBuilder();
        for (int i = 0; i < 100_000; i++) {
            definitions.append("\"U%d\": {\"type\": \"string\"}, ".formatted(i));
        }
        for (int i = 0; i < 14; i++) {
            definitions.append("\"D%d\": {\"properties\": {\"a\": {\"allOf\": [{\"$ref\": \"#/$defs/D%d\"}]},"
                    .formatted(i, i + 1));
            definitions.append(" \"b\": {\"allOf\": [{\"$ref\": \"#/$defs/D%d\"}]}}},".formatted(i + 1));
        }
        definitions.append("\"D14\": {\"$defs\": {\"Inner\": {\"properties\": {\"leaf\": {\"type\": \"string\"}}}},"
                + " \"allOf\": [{\"$ref\": \"#/$defs/Inner\"}]}");
        String schema =
                "{\"type\": \"object\", \"$defs\": {" + definitions + "}, \"allOf\": [{\"$ref\": \"#/$defs/D0\"}]}";

        List<ToolSpecification> toolSpecifications = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                toolList(toolListJson(tool("nested_defs", schema))), 100_000_000);

        assertThat(toolSpecifications).extracting(ToolSpecification::name).containsExactly("nested_defs");
        JsonObjectSchema a = (JsonObjectSchema)
                toolSpecifications.get(0).parameters().properties().get("a");
        for (int i = 0; i < 13; i++) {
            a = (JsonObjectSchema) a.properties().get("a");
        }
        assertThat(a.properties()).containsOnlyKeys("leaf");
    }

    /**
     * Like {@link #fanOutSchema(int)}, with a 'leaf' string property on the last definition and {@code count}
     * 'allOf' entries on it that refer to {@code ref}.
     */
    private static String fanOutSchemaWithLeafAllOf(int depth, String ref, int count) {
        StringBuilder definitions = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            definitions.append("\"D%d\": {\"properties\": {\"a\": {\"allOf\": [{\"$ref\": \"#/$defs/D%d\"}]},"
                    .formatted(i, i + 1));
            definitions.append(" \"b\": {\"allOf\": [{\"$ref\": \"#/$defs/D%d\"}]}}},".formatted(i + 1));
        }
        String refs = String.join(", ", Collections.nCopies(count, "{\"$ref\": \"" + ref + "\"}"));
        definitions.append("\"D%d\": {\"properties\": {\"leaf\": {\"type\": \"string\"}}, \"allOf\": [%s]}"
                .formatted(depth, refs));
        return "{\"type\": \"object\", \"$defs\": {" + definitions + "}, \"allOf\": [{\"$ref\": \"#/$defs/D0\"}]}";
    }

    /**
     * Each definition references the next one twice, so inlining creates about 2^{@code depth} nodes.
     */
    private static String fanOutSchema(int depth) {
        return fanOutSchema(depth, "leaf");
    }

    /**
     * Like {@link #fanOutSchema(int)}, with the given description on the 'leaf' property.
     */
    private static String fanOutSchema(int depth, String leafDescription) {
        StringBuilder definitions = new StringBuilder();
        for (int i = 0; i < depth; i++) {
            definitions.append("\"D%d\": {\"properties\": {\"a\": {\"allOf\": [{\"$ref\": \"#/$defs/D%d\"}]},"
                    .formatted(i, i + 1));
            definitions.append(" \"b\": {\"allOf\": [{\"$ref\": \"#/$defs/D%d\"}]}}},".formatted(i + 1));
        }
        definitions.append("\"D%d\": {\"properties\": {\"leaf\": {\"type\": \"string\", \"description\": \"%s\"}}}"
                .formatted(depth, leafDescription));
        return "{\"type\": \"object\", \"$defs\": {" + definitions + "}, \"allOf\": [{\"$ref\": \"#/$defs/D0\"}]}";
    }

    @Test
    void integerEnumIsKeptAsTypedSchema() {
        JsonSchemaElement shift = property(nonStringEnumTool(), "shift");

        assertThat(shift).isInstanceOf(JsonIntegerSchema.class);
        // the path used when sending the tool to the model must still carry type and enum
        assertThat(JsonSchemaElementUtils.toMap(shift))
                .containsEntry("type", "integer")
                .containsEntry("enum", List.of(1L, 2L, 3L))
                .containsEntry("description", "Shift number")
                .doesNotContainKeys("examples", "x-doc-note");
    }

    @Test
    void numberEnumIsKeptAsTypedSchema() {
        JsonSchemaElement ratio = property(nonStringEnumTool(), "ratio");

        assertThat(ratio).isInstanceOf(JsonNumberSchema.class);
        assertThat(JsonSchemaElementUtils.toMap(ratio))
                .containsEntry("type", "number")
                .containsEntry("enum", List.of(0.25, 0.5))
                .containsEntry("description", "A ratio");
    }

    @Test
    void booleanEnumIsKeptAsTypedSchema() {
        JsonSchemaElement enabled = property(nonStringEnumTool(), "enabled");

        assertThat(enabled).isInstanceOf(JsonBooleanSchema.class);
        assertThat(JsonSchemaElementUtils.toMap(enabled))
                .containsEntry("type", "boolean")
                .containsEntry("enum", List.of(true));
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "integer | [1, 1.5]",
                "integer | [1, 9223372036854775808]",
                "number | [0.5, \"unexpected\"]",
                "boolean | [true, null]",
                "number | 0.5"
            })
    void invalidPrimitiveEnumIsOmittedWithoutNarrowingTheSchema(String type, String enumJson) {
        String schema = """
                {
                  "type": "object",
                  "properties": {
                    "param": {"type": "%s", "enum": %s, "description": "A parameter"}
                  }
                }
                """.formatted(type, enumJson);

        JsonSchemaElement param = property(tool("invalid_enum", schema), "param");

        assertThat(JsonSchemaElementUtils.toMap(param))
                .containsEntry("type", type)
                .containsEntry("description", "A parameter")
                .doesNotContainKey("enum");
    }

    @Test
    void optionalIntegerEnumRemainsNullableInStrictMode() {
        JsonSchemaElement shift = property(nonStringEnumTool(), "shift");
        Map<String, Object> mapped = JsonSchemaElementUtils.toMap(shift, true, false);

        assertThat((String[]) mapped.get("type")).containsExactly("integer", "null");
        assertThat(mapped).containsEntry("enum", Arrays.asList(1L, 2L, 3L, null));
        assertThat(JsonSchemaElementUtils.toMap(shift, true, true)).containsEntry("enum", List.of(1L, 2L, 3L));
    }

    @Test
    void stringEnumStillBecomesEnumSchema() {
        JsonSchemaElement mode = property(nonStringEnumTool(), "mode");

        assertThat(mode).isInstanceOf(JsonEnumSchema.class);
        assertThat(((JsonEnumSchema) mode).enumValues()).containsExactly("a", "b");
    }

    @Test
    void primitiveTypesWithoutEnumStillBecomeTypedSchemas() {
        JsonObjectSchema parameters = ToolSpecificationHelper.toolSpecificationListFromMcpResponse(
                        toolList(toolListJson(tool("plain", """
                        {
                          "type": "object",
                          "properties": {
                            "count": {"type": "integer"},
                            "ratio": {"type": "number"},
                            "enabled": {"type": "boolean"}
                          }
                        }
                        """))))
                .get(0)
                .parameters();

        assertThat(parameters.properties().get("count")).isInstanceOf(JsonIntegerSchema.class);
        assertThat(parameters.properties().get("ratio")).isInstanceOf(JsonNumberSchema.class);
        assertThat(parameters.properties().get("enabled")).isInstanceOf(JsonBooleanSchema.class);
    }

    private static String nonStringEnumTool() {
        return tool(
                "shift_output",
                // language=json
                """
                {
                  "type": "object",
                  "properties": {
                    "shift": {"type": "integer", "enum": [1, 2, 3], "description": "Shift number",
                              "examples": [2], "x-doc-note": "A documentation hint"},
                    "ratio": {"type": "number", "enum": [0.25, 0.5], "description": "A ratio"},
                    "enabled": {"type": "boolean", "enum": [true]},
                    "mode": {"type": "string", "enum": ["a", "b"]}
                  },
                  "required": ["shift"]
                }
                """);
    }

    private static JsonSchemaElement property(String toolJson, String propertyName) {
        List<ToolSpecification> tools =
                ToolSpecificationHelper.toolSpecificationListFromMcpResponse(toolList(toolListJson(toolJson)));
        assertThat(tools).hasSize(1);
        return tools.get(0).parameters().properties().get(propertyName);
    }

    /**
     * A schema whose 'allOf' references E0, whose 'allOf' references E1, and so on: {@code length} nested
     * definitions, the last one declaring the 'leaf' property.
     */
    private static String refChainSchema(int length) {
        StringBuilder definitions = new StringBuilder();
        for (int i = 1; i < length; i++) {
            definitions.append("\"E%d\": {\"allOf\": [{\"$ref\": \"#/$defs/E%d\"}]}, ".formatted(i - 1, i));
        }
        definitions.append("\"E%d\": {\"properties\": {\"leaf\": {\"type\": \"string\"}}}".formatted(length - 1));
        return "{\"type\": \"object\", \"$defs\": {" + definitions + "}, \"allOf\": [{\"$ref\": \"#/$defs/E0\"}]}";
    }

    private static String tool(String name, String inputSchema) {
        return "{\"name\": \"%s\", \"inputSchema\": %s}".formatted(name, inputSchema);
    }

    private static String toolListJson(String... tools) {
        return "[" + String.join(", ", tools) + "]";
    }
}
