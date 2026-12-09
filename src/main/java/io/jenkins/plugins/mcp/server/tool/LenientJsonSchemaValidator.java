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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lets a tool call through when an argument is a string the declared type can be read from: {@code "true"} for a
 * boolean, {@code "3"} for an integer. Small models send those all the time, and the strict check refused the whole
 * call, so the model got no data back at all.
 *
 * <p>Only the copy that gets validated is converted. The tool still receives the original strings, and
 * {@link McpToolWrapper} reads them with Jackson, which accepts exactly these forms. Anything else, like
 * {@code "maybe"} for a boolean, is still refused.
 *
 * <p>The SDK uses the same validator for tool output. That is harmless here: output comes from typed Java fields, so it
 * never holds a boolean as a string.
 */
public final class LenientJsonSchemaValidator implements JsonSchemaValidator {

    private final JsonSchemaValidator delegate;

    public LenientJsonSchemaValidator(JsonSchemaValidator delegate) {
        this.delegate = delegate;
    }

    @Override
    public ValidationResponse validate(Map<String, Object> schema, Object content) {
        return delegate.validate(schema, coerce(schema, content));
    }

    @Override
    public ValidationResponse validateSchema(Map<String, Object> schema) {
        return delegate.validateSchema(schema);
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
                return Long.valueOf(text);
            } catch (NumberFormatException notAnInteger) {
                return text;
            }
        }
        return text;
    }
}
