/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, Olivier Lamy
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 *
 */

package io.jenkins.plugins.mcp.server.tool;

import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lets a tool call through when an argument is a string the declared type can be read from: {@code "true"} for a
 * boolean, {@code "3"} for an integer. Small models send those all the time, and the strict check refused the whole
 * call, so the model got no data back at all.
 *
 * <p>Only the copy that gets validated is converted. Annotation tools still receive the original strings, and
 * {@link McpToolWrapper} reads them with Jackson, which accepts exactly these forms. Programmatic tools have no such
 * step, so they get their arguments converted through {@link #coerceArguments}. Anything else, like {@code "maybe"}
 * for a boolean, is still refused.
 *
 * <p>The SDK runs this validator on tool output too. Only the input schemas of the tools given to the constructor are
 * relaxed, so a tool returning {@code "3"} where its output schema says integer is still refused.
 */
public final class LenientJsonSchemaValidator implements JsonSchemaValidator {

    private final JsonSchemaValidator delegate;

    // by identity: the SDK passes the tool's own inputSchema map, and an output schema can look the same
    private final Set<Map<String, Object>> inputSchemas = Collections.newSetFromMap(new IdentityHashMap<>());

    public LenientJsonSchemaValidator(JsonSchemaValidator delegate, List<McpSchema.Tool> tools) {
        this.delegate = delegate;
        tools.forEach(tool -> inputSchemas.add(tool.inputSchema()));
    }

    @Override
    public ValidationResponse validate(Map<String, Object> schema, Object content) {
        return delegate.validate(schema, inputSchemas.contains(schema) ? coerce(schema, content) : content);
    }

    @Override
    public ValidationResponse validateSchema(Map<String, Object> schema) {
        return delegate.validateSchema(schema);
    }

    /**
     * Converts the arguments of a call the same way the validator does, so a programmatic tool gets a real boolean
     * or number instead of the string that passed validation.
     */
    @SuppressWarnings("unchecked")
    public static McpSchema.CallToolRequest coerceArguments(
            Map<String, Object> schema, McpSchema.CallToolRequest request) {
        if (schema == null || request.arguments() == null) {
            return request;
        }
        return new McpSchema.CallToolRequest(
                request.name(), (Map<String, Object>) coerce(schema, request.arguments()), request.meta());
    }

    // shortcut: top-level arguments only, which is where every tool puts its scalars today. Recurse if a tool grows
    // nested ones.
    static Object coerce(Map<String, Object> schema, Object content) {
        if (!(content instanceof Map<?, ?> arguments) || !(schema.get("properties") instanceof Map<?, ?> properties)) {
            return content;
        }
        Map<Object, Object> copy = new LinkedHashMap<>(arguments);
        copy.replaceAll((name, value) ->
                value instanceof String text && properties.get(name) instanceof Map<?, ?> property
                        ? fromString(text, property.get("type"))
                        : value);
        return copy;
    }

    private static Object fromString(String text, Object type) {
        if ("boolean".equals(type) && ("true".equals(text) || "false".equals(text))) {
            return Boolean.valueOf(text);
        }
        if ("integer".equals(type)) {
            try {
                // same types Jackson gives a real JSON number: Integer when it fits, Long otherwise
                long number = Long.parseLong(text);
                return number == (int) number ? (Object) (int) number : number;
            } catch (NumberFormatException notAnInteger) {
                return text;
            }
        }
        return text;
    }
}
