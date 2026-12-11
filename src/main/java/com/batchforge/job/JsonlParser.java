package com.batchforge.job;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import com.batchforge.common.ValidationException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import org.springframework.stereotype.Component;

/**
 * Parses and validates a JSONL upload. Every line must be a JSON object that renders the prompt template
 * to a non-blank prompt. Blank lines are skipped. Any invalid line rejects the whole upload, with up to
 * {@value #MAX_REPORTED_ERRORS} line-numbered errors.
 */
@Component
public class JsonlParser {

    static final int MAX_REPORTED_ERRORS = 20;

    public record ParsedLine(int lineNo, JsonNode input, String prompt) {
    }

    private final ObjectReader reader;

    public JsonlParser(ObjectMapper mapper) {
        // Reject lines like {"prompt":"x"} garbage instead of silently ignoring trailing tokens.
        this.reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    public List<ParsedLine> parse(InputStream in, String template, int maxLines, int maxPromptChars) {
        if (PromptTemplate.variables(template).isEmpty()) {
            throw new ValidationException("promptTemplate must reference at least one field, e.g. {{prompt}}");
        }
        List<ParsedLine> lines = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        int errorCount = 0;
        try (BufferedReader lineReader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String raw;
            int lineNo = 0;
            while ((raw = lineReader.readLine()) != null) {
                lineNo++;
                if (raw.isBlank()) {
                    continue;
                }
                if (lines.size() + errorCount >= maxLines) {
                    throw new ValidationException("Dataset exceeds the maximum of " + maxLines + " lines");
                }
                String error = null;
                try {
                    JsonNode node = reader.readTree(raw);
                    if (node == null || !node.isObject()) {
                        error = "not a JSON object";
                    } else {
                        String prompt = PromptTemplate.render(template, node);
                        if (prompt.isBlank()) {
                            error = "rendered prompt is blank";
                        } else if (prompt.length() > maxPromptChars) {
                            error = "rendered prompt exceeds " + maxPromptChars + " characters";
                        } else {
                            lines.add(new ParsedLine(lineNo, node, prompt));
                        }
                    }
                } catch (JsonProcessingException e) {
                    error = "invalid JSON (" + e.getOriginalMessage() + ")";
                } catch (IllegalArgumentException e) {
                    error = e.getMessage();
                }
                if (error != null) {
                    errorCount++;
                    if (errors.size() < MAX_REPORTED_ERRORS) {
                        errors.add("line " + lineNo + ": " + error);
                    }
                }
            }
        } catch (IOException e) {
            throw new ValidationException("Could not read uploaded file: " + e.getMessage());
        }
        if (errorCount > 0) {
            throw new ValidationException(errorCount + " invalid line(s) in dataset", errors);
        }
        if (lines.isEmpty()) {
            throw new ValidationException("Dataset is empty");
        }
        return lines;
    }
}
