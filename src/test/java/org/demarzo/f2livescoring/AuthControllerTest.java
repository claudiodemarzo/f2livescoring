package org.demarzo.f2livescoring;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthControllerTest {

    @Nested
    @SpringBootTest
    @AutoConfigureMockMvc
    class SecurityEnabledAuthTests {

        private static final String ADMIN_KEY = "test-admin-key";
        private static final String HEAD_JUDGE_KEY = "test-head-judge-key";
        private static final String JUDGE_KEY = "test-judge-key";

        @Autowired
        private MockMvc mockMvc;

        @Test
        void authMeResolvesPublicJudgeHeadJudgeAndAdminRoles() throws Exception {
            mockMvc.perform(get("/api/v1/auth/me"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.role").value("PUBLIC"))
                    .andExpect(jsonPath("$.securityEnabled").value(true))
                    .andExpect(jsonPath("$.canJudge").value(false))
                    .andExpect(jsonPath("$.canHeadJudge").value(false))
                    .andExpect(jsonPath("$.canAdmin").value(false));

            mockMvc.perform(get("/api/v1/auth/me")
                            .header("X-API-Key", JUDGE_KEY)
                            .header("X-Judge-Code", "J-07"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.role").value("JUDGE"))
                    .andExpect(jsonPath("$.judgeCode").value("J-07"))
                    .andExpect(jsonPath("$.actor").value("Judge:J-07"))
                    .andExpect(jsonPath("$.securityEnabled").value(true))
                    .andExpect(jsonPath("$.canJudge").value(true))
                    .andExpect(jsonPath("$.canHeadJudge").value(false))
                    .andExpect(jsonPath("$.canAdmin").value(false));

            mockMvc.perform(get("/api/v1/auth/me")
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .header("X-Judge-Code", "HJ-01"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.role").value("HEAD_JUDGE"))
                    .andExpect(jsonPath("$.judgeCode").value("HJ-01"))
                    .andExpect(jsonPath("$.canJudge").value(true))
                    .andExpect(jsonPath("$.canHeadJudge").value(true))
                    .andExpect(jsonPath("$.canAdmin").value(false));

            mockMvc.perform(get("/api/v1/auth/me")
                            .header("Authorization", "Bearer " + ADMIN_KEY))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.role").value("ADMIN"))
                    .andExpect(jsonPath("$.canJudge").value(true))
                    .andExpect(jsonPath("$.canHeadJudge").value(true))
                    .andExpect(jsonPath("$.canAdmin").value(true));

            mockMvc.perform(get("/api/v1/auth/me")
                            .header("X-API-Key", "invalid-key"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.status").value(401));
        }

        @Test
        void unknownApiRouteStillReturns404JsonErrorDto() throws Exception {
            mockMvc.perform(get("/api/v1/does-not-exist"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.status").value(404))
                    .andExpect(jsonPath("$.path").value("/api/v1/does-not-exist"));
        }
    }

    @Nested
    @SpringBootTest
    @AutoConfigureMockMvc
    @TestPropertySource(properties = "f2.security.enabled=false")
    class SecurityDisabledAuthTests {

        @Autowired
        private MockMvc mockMvc;

        @Test
        void authMeGrantsAdminWhenSecurityDisabled() throws Exception {
            mockMvc.perform(get("/api/v1/auth/me")
                            .header("X-Judge-Code", "J-99"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.role").value("ADMIN"))
                    .andExpect(jsonPath("$.securityEnabled").value(false))
                    .andExpect(jsonPath("$.judgeCode").value("J-99"))
                    .andExpect(jsonPath("$.canJudge").value(true))
                    .andExpect(jsonPath("$.canHeadJudge").value(true))
                    .andExpect(jsonPath("$.canAdmin").value(true));
        }
    }
}
