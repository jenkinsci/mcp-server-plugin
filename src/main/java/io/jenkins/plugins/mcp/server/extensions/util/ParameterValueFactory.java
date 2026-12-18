/*
 *
 * The MIT License
 *
 * Copyright (c) 2025, Ognyan Marinov.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is furnished
 * to do so, subject to the following conditions:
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

package io.jenkins.plugins.mcp.server.extensions.util;

import hudson.model.BooleanParameterDefinition;
import hudson.model.ChoiceParameterDefinition;
import hudson.model.FileParameterDefinition;
import hudson.model.ParameterDefinition;
import hudson.model.ParameterValue;
import hudson.model.PasswordParameterDefinition;
import hudson.model.RunParameterDefinition;
import hudson.model.StringParameterDefinition;
import hudson.model.TextParameterDefinition;
import io.jenkins.plugins.mcp.server.McpParameterValueProvider;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import lombok.extern.slf4j.Slf4j;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * Factory class for creating parameter values from different parameter definitions.
 * Supports both core Jenkins parameter types and common plugin parameter types.
 */
@Slf4j
public final class ParameterValueFactory {

    private static final StaplerRequest2 UNAVAILABLE_STAPLER_REQUEST = (StaplerRequest2) Proxy.newProxyInstance(
            StaplerRequest2.class.getClassLoader(), new Class<?>[] {StaplerRequest2.class}, (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return switch (method.getName()) {
                        case "toString" -> "UnavailableStaplerRequest2";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> args != null && args.length == 1 && proxy == args[0];
                        default -> throw new UnsupportedOperationException("No active Stapler request");
                    };
                }
                throw new UnsupportedOperationException("No active Stapler request");
            });

    public static final String GIT_PARAMETER_DEFINITION =
            "net.uaznia.lukanus.hudson.plugins.gitparameter.GitParameterDefinition";
    public static final String LIST_GIT_BRANCHES_PARAMETER_DEFINITION =
            "com.syhuang.hudson.plugins.listgitbranchesparameter.ListGitBranchesParameterDefinition";
    public static final String VALIDATING_STRING_PARAMETER_DEFINITION =
            "hudson.plugins.validating_string_parameter.ValidatingStringParameterDefinition";

    /**
     * Creates a parameter value from a parameter definition and input value.
     * This method supports both core Jenkins parameter types and plugin-specific types.
     *
     * @param param the parameter definition
     * @param inputValue the input value from the user
     * @return the created parameter value, or null if creation fails
     */
    public static ParameterValue createParameterValue(ParameterDefinition param, Object inputValue) {
        try {
            Jenkins jenkins = Jenkins.getInstanceOrNull();
            if (jenkins != null) {
                for (McpParameterValueProvider provider : McpParameterValueProvider.all()) {
                    if (provider.isApplicable(param)) {
                        ParameterValue value = provider.createValue(param, inputValue);
                        if (value == null) {
                            log.warn(
                                    "Parameter value provider {} returned null for parameter '{}' ({}); parameter will be omitted",
                                    provider.getClass().getName(),
                                    param.getName(),
                                    param.getClass().getName());
                        }
                        return value;
                    }
                }
            }

            if (isParameterDefinitionOf(param, GIT_PARAMETER_DEFINITION)) {
                return createGitParameterValue(param, inputValue);
            } else if (isParameterDefinitionOf(param, LIST_GIT_BRANCHES_PARAMETER_DEFINITION)) {
                return createListGitBranchesParameterValue(param, inputValue);
            } else if (isParameterDefinitionOf(param, VALIDATING_STRING_PARAMETER_DEFINITION)) {
                return createParameterValueViaCli(param, String.valueOf(inputValue));
            } else if (param instanceof StringParameterDefinition) {
                return createStringParameterValue((StringParameterDefinition) param, inputValue);
            } else if (param instanceof BooleanParameterDefinition) {
                return createBooleanParameterValue((BooleanParameterDefinition) param, inputValue);
            } else if (param instanceof ChoiceParameterDefinition) {
                return createChoiceParameterValue((ChoiceParameterDefinition) param, inputValue);
            } else if (param instanceof TextParameterDefinition) {
                return createTextParameterValue((TextParameterDefinition) param, inputValue);
            } else if (param instanceof PasswordParameterDefinition) {
                return createPasswordParameterValue((PasswordParameterDefinition) param, inputValue);
            } else if (param instanceof RunParameterDefinition) {
                return createRunParameterValue((RunParameterDefinition) param, inputValue);
            } else if (param instanceof FileParameterDefinition) {
                return createFileParameterValue((FileParameterDefinition) param, inputValue);
            } else {
                // Try to use reflection for plugin parameter types
                return createPluginParameterValue(param, inputValue);
            }
        } catch (Exception e) {
            log.warn(
                    "Failed to create parameter value for '{}' ({})",
                    param != null ? param.getName() : "<null>",
                    param != null ? param.getClass().getSimpleName() : "<null>");
            log.debug("Parameter creation failed with {}", e.getClass().getName());
            return null;
        }
    }

    private static ParameterValue createStringParameterValue(StringParameterDefinition param, Object inputValue) {
        if (inputValue != null) {
            return param.createValue(String.valueOf(inputValue));
        }
        return param.getDefaultParameterValue();
    }

    private static ParameterValue createBooleanParameterValue(BooleanParameterDefinition param, Object inputValue) {
        if (inputValue != null) {
            boolean value;
            if (inputValue instanceof Boolean) {
                value = (Boolean) inputValue;
            } else if (inputValue instanceof String) {
                value = Boolean.parseBoolean((String) inputValue);
            } else {
                value = Boolean.parseBoolean(String.valueOf(inputValue));
            }
            return param.createValue(String.valueOf(value));
        }
        return param.getDefaultParameterValue();
    }

    private static ParameterValue createChoiceParameterValue(ChoiceParameterDefinition param, Object inputValue) {
        if (inputValue != null) {
            String value = String.valueOf(inputValue);
            // Validate that the choice is valid
            if (param.getChoices().contains(value)) {
                return param.createValue(value);
            } else {
                log.warn(
                        "Invalid choice '{}' for parameter '{}'. Valid choices: {}",
                        value,
                        param.getName(),
                        param.getChoices());
                return param.getDefaultParameterValue();
            }
        }
        return param.getDefaultParameterValue();
    }

    private static ParameterValue createTextParameterValue(TextParameterDefinition param, Object inputValue) {
        if (inputValue != null) {
            return param.createValue(String.valueOf(inputValue));
        }
        return param.getDefaultParameterValue();
    }

    private static ParameterValue createPasswordParameterValue(PasswordParameterDefinition param, Object inputValue) {
        if (inputValue != null) {
            String value = String.valueOf(inputValue);
            return param.createValue(value);
        }
        return param.getDefaultParameterValue();
    }

    private static ParameterValue createRunParameterValue(RunParameterDefinition param, Object inputValue) {
        if (inputValue != null) {
            String value = String.valueOf(inputValue);
            return param.createValue(value);
        }
        return param.getDefaultParameterValue();
    }

    private static ParameterValue createFileParameterValue(FileParameterDefinition param, Object inputValue) {
        // File parameters require special handling and are not fully supported via MCP
        // For now, we'll log a warning and return null
        log.warn(
                "File parameter '{}' is not supported via MCP. File parameters require file uploads.", param.getName());
        return null;
    }

    private static boolean isParameterDefinitionOf(ParameterDefinition param, String className) {
        Class<?> current = param.getClass();
        while (current != null) {
            if (current.getName().equals(className)) {
                return true;
            }
            current = current.getSuperclass();
        }
        return false;
    }

    private static ParameterValue createGitParameterValue(ParameterDefinition param, Object inputValue) {
        return createParameterValueViaCli(param, String.valueOf(inputValue));
    }

    private static ParameterValue createListGitBranchesParameterValue(ParameterDefinition param, Object inputValue) {
        return createParameterValueViaCli(param, String.valueOf(inputValue));
    }

    private static ParameterValue createParameterValueViaCli(ParameterDefinition param, String inputValue) {
        String paramTypeName = param.getClass().getSimpleName();
        try {
            if (inputValue == null) {
                return param.getDefaultParameterValue();
            }
            var method = param.getClass().getMethod("createValue", hudson.cli.CLICommand.class, String.class);
            try {
                ParameterValue value = (ParameterValue) method.invoke(param, null, inputValue);
                if (value != null) {
                    return value;
                }
            } catch (InvocationTargetException e) {
                log.warn(
                        "{} parameter '{}' rejected CLI input; falling back to default",
                        paramTypeName,
                        param.getName());
                log.debug(
                        "CLI parameter rejection exception type for '{}': {}",
                        param.getName(),
                        e.getTargetException().getClass().getName());
                return param.getDefaultParameterValue();
            }
        } catch (NoSuchMethodException e) {
            log.warn(
                    "{} parameter '{}' missing CLI createValue method; falling back to default",
                    paramTypeName,
                    param.getName());
        } catch (Exception e) {
            log.warn("Failed to create {} parameter value for '{}'", paramTypeName, param.getName());
            log.debug(
                    "CLI parameter creation error type for '{}': {}",
                    param.getName(),
                    e.getClass().getName());
        }
        return param.getDefaultParameterValue();
    }

    /**
     * Attempts to create a parameter value for plugin parameter types using reflection, form submission, or CLI.
     * This allows support for custom parameter types without hardcoding them.
     */
    private static ParameterValue createPluginParameterValue(ParameterDefinition param, Object inputValue) {
        try {
            if (inputValue != null) {
                ParameterValue directValue = tryDirectCreateValue(param, inputValue);
                if (directValue != null) {
                    return directValue;
                }

                // Prefer form conversion before CLI so comma-containing inputs (e.g. Extended Choice textbox/hidden)
                // stay intact instead of being split on commas by CLI parsers.
                ParameterValue formValue = tryFormParameterValue(param, inputValue);
                if (formValue != null) {
                    return formValue;
                }

                ParameterValue cliValue = tryCliParameterValue(param, inputValue);
                if (cliValue != null) {
                    return cliValue;
                }

                log.warn(
                        "Could not convert input for parameter '{}' ({}); falling back to default parameter value",
                        param.getName(),
                        param.getClass().getName());
            }

            // If all else fails, try to get the default value
            try {
                var method = param.getClass().getMethod("getDefaultParameterValue");
                return (ParameterValue) method.invoke(param);
            } catch (NoSuchMethodException e) {
                // Method doesn't exist
            }

            log.warn(
                    "Could not create parameter value for plugin parameter type: {}",
                    param.getClass().getName());
            return null;

        } catch (Exception e) {
            log.warn(
                    "Failed to create plugin parameter value for '{}' ({})",
                    param.getName(),
                    param.getClass().getName());
            log.debug(
                    "Plugin parameter conversion exception type for '{}': {}",
                    param.getName(),
                    e.getClass().getName());
            return null;
        }
    }

    private static ParameterValue tryDirectCreateValue(ParameterDefinition param, Object inputValue) {
        ParameterValue value = invokeCreateValue(param, Object.class, inputValue);
        if (value != null) {
            return value;
        }
        value = invokeCreateValue(param, String.class, String.valueOf(inputValue));
        if (value != null) {
            return value;
        }
        if (inputValue instanceof Boolean) {
            value = invokeCreateValue(param, boolean.class, inputValue);
            if (value != null) {
                return value;
            }
        }
        if (inputValue instanceof List<?> list) {
            value = invokeCreateValue(param, List.class, list);
            if (value != null) {
                return value;
            }
            String[] array = list.stream().map(String::valueOf).toArray(String[]::new);
            value = invokeCreateValue(param, String[].class, array);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static ParameterValue invokeCreateValue(ParameterDefinition param, Class<?> argType, Object arg) {
        try {
            var method = param.getClass().getMethod("createValue", argType);
            return (ParameterValue) method.invoke(param, arg);
        } catch (NoSuchMethodException e) {
            return null;
        } catch (InvocationTargetException e) {
            log.warn(
                    "Parameter conversion via createValue({}) failed for '{}' ({}); trying fallback",
                    argType.getSimpleName(),
                    param.getName(),
                    param.getClass().getName());
            log.debug(
                    "Parameter conversion failure exception type for '{}': {}",
                    param.getName(),
                    e.getTargetException().getClass().getName());
            return null;
        } catch (ReflectiveOperationException e) {
            log.warn(
                    "Failed to invoke createValue({}) for parameter '{}' ({})",
                    argType.getSimpleName(),
                    param.getName(),
                    param.getClass().getName());
            log.debug(
                    "Reflective createValue invocation error type for '{}': {}",
                    param.getName(),
                    e.getClass().getName());
            return null;
        }
    }

    private static ParameterValue tryCliParameterValue(ParameterDefinition param, Object inputValue) {
        String cliStringValue = toCliStringValue(inputValue);
        try {
            var method = param.getClass().getMethod("createValue", hudson.cli.CLICommand.class, String.class);
            ParameterValue value = (ParameterValue) method.invoke(param, null, cliStringValue);
            if (value != null) {
                return value;
            }
        } catch (NoSuchMethodException e) {
            return null;
        } catch (InvocationTargetException e) {
            log.warn(
                    "{} parameter '{}' rejected CLI input; trying fallback",
                    param.getClass().getSimpleName(),
                    param.getName());
            log.debug(
                    "CLI parameter conversion exception type for '{}': {}",
                    param.getName(),
                    e.getTargetException().getClass().getName());
            return null;
        } catch (ReflectiveOperationException e) {
            log.warn(
                    "Failed to invoke CLI createValue for parameter '{}' ({})",
                    param.getName(),
                    param.getClass().getName());
            log.debug(
                    "Reflective CLI invocation error type for '{}': {}",
                    param.getName(),
                    e.getClass().getName());
            return null;
        }
        return null;
    }

    private static ParameterValue tryFormParameterValue(ParameterDefinition param, Object inputValue) {
        JSONObject json = new JSONObject();
        json.put("name", param.getName());
        if (inputValue instanceof Collection<?> collection) {
            JSONArray array = new JSONArray();
            collection.stream().map(String::valueOf).forEach(array::add);
            json.put("value", array);
        } else if (inputValue instanceof Object[] arrayInput) {
            JSONArray array = new JSONArray();
            Arrays.stream(arrayInput).map(String::valueOf).forEach(array::add);
            json.put("value", array);
        } else {
            json.put("value", String.valueOf(inputValue));
        }

        StaplerRequest2 request =
                Optional.ofNullable(Stapler.getCurrentRequest2()).orElse(UNAVAILABLE_STAPLER_REQUEST);
        try {
            return param.createValue(request, json);
        } catch (AbstractMethodError e) {
            log.debug(
                    "{} parameter '{}' does not override form submission createValue; trying fallback",
                    param.getClass().getSimpleName(),
                    param.getName());
            return null;
        } catch (RuntimeException e) {
            log.warn(
                    "{} parameter '{}' form conversion failed; trying fallback",
                    param.getClass().getSimpleName(),
                    param.getName());
            log.debug(
                    "Form parameter conversion exception type for '{}': {}",
                    param.getName(),
                    e.getClass().getName());
            return null;
        }
    }

    private static String toCliStringValue(Object inputValue) {
        if (inputValue instanceof Collection<?> collection) {
            return collection.stream().map(String::valueOf).collect(Collectors.joining(","));
        }
        if (inputValue instanceof Object[] array) {
            return Arrays.stream(array).map(String::valueOf).collect(Collectors.joining(","));
        }
        return String.valueOf(inputValue);
    }
}
