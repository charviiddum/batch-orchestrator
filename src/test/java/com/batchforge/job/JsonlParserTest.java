package com.batchforge.job;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import com.batchforge.common.ValidationException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class JsonlParserTest {

    private final JsonlParser parser = new JsonlParser(new ObjectMapper());

    @Test
    void parsesValidLinesAndSkipsBlankOnes() {
        List<JsonlParser.ParsedLine> lines = parse("""
                {"id":"1","prompt":"a"}

                {"id":"2","prompt":"b"}
                """, PromptTemplate.DEFAULT, 100);
        assertThat(lines).extracting(JsonlParser.ParsedLine::prompt).containsExactly("a", "b");
        assertThat(lines).extracting(JsonlParser.ParsedLine::lineNo).containsExactly(1, 3);
    }

    @Test
    void reportsEveryInvalidLine() {
        ValidationException e = catchThrowableOfType(ValidationException.class, () -> parse("""
                {"prompt":"ok"}
                {"prompt":"x"} trailing
                "just a string"
                {"prompt":null}
                {"prompt":"   "}
                """, PromptTemplate.DEFAULT, 100));
        assertThat(e.getMessage()).startsWith("4 invalid line(s)");
        assertThat(e.details()).hasSize(4);
        assertThat(e.details().get(0)).startsWith("line 2: invalid JSON");
        assertThat(e.details().get(1)).isEqualTo("line 3: not a JSON object");
        assertThat(e.details().get(2)).isEqualTo("line 4: missing field 'prompt'");
        assertThat(e.details().get(3)).isEqualTo("line 5: rendered prompt is blank");
    }

    @Test
    void enforcesLimits() {
        assertThat(catchThrowableOfType(ValidationException.class,
                () -> parse("{\"prompt\":\"a\"}\n{\"prompt\":\"b\"}\n{\"prompt\":\"c\"}", PromptTemplate.DEFAULT, 2))
                .getMessage()).contains("maximum of 2 lines");
        assertThat(catchThrowableOfType(ValidationException.class,
                () -> parse("", PromptTemplate.DEFAULT, 2)).getMessage()).isEqualTo("Dataset is empty");
        assertThat(catchThrowableOfType(ValidationException.class,
                () -> parse("{\"prompt\":\"a\"}", "no variables", 2)).getMessage()).contains("promptTemplate");
    }

    @Test
    void rendersTemplatesWithNonStringValues() {
        List<JsonlParser.ParsedLine> lines = parse("{\"n\":3,\"tags\":[\"a\",\"b\"]}",
                "n={{n}} tags={{ tags }}", 10);
        assertThat(lines.get(0).prompt()).isEqualTo("n=3 tags=[\"a\",\"b\"]");
    }

    @Test
    void templateValuesAreInsertedLiterally() {
        List<JsonlParser.ParsedLine> lines = parse("{\"prompt\":\"cost is $5 \\\\ {{x}}\"}", "{{prompt}}", 10);
        assertThat(lines.get(0).prompt()).isEqualTo("cost is $5 \\ {{x}}");
    }

    private List<JsonlParser.ParsedLine> parse(String content, String template, int maxLines) {
        return parser.parse(new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)), template, maxLines,
                10_000);
    }
}
