package com.rigour.sales;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import com.rigour.sales.infrastructure.persistence.JdbcSalesVoiceProfileRepository;

@SpringBootTest
@DirtiesContext
class SalesApplicationTests {
    // This context-only fixture has an empty H2 schema. Voice processing runs against MySQL in its integration tests.
    @MockitoBean JdbcSalesVoiceProfileRepository voices;

    @Test
    void contextLoads() { }
}
