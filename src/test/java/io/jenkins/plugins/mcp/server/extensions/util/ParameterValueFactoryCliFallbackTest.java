/*
 * The MIT License
 *
 * Copyright (c) 2026, Jenkins Contributors.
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
 */

package io.jenkins.plugins.mcp.server.extensions.util;

import static org.assertj.core.api.Assertions.assertThat;

import hudson.cli.CLICommand;
import hudson.model.ParameterDefinition;
import hudson.model.ParameterValue;
import hudson.model.StringParameterValue;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.kohsuke.stapler.StaplerRequest2;

class ParameterValueFactoryCliFallbackTest {

    @Test
    void createsParameterValueForSingleStringViaCli() {
        var param = new TestGenericCliParameterDefinition("CLI_PARAM", false);

        ParameterValue value = ParameterValueFactory.createParameterValue(param, "test-value");

        assertThat(value)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("test-value"));
    }

    @Test
    void createsParameterValueForListOfStringsViaCli() {
        var param = new TestGenericCliParameterDefinition("CLI_PARAM", false);

        ParameterValue value = ParameterValueFactory.createParameterValue(param, List.of("alpha", "beta"));

        assertThat(value)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("alpha,beta"));
    }

    @Test
    void createsParameterValueForArrayViaCli() {
        var param = new TestGenericCliParameterDefinition("CLI_PARAM", false);

        ParameterValue value = ParameterValueFactory.createParameterValue(param, new String[] {"one", "two"});

        assertThat(value)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("one,two"));
    }

    @Test
    void fallsBackToDefaultWhenCliValidationFails() {
        var param = new TestGenericCliParameterDefinition("CLI_PARAM", true);

        ParameterValue value = ParameterValueFactory.createParameterValue(param, "bad-value");

        assertThat(value)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("generic-default"));
    }

    @Test
    void fallsBackToDefaultWhenInputValueIsNull() {
        var param = new TestGenericCliParameterDefinition("CLI_PARAM", false);

        ParameterValue value = ParameterValueFactory.createParameterValue(param, null);

        assertThat(value)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("generic-default"));
    }

    @Test
    void fallsBackToDefaultWhenCliReturnsNull() {
        var param = new NullReturningCliParameterDefinition("NULL_CLI_PARAM");

        ParameterValue value = ParameterValueFactory.createParameterValue(param, "ignored-input");

        assertThat(value)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("cli-null-default"));
    }

    @Test
    void createsParameterValueViaFormFallbackForSingleString() {
        var param = new FormOnlyParameterDefinition("ARTIFACT_VERSION", false);

        ParameterValue value = ParameterValueFactory.createParameterValue(param, "1.2.3");

        assertThat(value)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("1.2.3"));
    }

    @Test
    void createsParameterValueViaFormFallbackForListAndArray() {
        var param = new FormOnlyParameterDefinition("ARTIFACT_VERSIONS", false);

        ParameterValue listValue = ParameterValueFactory.createParameterValue(param, List.of("1.2.3", "1.2.4"));
        ParameterValue arrayValue = ParameterValueFactory.createParameterValue(param, new String[] {"2.0.0", "2.0.1"});

        assertThat(listValue)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("1.2.3\n1.2.4"));
        assertThat(arrayValue)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("2.0.0\n2.0.1"));
    }

    @Test
    void fallsBackToDefaultWhenFormConversionReadsRequest() {
        var param = new FormOnlyParameterDefinition("REQUEST_DEPENDENT_PARAM", true);

        ParameterValue value = ParameterValueFactory.createParameterValue(param, "1.2.3");

        assertThat(value)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("form-default"));
    }

    @Test
    void preservesCommaSeparatedValuesForFormOverCliParameters() {
        var param = new CommaSplittingCliFormParameterDefinition("TEXTBOX_PARAM");

        ParameterValue value = ParameterValueFactory.createParameterValue(param, "alpha,beta");

        assertThat(value)
                .isInstanceOfSatisfying(
                        StringParameterValue.class,
                        v -> assertThat(v.getValue()).isEqualTo("alpha,beta"));
    }

    @Test
    void doesNotLogCallerSuppliedValuesOnFallback() {
        Logger logger = Logger.getLogger(ParameterValueFactory.class.getName());
        List<String> warningMessages = new ArrayList<>();
        Handler captureHandler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    warningMessages.add(record.getMessage());
                }
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        logger.addHandler(captureHandler);
        try {
            var param = new TestGenericCliParameterDefinition("SECRET_PARAM", true);
            ParameterValueFactory.createParameterValue(param, "super-secret-caller-token");
        } finally {
            logger.removeHandler(captureHandler);
        }

        assertThat(warningMessages).isNotEmpty();
        assertThat(warningMessages)
                .allSatisfy(msg -> assertThat(msg)
                        .doesNotContain("super-secret-caller-token")
                        .doesNotContain("generic cli validation failed"));
    }

    private static final class NullReturningCliParameterDefinition extends ParameterDefinition {

        NullReturningCliParameterDefinition(String name) {
            super(name, "CLI parameter returning null");
        }

        @Override
        public ParameterValue createValue(CLICommand command, String value) {
            return null;
        }

        @Override
        public ParameterValue getDefaultParameterValue() {
            return new StringParameterValue(getName(), "cli-null-default");
        }
    }

    /**
     * Simulates form-only parameter definitions such as ArtifactRepoParamDefinition that only implement
     * createValue(StaplerRequest2, JSONObject) and leave CLI submission unsupported.
     */
    private static final class FormOnlyParameterDefinition extends ParameterDefinition {

        private final boolean readRequest;

        FormOnlyParameterDefinition(String name, boolean readRequest) {
            super(name, "Form-only parameter definition");
            this.readRequest = readRequest;
        }

        @Override
        public ParameterValue createValue(StaplerRequest2 req, JSONObject jo) {
            if (readRequest) {
                req.getParameter(getName());
            }
            String name = jo.getString("name");
            Object raw = jo.get("value");
            String value;
            if (raw instanceof String s) {
                value = s;
            } else if (raw instanceof JSONArray arr) {
                value = arr.stream().map(Object::toString).collect(Collectors.joining("\n"));
            } else {
                value = null;
            }
            return value != null ? new StringParameterValue(name, value) : null;
        }

        @Override
        public ParameterValue getDefaultParameterValue() {
            return readRequest ? new StringParameterValue(getName(), "form-default") : null;
        }
    }

    /**
     * Simulates Extended Choice PT_TEXTBOX / PT_HIDDEN behavior where CLI splits values on commas and keeps only the
     * first token, whereas form JSON conversion preserves the full raw string.
     */
    private static final class CommaSplittingCliFormParameterDefinition extends ParameterDefinition {

        CommaSplittingCliFormParameterDefinition(String name) {
            super(name, "Comma-splitting CLI vs full-string form parameter");
        }

        @Override
        public ParameterValue createValue(CLICommand command, String value) {
            if (value == null) {
                return null;
            }
            String[] split = value.split(",");
            return new StringParameterValue(getName(), split[0]);
        }

        @Override
        public ParameterValue createValue(StaplerRequest2 req, JSONObject jo) {
            return new StringParameterValue(jo.getString("name"), jo.getString("value"));
        }
    }
}
