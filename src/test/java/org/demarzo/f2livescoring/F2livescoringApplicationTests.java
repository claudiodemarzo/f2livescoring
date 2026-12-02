package org.demarzo.f2livescoring;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class F2livescoringApplicationTests {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void contextLoadsWithFlywaySeededMovementsAndOpenApiDocs() throws Exception {
        // Verify Flyway V1 + V2 ran and seeded 65 standard F2 movements
        mockMvc.perform(get("/api/v1/movements"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(greaterThanOrEqualTo(50))));

        // Verify singleton EventConfig initialized by V1
        mockMvc.perform(get("/api/v1/event-config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("F2 Live Competition"))
                .andExpect(jsonPath("$.scoringSystem").value("LOW_POINT"));

        // Verify OpenAPI v3 JSON specification is exposed
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("F2LiveScoring API"));
    }
}
