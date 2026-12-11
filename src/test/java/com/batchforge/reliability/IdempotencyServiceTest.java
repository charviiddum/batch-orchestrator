package com.batchforge.reliability;

import java.math.BigDecimal;

import com.batchforge.config.SubmissionProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyServiceTest {

    private final IdempotencyService v1 = service(1);

    @Test
    void sameRequestGivesSameKey() {
        String a = v1.key("mock-gpt", "hello", 256, new BigDecimal("0.0"));
        String b = v1.key("mock-gpt", "hello", 256, new BigDecimal("0.00"));
        assertThat(a).isEqualTo(b).hasSize(64).matches("[0-9a-f]{64}");
    }

    @Test
    void anyOutputAffectingParameterChangesTheKey() {
        String base = v1.key("mock-gpt", "hello", 256, BigDecimal.ZERO);
        assertThat(v1.key("other-model", "hello", 256, BigDecimal.ZERO)).isNotEqualTo(base);
        assertThat(v1.key("mock-gpt", "hello!", 256, BigDecimal.ZERO)).isNotEqualTo(base);
        assertThat(v1.key("mock-gpt", "hello", 128, BigDecimal.ZERO)).isNotEqualTo(base);
        assertThat(v1.key("mock-gpt", "hello", 256, new BigDecimal("0.7"))).isNotEqualTo(base);
    }

    @Test
    void cacheVersionInvalidatesKeys() {
        assertThat(service(2).key("mock-gpt", "hello", 256, BigDecimal.ZERO))
                .isNotEqualTo(v1.key("mock-gpt", "hello", 256, BigDecimal.ZERO));
    }

    private static IdempotencyService service(int cacheVersion) {
        return new IdempotencyService(new ObjectMapper(),
                new SubmissionProperties(1000, 1000, cacheVersion, "mock-gpt", 5, 3, 256));
    }
}
