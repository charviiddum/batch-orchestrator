package com.batchforge.job;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Minimal {@code {{field}}} templating over a JSON object. Missing or null fields are an error,
 * so a malformed dataset is rejected at submission time instead of failing on the provider.
 */
public final class PromptTemplate {

    public static final String DEFAULT = "{{prompt}}";
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([A-Za-z0-9_]+)\\s*}}");

    private PromptTemplate() {
    }

    public static Set<String> variables(String template) {
        Set<String> names = new LinkedHashSet<>();
        Matcher m = VARIABLE.matcher(template);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    public static String render(String template, JsonNode input) {
        Matcher m = VARIABLE.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String field = m.group(1);
            JsonNode value = input.get(field);
            if (value == null || value.isNull()) {
                throw new IllegalArgumentException("missing field '" + field + "'");
            }
            String text = value.isValueNode() ? value.asText() : value.toString();
            m.appendReplacement(out, Matcher.quoteReplacement(text));
        }
        m.appendTail(out);
        return out.toString();
    }
}
