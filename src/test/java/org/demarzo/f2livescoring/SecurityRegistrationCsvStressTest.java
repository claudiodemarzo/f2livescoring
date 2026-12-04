package org.demarzo.f2livescoring;

import org.demarzo.f2livescoring.config.F2Properties;
import org.demarzo.f2livescoring.dto.ArenaDtos.ArenaRequest;
import org.demarzo.f2livescoring.dto.AthleteDtos.AthleteRequest;
import org.demarzo.f2livescoring.dto.DivisionDtos.DivisionRequest;
import org.demarzo.f2livescoring.dto.HeatDtos.AssignLaneRequest;
import org.demarzo.f2livescoring.dto.HeatDtos.HeatRequest;
import org.demarzo.f2livescoring.dto.HeatDtos.LiveLaneUpdateRequest;
import org.demarzo.f2livescoring.dto.HeatDtos.TimerActionRequest;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteRequest;
import org.demarzo.f2livescoring.dto.ParticipantDtos.MemberInput;
import org.demarzo.f2livescoring.dto.ParticipantDtos.RegisterParticipantRequest;
import org.demarzo.f2livescoring.dto.WorkoutDtos.WorkoutBlockRequest;
import org.demarzo.f2livescoring.dto.WorkoutDtos.WorkoutRequest;
import org.demarzo.f2livescoring.exception.UnauthorizedException;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.repository.JudgeNoteRepository;
import org.demarzo.f2livescoring.repository.ParticipantRepository;
import org.demarzo.f2livescoring.security.*;
import org.demarzo.f2livescoring.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.converter.StringMessageConverter;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Round 1 Security, Auth, STOMP, Registration, CSV & Schema Parity Stress Test Suite.
 *
 * Tests both regression invariants (passing) and confirmed vulnerabilities / bugs (failing until fixed).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SecurityRegistrationCsvStressTest {

    private static final String ADMIN_KEY = "test-admin-key";
    private static final String HEAD_JUDGE_KEY = "test-head-judge-key";
    private static final String JUDGE_KEY = "test-judge-key";

    @LocalServerPort
    private int port;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private F2Properties f2Properties;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private DivisionService divisionService;

    @Autowired
    private ParticipantService participantService;

    @Autowired
    private ParticipantRepository participantRepository;

    @Autowired
    private WorkoutService workoutService;

    @Autowired
    private ArenaService arenaService;

    @Autowired
    private HeatService heatService;

    @Autowired
    private JudgeNoteRepository judgeNoteRepository;

    @BeforeEach
    void resetDatabaseAndSecurityState() {
        f2Properties.getSecurity().setEnabled(true);
        f2Properties.getSecurity().setAdminKey(ADMIN_KEY);
        f2Properties.getSecurity().setHeadJudgeKey(HEAD_JUDGE_KEY);
        f2Properties.getSecurity().setJudgeKey(JUDGE_KEY);
        AuthContext.clear();

        jdbcTemplate.execute("DELETE FROM appeal");
        jdbcTemplate.execute("DELETE FROM score_audit_log");
        jdbcTemplate.execute("DELETE FROM score");
        jdbcTemplate.execute("UPDATE broadcast_state SET active_scene = 'IDLE', active_heat_id = NULL, active_division_id = NULL, active_slide_id = NULL, ticker_text = NULL WHERE id = 1");
        jdbcTemplate.execute("DELETE FROM broadcast_slide");
        jdbcTemplate.execute("DELETE FROM judge_note");
        jdbcTemplate.execute("DELETE FROM announcement");
        jdbcTemplate.execute("DELETE FROM heat_lane");
        jdbcTemplate.execute("DELETE FROM heat");
        jdbcTemplate.execute("DELETE FROM workout_block_movement");
        jdbcTemplate.execute("DELETE FROM workout_block");
        jdbcTemplate.execute("DELETE FROM workout");
        jdbcTemplate.execute("DELETE FROM participant_member");
        jdbcTemplate.execute("DELETE FROM participant");
        jdbcTemplate.execute("DELETE FROM athlete");
        jdbcTemplate.execute("DELETE FROM division");
        jdbcTemplate.execute("DELETE FROM arena");
        jdbcTemplate.execute("DELETE FROM judge");
        jdbcTemplate.execute("DELETE FROM custom_registration_field");
        jdbcTemplate.execute("DELETE FROM movement WHERE id > 65");
        jdbcTemplate.execute("""
                UPDATE event_config SET
                    name = 'F2 Live Competition',
                    description = 'Open-source self-hosted Functional Fitness competition',
                    location = NULL,
                    start_date = NULL,
                    end_date = NULL,
                    registration_open = TRUE,
                    registration_start_date = NULL,
                    registration_end_date = NULL,
                    waiver_text = NULL,
                    rulebook_url = NULL,
                    rulebook_text = NULL,
                    scoring_system = 'LOW_POINT',
                    high_point_table_json = NULL,
                    high_point_max = 100,
                    high_point_step = 5,
                    tiebreak_strategy = 'COUNTBACK_THEN_LAST_WORKOUT',
                    auto_validate_scores = TRUE,
                    require_athlete_confirmation = FALSE,
                    leaderboard_frozen = FALSE,
                    frozen_after_event_number = NULL,
                    brand_primary_color = '#FF5722',
                    brand_secondary_color = '#111827',
                    logo_url = NULL
                WHERE id = 1
                """);
    }

    @AfterEach
    void restoreSecurityState() {
        f2Properties.getSecurity().setEnabled(true);
        AuthContext.clear();
    }

    // =========================================================================
    // 1. REST AUTH, RBAC, HEADER HANDLING & THREADLOCAL ISOLATION
    // =========================================================================

    @Test
    @DisplayName("REST Auth: Bearer token (case-insensitive), whitespace trimming, invalid keys & RBAC hierarchy")
    void restAuthHeadersAndRbacMatrixEnforced() throws Exception {
        // Bearer token works (standard & lowercase scheme, trimmed whitespace)
        mockMvc.perform(post("/api/v1/divisions")
                        .header("Authorization", "Bearer " + ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Bearer Div\"}"))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/api/v1/divisions")
                        .header("Authorization", "bearer   " + ADMIN_KEY + "  ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Lowercase Bearer Div\"}"))
                .andExpect(status().isCreated());

        // Malformed / blank headers on protected endpoints must return 401
        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Blank Key Div\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/divisions")
                        .header("Authorization", "Bearer    ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Blank Bearer Div\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/divisions")
                        .header("Authorization", "Basic dXNlcjpwYXNz")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Basic Auth Div\"}"))
                .andExpect(status().isUnauthorized());

        // Invalid X-API-Key takes precedence over valid Authorization Bearer and fails with 401
        mockMvc.perform(get("/api/v1/event-config")
                        .header("X-API-Key", "invalid-key")
                        .header("Authorization", "Bearer " + ADMIN_KEY))
                .andExpect(status().isUnauthorized());

        // Role escalation checks: JUDGE cannot access HEAD_JUDGE or ADMIN endpoints
        mockMvc.perform(post("/api/v1/announcements")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"T\",\"message\":\"M\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"activeScene\":\"IDLE\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/judges")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"A\",\"surname\":\"B\"}"))
                .andExpect(status().isForbidden());

        // HEAD_JUDGE cannot access ADMIN-only endpoints
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Hijack\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\":true}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType("text/csv")
                        .content("division,display_name\nDiv,A\n"))
                .andExpect(status().isForbidden());

        // JUDGE endpoints block PUBLIC (401) and allow JUDGE/HEAD_JUDGE/ADMIN (200)
        mockMvc.perform(get("/api/v1/judges")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/judges").header("X-API-Key", JUDGE_KEY)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/judge-notes")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/judge-notes").header("X-API-Key", JUDGE_KEY)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/appeals")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/appeals").header("X-API-Key", JUDGE_KEY)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/participants/export-csv")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/participants/export-csv").header("X-API-Key", JUDGE_KEY)).andExpect(status().isOk());
    }

    @Test
    @DisplayName("REST Auth: X-Judge-Code of a Head Judge with JUDGE API key must NOT escalate role to HEAD_JUDGE")
    void judgeCodeSpoofingCannotEscalateRole() throws Exception {
        // Create a real head judge in the roster
        mockMvc.perform(post("/api/v1/judges")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Chief\",\"surname\":\"Judge\",\"code\":\"HJ-BOSS\",\"headJudge\":true}"))
                .andExpect(status().isCreated());

        // Attempt to use JUDGE key + Head Judge's X-Judge-Code on a HEAD_JUDGE endpoint -> must still be 403
        mockMvc.perform(post("/api/v1/announcements")
                        .header("X-API-Key", JUDGE_KEY)
                        .header("X-Judge-Code", "HJ-BOSS")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Spoofed\",\"message\":\"Should fail\"}"))
                .andExpect(status().isForbidden());

        // Unauthenticated + Head Judge's X-Judge-Code -> must be 401
        mockMvc.perform(get("/api/v1/judge-notes")
                        .header("X-Judge-Code", "HJ-BOSS"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("REST Auth: F2_SECURITY_ENABLED=false grants local ADMIN without API keys and ignores bad keys")
    void securityDisabledModeAllowsAdminWithoutKey() throws Exception {
        f2Properties.getSecurity().setEnabled(false);
        try {
            // Unauthenticated ADMIN action succeeds
            mockMvc.perform(post("/api/v1/divisions")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"name\":\"Open Mode Div\"}"))
                    .andExpect(status().isCreated());

            // Even bogus API key does not reject when security is disabled
            mockMvc.perform(get("/api/v1/judge-notes")
                            .header("X-API-Key", "nonsense-key"))
                    .andExpect(status().isOk());

            AuthPrincipal resolved = apiKeyService.resolve(null, null, "J-01", null);
            assertThat(resolved.role()).isEqualTo(Role.ADMIN);
            assertThat(resolved.actor()).isEqualTo("Judge:J-01");
        } finally {
            f2Properties.getSecurity().setEnabled(true);
        }
    }

    @Test
    @DisplayName("REST Auth: ApiKeyService rejects blank configured keys and partial/length-mismatched keys")
    void apiKeyServiceMatchingEdgeCases() {
        F2Properties props = new F2Properties();
        props.getSecurity().setEnabled(true);
        props.getSecurity().setAdminKey("super-secret-admin-key-12345");
        props.getSecurity().setHeadJudgeKey("");
        props.getSecurity().setJudgeKey("   ");
        ApiKeyService svc = new ApiKeyService(props);

        // Exact match works
        assertThat(svc.resolve("super-secret-admin-key-12345", null, null, null).role()).isEqualTo(Role.ADMIN);
        // Blank configured keys must never match anything
        assertThatThrownBy(() -> svc.resolve("any-key", null, null, null))
                .isInstanceOf(UnauthorizedException.class);
        // Prefix/suffix/case mismatch must fail
        assertThatThrownBy(() -> svc.resolve("super-secret-admin-key-1234", null, null, null))
                .isInstanceOf(UnauthorizedException.class);
        assertThatThrownBy(() -> svc.resolve("SUPER-SECRET-ADMIN-KEY-12345", null, null, null))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    @DisplayName("Concurrency: AuthContext ThreadLocal never leaks across pooled Tomcat worker threads")
    void authContextDoesNotLeakAcrossPooledTomcatThreads() throws Exception {
        HttpClient client = HttpClient.newBuilder().build();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        int iterations = 120;
        AtomicInteger leaksDetected = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < iterations; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                try {
                    if (idx % 3 == 0) {
                        // ADMIN request (some succeed, some trigger 404/400 exceptions inside controller)
                        String path = (idx % 6 == 0) ? "/api/v1/divisions/999999" : "/api/v1/judge-notes";
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + path))
                                .header("X-API-Key", ADMIN_KEY)
                                .GET()
                                .build();
                        client.send(req, HttpResponse.BodyHandlers.ofString());
                    } else if (idx % 3 == 1) {
                        // Invalid key -> 401 inside ApiKeyAuthFilter
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/api/v1/judge-notes"))
                                .header("X-API-Key", "bad-key")
                                .GET()
                                .build();
                        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                        if (resp.statusCode() != 401) {
                            leaksDetected.incrementAndGet();
                        }
                    } else {
                        // Unauthenticated request to JUDGE-protected endpoint -> MUST always be 401
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/api/v1/judge-notes"))
                                .GET()
                                .build();
                        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                        if (resp.statusCode() != 401) {
                            leaksDetected.incrementAndGet();
                        }
                    }
                } catch (Exception e) {
                    leaksDetected.incrementAndGet();
                }
            }));
        }

        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        assertThat(leaksDetected.get()).isZero();
    }

    // --- CONFIRMED REST SECURITY / AUTH BUGS ---

    @Test
    @DisplayName("BUG-1 [CRITICAL]: Public GET /api/v1/participants/by-code/{code} leaks secret confirmationPin")
    void publicLookupByCheckInCodeMustNotLeakConfirmationPin() throws Exception {
        long divId = createDivision("Pin Leak Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode created = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Alice", "surname": "Secret", "gender": "FEMALE"}}]
                }
                """.formatted(divId));
        long participantId = created.get("id").asLong();
        String expectedPin = created.get("confirmationPin").asText();
        assertThat(expectedPin).matches("\\d{4}");

        // Public GET /api/v1/participants/{id} properly hides confirmationPin
        JsonNode publicParticipant = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/participants/{id}", participantId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        assertThat(publicParticipant.get("confirmationPin").isNull()).isTrue();

        // Attacker pivots using checkInCode to /by-code/{checkInCode} without any API key
        String checkInCode = created.get("checkInCode").asText();
        MvcResult byCodeRes = mockMvc.perform(get("/api/v1/participants/by-code/{code}", checkInCode))
                .andReturn();
        int status = byCodeRes.getResponse().getStatus();

        // Must either require auth (401/403) OR hide confirmationPin for public callers
        if (status == 200) {
            JsonNode body = objectMapper.readTree(byCodeRes.getResponse().getContentAsString());
            assertThat(body.get("confirmationPin").isNull())
                    .as("Unauthenticated GET /api/v1/participants/by-code/{code} leaked confirmationPin=%s",
                            body.get("confirmationPin"))
                    .isTrue();
        } else {
            assertThat(status).isIn(401, 403);
        }
    }

    @Test
    @DisplayName("BUG-2 [CRITICAL]: Public checkInCode exposed on GET /api/v1/participants allows unauthorized appeal creation")
    void publicParticipantsEndpointMustNotExposeCredentialUsableForUnauthorizedAppeals() throws Exception {
        long divId = createDivision("Appeal Auth Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Victim", "surname": "Athlete", "gender": "MALE"}}]
                }
                """.formatted(divId));
        long participantId = p.get("id").asLong();
        long blockId = createPublishedWorkoutWithSingleBlock(divId, 1, "WOD 1", true);
        JsonNode score = postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId": %d, "workoutBlockId": %d, "reps": 150}
                """.formatted(participantId, blockId));
        long scoreId = score.get("id").asLong();

        // Unauthenticated attacker scrapes public participant list
        JsonNode publicParticipant = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/participants/{id}", participantId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        JsonNode exposedCode = publicParticipant.get("checkInCode");

        // If checkInCode is publicly exposed, it must NOT be accepted as an appeal credential!
        if (exposedCode != null && !exposedCode.isNull() && !exposedCode.asText().isBlank()) {
            mockMvc.perform(post("/api/v1/appeals")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {
                                      "scoreId": %d,
                                      "reason": "Unauthorized protest using publicly scraped checkInCode",
                                      "participantPin": "%s"
                                    }
                                    """.formatted(scoreId, exposedCode.asText())))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    @DisplayName("BUG-3 [HIGH]: Missing @RequireRole(Role.JUDGE) on GET /api/v1/appeals/{id}")
    void unauthenticatedGetAppealByIdMustBeRejected() throws Exception {
        long divId = createDivision("Appeal IDOR Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Bob", "surname": "Protest", "gender": "MALE"}}]
                }
                """.formatted(divId));
        long blockId = createPublishedWorkoutWithSingleBlock(divId, 1, "WOD 1", true);
        JsonNode score = postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId": %d, "workoutBlockId": %d, "reps": 100}
                """.formatted(p.get("id").asLong(), blockId));
        JsonNode appeal = postJson("/api/v1/appeals", JUDGE_KEY, """
                {"scoreId": %d, "reason": "Private protest note"}
                """.formatted(score.get("id").asLong()));
        long appealId = appeal.get("id").asLong();

        // List endpoint properly requires JUDGE (401 for PUBLIC)
        mockMvc.perform(get("/api/v1/appeals")).andExpect(status().isUnauthorized());

        // Single-item endpoint GET /api/v1/appeals/{id} must also require JUDGE (not 200 OK!)
        mockMvc.perform(get("/api/v1/appeals/{id}", appealId))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("BUG-4 [HIGH]: Public GET /api/v1/workouts/{id} leaks DRAFT and future releaseAt workouts")
    void publicGetWorkoutByIdMustNotExposeDraftOrUnreleasedWorkout() throws Exception {
        long divId = createDivision("Secret WOD Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode draftWorkout = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Top Secret Final WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "DRAFT",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId));
        long draftId = draftWorkout.get("id").asLong();

        Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS);
        JsonNode futureWorkout = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Scheduled Future WOD",
                  "eventNumber": 2,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "releaseAt": "%s",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId, tomorrow.toString()));
        long futureId = futureWorkout.get("id").asLong();

        // List endpoint hides both from public
        mockMvc.perform(get("/api/v1/workouts?divisionId=" + divId + "&includeDrafts=true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Direct GET by ID must also hide DRAFT and future releaseAt workouts from public!
        int draftStatus = mockMvc.perform(get("/api/v1/workouts/{id}", draftId))
                .andReturn().getResponse().getStatus();
        assertThat(draftStatus)
                .as("Public GET /api/v1/workouts/{id} must not return 200 for a DRAFT workout")
                .isIn(403, 404);

        int futureStatus = mockMvc.perform(get("/api/v1/workouts/{id}", futureId))
                .andReturn().getResponse().getStatus();
        assertThat(futureStatus)
                .as("Public GET /api/v1/workouts/{id} must not return 200 for an unreleased future workout")
                .isIn(403, 404);
    }

    @Test
    @DisplayName("BUG-5 [HIGH]: Public GET /api/v1/scores, /{id}, and /export-csv leak hidden (scoresRevealed=false) and frozen scores")
    void publicScoreEndpointsMustRespectScoresRevealedFalseAndLeaderboardFreeze() throws Exception {
        long divId = createDivision("Hidden Scores Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Hidden Score Athlete", "waiverAccepted": true}
                """.formatted(divId));
        long participantId = p.get("id").asLong();

        // Workout with scoresRevealed = false
        JsonNode hiddenWorkout = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Unrevealed WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "scoresRevealed": false,
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId));
        long workoutId = hiddenWorkout.get("id").asLong();
        long blockId = hiddenWorkout.get("blocks").get(0).get("id").asLong();

        JsonNode score = postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId": %d, "workoutBlockId": %d, "reps": 222}
                """.formatted(participantId, blockId));
        long scoreId = score.get("id").asLong();

        // Public leaderboard properly hides unrevealed workout
        mockMvc.perform(get("/api/v1/leaderboard/division/{divId}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(0)));

        // Public GET /api/v1/scores must NOT leak scores from an unrevealed workout
        mockMvc.perform(get("/api/v1/scores?workoutId=" + workoutId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Public GET /api/v1/scores/{id} must NOT leak an unrevealed score
        int singleStatus = mockMvc.perform(get("/api/v1/scores/{id}", scoreId))
                .andReturn().getResponse().getStatus();
        assertThat(singleStatus).isIn(403, 404);

        // Public GET /api/v1/scores/export-csv must NOT leak unrevealed scores
        MvcResult csvRes = mockMvc.perform(get("/api/v1/scores/export-csv?workoutId=" + workoutId))
                .andReturn();
        if (csvRes.getResponse().getStatus() == 200) {
            assertThat(csvRes.getResponse().getContentAsString())
                    .doesNotContain("Hidden Score Athlete")
                    .doesNotContain("222");
        } else {
            assertThat(csvRes.getResponse().getStatus()).isIn(401, 403, 404);
        }
    }

    @Test
    @DisplayName("BUG-5b [HIGH]: Public GET /api/v1/scores & /export-csv leak scores when leaderboardFrozen=true")
    void publicScoreEndpointsMustRespectLeaderboardFreeze() throws Exception {
        long divId = createDivision("Frozen Scores Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Frozen Athlete", "waiverAccepted": true}
                """.formatted(divId));
        JsonNode w = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Frozen Final WOD",
                  "eventNumber": 2,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "scoresRevealed": true,
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId));
        long workoutId = w.get("id").asLong();
        long blockId = w.get("blocks").get(0).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId": %d, "workoutBlockId": %d, "reps": 333}
                """.formatted(p.get("id").asLong(), blockId));

        // Freeze leaderboard after event 1 -> event 2 scores must be hidden from public
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\": true, \"frozenAfterEventNumber\": 1}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/scores?workoutId=" + workoutId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        MvcResult csvRes = mockMvc.perform(get("/api/v1/scores/export-csv?workoutId=" + workoutId))
                .andReturn();
        if (csvRes.getResponse().getStatus() == 200) {
            assertThat(csvRes.getResponse().getContentAsString()).doesNotContain("333");
        } else {
            assertThat(csvRes.getResponse().getStatus()).isIn(401, 403, 404);
        }
    }

    @Test
    @DisplayName("BUG-6 [HIGH]: Public GET /api/v1/speaker/heat/{heatId} hardcodes includeUnpublished=true, bypassing leaderboard freeze")
    void publicSpeakerBriefingMustRespectLeaderboardFreezeAndHiddenScores() throws Exception {
        long divId = createDivision("Speaker Freeze Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Frozen Leader", "waiverAccepted": true}
                """.formatted(divId));
        long participantId = p.get("id").asLong();
        JsonNode w = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Final WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "scoresRevealed": true,
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId));
        long workoutId = w.get("id").asLong();
        long blockId = w.get("blocks").get(0).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId": %d, "workoutBlockId": %d, "reps": 300}
                """.formatted(participantId, blockId));

        long arenaId = createArena("Speaker Arena", 4);
        JsonNode heat = postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId": %d, "arenaId": %d, "heatNumber": 1, "name": "Heat 1"}
                """.formatted(workoutId, arenaId));
        long heatId = heat.get("id").asLong();
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + participantId + "}"))
                .andExpect(status().isOk());

        // Freeze leaderboard after event 0 -> public leaderboard has 0 columns and 0 points
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\": true, \"frozenAfterEventNumber\": 0}"))
                .andExpect(status().isOk());

        // Public call to speaker briefing must NOT leak frozen event 1 placements/scores!
        MvcResult speakerRes = mockMvc.perform(get("/api/v1/speaker/heat/{heatId}", heatId))
                .andReturn();
        if (speakerRes.getResponse().getStatus() == 200) {
            JsonNode body = objectMapper.readTree(speakerRes.getResponse().getContentAsString());
            JsonNode placements = body.get("lanes").get(0).get("priorPlacements");
            assertThat(placements.size())
                    .as("Public /api/v1/speaker/heat/{heatId} leaked frozen workout placements: %s", placements)
                    .isZero();
        } else {
            assertThat(speakerRes.getResponse().getStatus()).isIn(401, 403);
        }
    }

    @Test
    @DisplayName("BUG-7 [MEDIUM]: Public GET /api/v1/heats/{id} leaks private judge codes protected by JudgeController")
    void publicHeatEndpointMustNotLeakJudgeCodes() throws Exception {
        long divId = createDivision("Heat JudgeCode Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Athlete 1", "waiverAccepted": true}
                """.formatted(divId));
        long workoutId = createPublishedWorkout(divId, 1, "WOD 1", true);
        long arenaId = createArena("Main Floor", 4);
        JsonNode judge = postJson("/api/v1/judges", HEAD_JUDGE_KEY, """
                {"name": "Secret", "surname": "Judge", "code": "JDG-PRIV-99"}
                """);
        JsonNode heat = postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId": %d, "arenaId": %d, "heatNumber": 1}
                """.formatted(workoutId, arenaId));
        long heatId = heat.get("id").asLong();
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p.get("id").asLong() + ",\"judgeId\":" + judge.get("id").asLong() + "}"))
                .andExpect(status().isOk());

        // JudgeController hides judge codes from public
        mockMvc.perform(get("/api/v1/judges/by-code/JDG-PRIV-99")).andExpect(status().isUnauthorized());

        // Public GET /api/v1/heats/{id} must NOT expose judgeCode in lane response!
        JsonNode publicHeat = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/heats/{id}", heatId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        JsonNode lane1JudgeCode = publicHeat.get("lanes").get(0).get("judgeCode");
        assertThat(lane1JudgeCode.isNull())
                .as("Public GET /api/v1/heats/{id} leaked private judgeCode=%s", lane1JudgeCode)
                .isTrue();
    }

    @Test
    @DisplayName("BUG-8 [MEDIUM]: Public GET /api/v1/participants/{id}/schedule leaks DRAFT workout heats")
    void publicParticipantScheduleMustNotLeakDraftWorkoutHeats() throws Exception {
        long divId = createDivision("Schedule Draft Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Sched Athlete", "waiverAccepted": true}
                """.formatted(divId));
        long participantId = p.get("id").asLong();

        JsonNode draftWod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Unreleased Secret Final",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "DRAFT",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId));
        long arenaId = createArena("Secret Arena", 4);
        JsonNode heat = postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId": %d, "arenaId": %d, "heatNumber": 1, "scheduledStartTime": "2026-12-01T10:00:00"}
                """.formatted(draftWod.get("id").asLong(), arenaId));
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heat.get("id").asLong())
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + participantId + "}"))
                .andExpect(status().isOk());

        // Public schedule call must NOT disclose DRAFT workout name/heats!
        mockMvc.perform(get("/api/v1/participants/{id}/schedule", participantId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.heats", hasSize(0)));
    }

    @Test
    @DisplayName("BUG-9 [HIGH]: JUDGE can bypass requireAthleteConfirmation=true by sending athleteConfirmed=true without athletePin")
    void judgeCannotBypassAthleteConfirmationPinBySendingAthleteConfirmedTrue() throws Exception {
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "PIN Enforced Event",
                                  "autoValidateScores": true,
                                  "requireAthleteConfirmation": true
                                }
                                """))
                .andExpect(status().isOk());

        long divId = createDivision("PIN Enforced Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Strict Athlete", "waiverAccepted": true}
                """.formatted(divId));
        long blockId = createPublishedWorkoutWithSingleBlock(divId, 1, "WOD 1", true);

        // Regular JUDGE omits athletePin but sets athleteConfirmed: true
        MvcResult res = mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "participantId": %d,
                                  "workoutBlockId": %d,
                                  "reps": 199,
                                  "athleteConfirmed": true
                                }
                                """.formatted(p.get("id").asLong(), blockId)))
                .andReturn();

        int status = res.getResponse().getStatus();
        if (status == 201 || status == 200) {
            JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
            assertThat(body.get("athleteConfirmed").asBoolean())
                    .as("JUDGE bypassed requireAthleteConfirmation without athletePin!")
                    .isFalse();
            assertThat(body.get("status").asText()).isNotEqualTo("VALIDATED");
        } else {
            assertThat(status).isIn(400, 403);
        }
    }

    // =========================================================================
    // 2. STOMP WEBSOCKET SECURITY
    // =========================================================================

    @Test
    @DisplayName("STOMP Security: invalid API key rejected on CONNECT; low-role/unauth SEND & SEND-header spoofing rejected")
    void stompConnectAndSendAuthorizationEnforced() throws Exception {
        long heatId = seedMinimalHeatForWs();

        // 1. Invalid API key on CONNECT must fail
        WebSocketStompClient badClient = createJsonStompClient();
        StompHeaders badHeaders = new StompHeaders();
        badHeaders.add(ApiKeyService.HEADER_API_KEY, "invalid-ws-key");
        assertThatThrownBy(() -> badClient.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                badHeaders,
                new StompSessionHandlerAdapter() {}
        ).get(5, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class);

        // 2. JUDGE cannot SEND to /app/heats/{id}/timer (requires HEAD_JUDGE)
        BlockingQueue<Throwable> judgeErrors = new LinkedBlockingQueue<>();
        StompSession judgeSession = connectStomp(JUDGE_KEY, judgeErrors);
        judgeSession.send("/app/heats/" + heatId + "/timer", new TimerActionRequest("start", 0));
        assertThat(judgeErrors.poll(5, TimeUnit.SECONDS)).isNotNull();

        // 3. PUBLIC cannot SEND to /app/heats/{id}/lanes/1/update even when spoofing X-API-Key on SEND frame
        BlockingQueue<Throwable> publicErrors = new LinkedBlockingQueue<>();
        StompSession publicSession = connectStomp(null, publicErrors);
        StompHeaders spoofedSendHeaders = new StompHeaders();
        spoofedSendHeaders.setDestination("/app/heats/" + heatId + "/lanes/1/update");
        spoofedSendHeaders.add(ApiKeyService.HEADER_API_KEY, ADMIN_KEY);
        publicSession.send(spoofedSendHeaders,
                new LiveLaneUpdateRequest(LaneLiveStatus.ACTIVE, 0, 1, 0, 99, null, null, null, null, null, null, null));
        assertThat(publicErrors.poll(5, TimeUnit.SECONDS)).isNotNull();

        // Verify lane reps were NOT modified by spoofed SEND
        mockMvc.perform(get("/api/v1/heats/{id}", heatId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes[0].currentReps").value(0));

        // 4. PUBLIC cannot SEND to /app/judge-notes
        BlockingQueue<Throwable> noteErrors = new LinkedBlockingQueue<>();
        StompSession publicNoteSession = connectStomp(null, noteErrors);
        publicNoteSession.send("/app/judge-notes", new JudgeNoteRequest(null, null, "Fake note", false, "Spoofer", null));
        assertThat(noteErrors.poll(5, TimeUnit.SECONDS)).isNotNull();
        assertThat(judgeNoteRepository.findAll()).isEmpty();
    }

    @Test
    @DisplayName("BUG-10 [CRITICAL]: Unauthenticated STOMP client can SEND directly to /topic/* broker destinations")
    void stompMustBlockUnauthenticatedDirectSendToTopics() throws Exception {
        // Legitimate spectator subscribed to /topic/announcements
        BlockingQueue<String> receivedBySpectator = new LinkedBlockingQueue<>();
        WebSocketStompClient spectatorClient = new WebSocketStompClient(new StandardWebSocketClient());
        spectatorClient.setMessageConverter(new StringMessageConverter());
        StompSession spectatorSession = spectatorClient.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                new StompHeaders(),
                new StompSessionHandlerAdapter() {}
        ).get(5, TimeUnit.SECONDS);

        spectatorSession.subscribe("/topic/announcements", new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return String.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                receivedBySpectator.offer((String) payload);
            }
        });
        Thread.sleep(250);

        // Unauthenticated attacker connects and SENDs directly to /topic/announcements
        BlockingQueue<Throwable> attackerErrors = new LinkedBlockingQueue<>();
        WebSocketStompClient attackerClient = new WebSocketStompClient(new StandardWebSocketClient());
        attackerClient.setMessageConverter(new StringMessageConverter());
        StompSession attackerSession = attackerClient.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                new StompHeaders(),
                new StompSessionHandlerAdapter() {
                    @Override
                    public void handleException(StompSession s, StompCommand c, StompHeaders h, byte[] p, Throwable ex) {
                        attackerErrors.offer(ex);
                    }

                    @Override
                    public void handleTransportError(StompSession s, Throwable ex) {
                        attackerErrors.offer(ex);
                    }
                }
        ).get(5, TimeUnit.SECONDS);

        attackerSession.send("/topic/announcements", "{\"title\":\"FORGED\",\"message\":\"Evacuate arena\"}");

        String forgedMsg = receivedBySpectator.poll(1500, TimeUnit.MILLISECONDS);
        Throwable err = attackerErrors.poll(500, TimeUnit.MILLISECONDS);

        spectatorSession.disconnect();
        if (attackerSession.isConnected()) {
            attackerSession.disconnect();
        }

        assertThat(forgedMsg)
                .as("Unauthenticated STOMP client forged a direct broadcast to /topic/announcements: %s", forgedMsg)
                .isNull();
        assertThat(err)
                .as("Server should reject client SEND frames directed to /topic/* broker destinations")
                .isNotNull();
    }

    @Test
    @DisplayName("STOMP Security: Public SUBSCRIBE to /topic/* does not receive private /topic/judge-notes")
    void stompMustRejectPublicWildcardSubscriptionBypassToJudgeNotes() throws Exception {
        BlockingQueue<String> leakedNotes = new LinkedBlockingQueue<>();
        BlockingQueue<Throwable> subErrors = new LinkedBlockingQueue<>();

        WebSocketStompClient publicClient = new WebSocketStompClient(new StandardWebSocketClient());
        publicClient.setMessageConverter(new StringMessageConverter());
        StompSession publicSession = publicClient.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                new StompHeaders(), // No API key -> PUBLIC
                new StompSessionHandlerAdapter() {
                    @Override
                    public void handleException(StompSession s, StompCommand c, StompHeaders h, byte[] p, Throwable ex) {
                        subErrors.offer(ex);
                    }

                    @Override
                    public void handleTransportError(StompSession s, Throwable ex) {
                        subErrors.offer(ex);
                    }
                }
        ).get(5, TimeUnit.SECONDS);

        // Bypass startsWith("/topic/judge-notes") using Ant wildcard pattern "/topic/*"
        publicSession.subscribe("/topic/*", new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return String.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                leakedNotes.offer((String) payload);
            }
        });
        Thread.sleep(300);

        // Authorized JUDGE posts a private judge note via REST
        mockMvc.perform(post("/api/v1/judge-notes")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"CONFIDENTIAL: Watch lane 2 no-rep pattern\"}"))
                .andExpect(status().isCreated());

        String leaked = leakedNotes.poll(1500, TimeUnit.MILLISECONDS);
        if (publicSession.isConnected()) {
            publicSession.disconnect();
        }

        assertThat(leaked)
                .as("PUBLIC STOMP subscriber to /topic/* received private judge-note: %s", leaked)
                .isNull();
    }

    @Test
    @DisplayName("BUG-12 [MEDIUM]: STOMP /app/judge-notes lacks @Valid and persists blank messages")
    void stompJudgeNoteRejectsBlankMessagePayload() throws Exception {
        BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        StompSession judgeSession = connectStomp(JUDGE_KEY, errors);

        judgeSession.send("/app/judge-notes", new JudgeNoteRequest(null, null, "   ", false, "Judge", null));
        Thread.sleep(500);
        if (judgeSession.isConnected()) {
            judgeSession.disconnect();
        }

        assertThat(judgeNoteRepository.findAll())
                .as("STOMP /app/judge-notes persisted a blank message without @Valid validation")
                .isEmpty();
    }

    @Test
    @DisplayName("BUG-11 [CRITICAL]: Public STOMP SEND to /app//judge-notes and /app//heats/... bypasses StompAuthChannelInterceptor")
    void stompDoubleSlashDestinationMustNotBypassAuth() throws Exception {
        long heatId = seedMinimalHeatForWs();
        BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();

        // Use an independent STOMP session per forbidden SEND so server-side disconnect on the first
        // blocked frame cannot race the second SEND on a shared session.
        StompSession judgeNotesSession = connectStomp(null, errors);
        try {
            judgeNotesSession.send("/app//judge-notes", new JudgeNoteRequest(null, null, "Double slash bypass", false, "Anon", null));
        } finally {
            Thread.sleep(250);
            if (judgeNotesSession.isConnected()) {
                judgeNotesSession.disconnect();
            }
        }

        StompSession laneUpdateSession = connectStomp(null, errors);
        try {
            laneUpdateSession.send("/app//heats/" + heatId + "/lanes/1/update",
                    new LiveLaneUpdateRequest(LaneLiveStatus.ACTIVE, 0, 1, 0, 777, null, null, null, null, null, null, null));
        } finally {
            Thread.sleep(250);
            if (laneUpdateSession.isConnected()) {
                laneUpdateSession.disconnect();
            }
        }

        assertThat(judgeNoteRepository.findAll())
                .as("PUBLIC STOMP SEND to /app//judge-notes bypassed StompAuthChannelInterceptor!")
                .isEmpty();
        mockMvc.perform(get("/api/v1/heats/{id}", heatId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes[0].currentReps").value(0));
    }

    // =========================================================================
    // 3. REGISTRATION, ELIGIBILITY, CONCURRENCY, CUSTOM FIELDS & QR CHECK-IN
    // =========================================================================

    @Test
    @DisplayName("Registration: closed flag, inactive division, waiver, teamSize & exact minAge/maxAge birthday boundaries")
    void registrationGuardrailsAndBirthdayBoundaries() throws Exception {
        // Closed registration blocks public, allows ADMIN
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Closed Event\",\"registrationOpen\":false,\"waiverText\":\"Must sign\"}"))
                .andExpect(status().isOk());

        long activeDivId = createDivision("Open Div", 1, GenderRule.ANY, null, null, null, true);
        long inactiveDivId = createDivision("Inactive Div", 1, GenderRule.ANY, null, null, null, false);

        // Public rejected when closed
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Public", "surname": "User", "gender": "MALE"}}]
                                }
                                """.formatted(activeDivId)))
                .andExpect(status().isBadRequest());

        // ADMIN succeeds even when closed, inactive, and waiverAccepted=false
        mockMvc.perform(post("/api/v1/participants")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": false,
                                  "members": [{"newAthlete": {"name": "Admin", "surname": "Override", "gender": "MALE"}}]
                                }
                                """.formatted(inactiveDivId)))
                .andExpect(status().isCreated());

        // Reopen registration with waiver required
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Open Event\",\"registrationOpen\":true,\"waiverText\":\"I accept\"}"))
                .andExpect(status().isOk());

        // Public rejected for inactive division
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Pub", "surname": "Inact", "gender": "MALE"}}]
                                }
                                """.formatted(inactiveDivId)))
                .andExpect(status().isBadRequest());

        // Public rejected when waiverAccepted=false
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": false,
                                  "members": [{"newAthlete": {"name": "No", "surname": "Waiver", "gender": "MALE"}}]
                                }
                                """.formatted(activeDivId)))
                .andExpect(status().isBadRequest());

        // teamSize violation (1 member or 3 members for teamSize=2)
        long teamDivId = createDivision("Pairs", 2, GenderRule.MIXED, null, null, null, true);
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Solo", "surname": "One", "gender": "MALE"}}]
                                }
                                """.formatted(teamDivId)))
                .andExpect(status().isBadRequest());

        // Same-sex team rejected in MIXED division
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "displayName": "Two Guys",
                                  "waiverAccepted": true,
                                  "members": [
                                    {"newAthlete": {"name": "M1", "surname": "S1", "gender": "MALE"}},
                                    {"newAthlete": {"name": "M2", "surname": "S2", "gender": "MALE"}}
                                  ]
                                }
                                """.formatted(teamDivId)))
                .andExpect(status().isBadRequest());

        // Duplicate athleteId in SAME team must be rejected (4xx)
        JsonNode ath = postJson("/api/v1/athletes", ADMIN_KEY, """
                {"name": "Clone", "surname": "Guy", "gender": "MALE"}
                """);
        long dupTeamDivId = createDivision("Men Pairs", 2, GenderRule.MALE, null, null, null, true);
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "displayName": "Duplicate Pair",
                                  "waiverAccepted": true,
                                  "members": [{"athleteId": %d}, {"athleteId": %d}]
                                }
                                """.formatted(dupTeamDivId, ath.get("id").asLong(), ath.get("id").asLong())))
                .andExpect(status().is4xxClientError());

        // Exact minAge (35) and maxAge (39) birthday edge cases
        long mastersDivId = createDivision("Masters 35-39", 1, GenderRule.ANY, 35, 39, null, true);
        LocalDate today = LocalDate.now();

        // Turns 35 today -> ALLOWED
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Exact", "surname": "Min", "dateOfBirth": "%s"}}]
                                }
                                """.formatted(mastersDivId, today.minusYears(35))))
                .andExpect(status().isCreated());

        // Turns 35 tomorrow (currently 34) -> REJECTED
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Almost", "surname": "Min", "dateOfBirth": "%s"}}]
                                }
                                """.formatted(mastersDivId, today.minusYears(35).plusDays(1))))
                .andExpect(status().isBadRequest());

        // Turns 40 tomorrow (still 39 today) -> ALLOWED
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Exact", "surname": "Max", "dateOfBirth": "%s"}}]
                                }
                                """.formatted(mastersDivId, today.minusYears(40).plusDays(1))))
                .andExpect(status().isCreated());

        // Turns 40 today -> REJECTED
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Too", "surname": "Old", "dateOfBirth": "%s"}}]
                                }
                                """.formatted(mastersDivId, today.minusYears(40))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BUG-13a [HIGH]: Public registration BEFORE registrationStartDate must be rejected")
    void publicRegistrationBeforeStartDateMustBeRejected() throws Exception {
        LocalDateTime futureStart = LocalDateTime.now().plusDays(7).truncatedTo(ChronoUnit.SECONDS);
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Future Reg Event",
                                  "registrationOpen": true,
                                  "registrationStartDate": "%s"
                                }
                                """.formatted(futureStart)))
                .andExpect(status().isOk());

        long divId = createDivision("Future Window Div", 1, GenderRule.ANY, null, null, null, true);

        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Early", "surname": "Bird", "gender": "MALE"}}]
                                }
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BUG-13b [HIGH]: Public registration AFTER registrationEndDate must be rejected")
    void publicRegistrationAfterEndDateMustBeRejected() throws Exception {
        LocalDateTime pastEnd = LocalDateTime.now().minusDays(1).truncatedTo(ChronoUnit.SECONDS);
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Expired Reg Event",
                                  "registrationOpen": true,
                                  "registrationEndDate": "%s"
                                }
                                """.formatted(pastEnd)))
                .andExpect(status().isOk());

        long divId = createDivision("Expired Window Div", 1, GenderRule.ANY, null, null, null, true);

        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Late", "surname": "Comer", "gender": "FEMALE"}}]
                                }
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BUG-14 [HIGH]: Public self-registration without members bypasses teamSize, genderRule, and age rules")
    void publicRegistrationWithoutMembersCannotBypassTeamSizeAndEligibilityRules() throws Exception {
        long divId = createDivision("Strict Team Div", 2, GenderRule.MIXED, 35, 45, null, true);

        // Public caller omits `members` and supplies only `displayName`
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "displayName": "Ghost Team",
                                  "waiverAccepted": true
                                }
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BUG-15a [HIGH]: Null athlete gender bypasses MALE, FEMALE, and MIXED division rules")
    void nullGenderMustNotBypassMaleFemaleOrMixedDivisionRules() throws Exception {
        long maleDivId = createDivision("Strict Male", 1, GenderRule.MALE, null, null, null, true);
        long femaleDivId = createDivision("Strict Female", 1, GenderRule.FEMALE, null, null, null, true);
        long mixedDivId = createDivision("Strict Mixed", 2, GenderRule.MIXED, null, null, null, true);

        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "No", "surname": "Gender"}}]
                                }
                                """.formatted(maleDivId)))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "No", "surname": "Gender2"}}]
                                }
                                """.formatted(femaleDivId)))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "displayName": "Half Null Pair",
                                  "waiverAccepted": true,
                                  "members": [
                                    {"newAthlete": {"name": "M1", "surname": "A", "gender": "MALE"}},
                                    {"newAthlete": {"name": "NullG", "surname": "B"}}
                                  ]
                                }
                                """.formatted(mixedDivId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BUG-15b [HIGH]: Null dateOfBirth bypasses minAge / maxAge division eligibility")
    void nullDateOfBirthMustNotBypassMinMaxAgeDivisionRules() throws Exception {
        long mastersDivId = createDivision("Masters 40+", 1, GenderRule.ANY, 40, null, null, true);

        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"newAthlete": {"name": "Ageless", "surname": "Athlete", "gender": "MALE"}}]
                                }
                                """.formatted(mastersDivId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BUG-16 [HIGH]: Duplicate registration of the same athlete in the same division must be rejected")
    void duplicateAthleteRegistrationInSameDivisionMustBeRejected() throws Exception {
        long divId = createDivision("Single Entry Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode athlete = postJson("/api/v1/athletes", ADMIN_KEY, """
                {"name": "Mario", "surname": "Rossi", "gender": "MALE"}
                """);
        long athleteId = athlete.get("id").asLong();

        // First registration succeeds
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"athleteId": %d}]
                                }
                                """.formatted(divId, athleteId)))
                .andExpect(status().isCreated());

        // Second registration of the exact same athlete in the SAME division must fail (409 or 400)
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "members": [{"athleteId": %d}]
                                }
                                """.formatted(divId, athleteId)))
                .andExpect(status().is4xxClientError());
    }

    @Test
    @DisplayName("BUG-17a [CRITICAL - Concurrency]: Concurrent registrations oversubscribe maxParticipants capacity")
    void concurrentRegistrationsMustNotOversubscribeMaxParticipantsCapacity() throws Exception {
        int capacity = 2;
        int threadsPerWave = 12;
        HttpClient client = HttpClient.newBuilder().build();

        // Run 4 independent capped divisions concurrently to eliminate any scheduling flakiness
        long totalOversubscribed = 0;
        StringBuilder details = new StringBuilder();

        for (int wave = 0; wave < 4; wave++) {
            long divId = createDivision("Cap Race Wave " + wave, 1, GenderRule.ANY, null, null, capacity, true);
            ExecutorService executor = Executors.newFixedThreadPool(threadsPerWave);
            CountDownLatch ready = new CountDownLatch(threadsPerWave);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> futures = new ArrayList<>();

            for (int i = 0; i < threadsPerWave; i++) {
                final int idx = i;
                final int w = wave;
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    String body = """
                            {
                              "divisionId": %d,
                              "waiverAccepted": true,
                              "members": [{"newAthlete": {"name": "CapW%dR%d", "surname": "Race", "gender": "MALE"}}]
                            }
                            """.formatted(divId, w, idx);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/participants"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    return client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                }));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<Integer> f : futures) {
                assertThat(f.get(15, TimeUnit.SECONDS)).isEqualTo(201);
            }
            executor.shutdownNow();

            List<Participant> all = participantRepository.findAllByDivisionIdOrderByBibNumberAscDisplayNameAsc(divId);
            long approved = all.stream().filter(p -> p.getStatus() == ParticipantStatus.APPROVED).count();
            if (approved > capacity) {
                totalOversubscribed += (approved - capacity);
                details.append("wave ").append(wave).append(": approved=").append(approved).append("/").append(capacity).append("; ");
            }
        }

        assertThat(totalOversubscribed)
                .as("Concurrent registrations oversubscribed maxParticipants capacity (%s)", details)
                .isZero();
    }

    @Test
    @DisplayName("BUG-17b [HIGH - Concurrency]: Concurrent registrations assign duplicate auto-generated bibNumbers")
    void concurrentRegistrationsMustAssignUniqueBibNumbers() throws Exception {
        int totalRequests = 20;
        long divId = createDivision("Bib Race Div", 1, GenderRule.ANY, null, null, null, true);

        HttpClient client = HttpClient.newBuilder().build();
        ExecutorService executor = Executors.newFixedThreadPool(totalRequests);
        CountDownLatch ready = new CountDownLatch(totalRequests);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();

        for (int i = 0; i < totalRequests; i++) {
            final int idx = i;
            futures.add(executor.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                String body = """
                        {
                          "divisionId": %d,
                          "waiverAccepted": true,
                          "members": [{"newAthlete": {"name": "BibRacer%d", "surname": "Concurrent", "gender": "MALE"}}]
                        }
                        """.formatted(divId, idx);
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/participants"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                return client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        start.countDown();
        for (Future<Integer> f : futures) {
            assertThat(f.get(15, TimeUnit.SECONDS)).isEqualTo(201);
        }
        executor.shutdownNow();

        List<Participant> all = participantRepository.findAllByDivisionIdOrderByBibNumberAscDisplayNameAsc(divId);
        assertThat(all).hasSize(totalRequests);
        Set<Integer> distinctBibs = new HashSet<>();
        all.forEach(p -> distinctBibs.add(p.getBibNumber()));

        assertThat(distinctBibs)
                .as("Concurrent registrations produced duplicate bibNumbers in division: %s",
                        all.stream().map(Participant::getBibNumber).toList())
                .hasSize(totalRequests);
    }

    @Test
    @DisplayName("BUG-18 [HIGH]: Custom registration fields ignore NUMBER, DATE, and BOOLEAN type validation")
    void customFieldValidationMustEnforceNumberDateAndBooleanTypes() throws Exception {
        long divId = createDivision("Custom Fields Div", 1, GenderRule.ANY, null, null, null, true);

        postJson("/api/v1/event-config/custom-fields", ADMIN_KEY, """
                {"fieldKey":"bodyweight_kg","label":"Bodyweight","fieldType":"NUMBER","required":false}
                """);
        postJson("/api/v1/event-config/custom-fields", ADMIN_KEY, """
                {"fieldKey":"medical_cert_expiry","label":"Medical Cert","fieldType":"DATE","required":false}
                """);
        postJson("/api/v1/event-config/custom-fields", ADMIN_KEY, """
                {"fieldKey":"needs_parking","label":"Parking","fieldType":"BOOLEAN","required":false}
                """);
        postJson("/api/v1/event-config/custom-fields", ADMIN_KEY, """
                {"fieldKey":"shirt","label":"Shirt","fieldType":"SELECT","required":false,"options":["S","M","L"]}
                """);

        // Invalid SELECT properly fails (baseline)
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "customFields": {"shirt": "XXXL"},
                                  "members": [{"newAthlete": {"name": "Bad", "surname": "Select"}}]
                                }
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());

        // Invalid NUMBER must fail with 400
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "customFields": {"bodyweight_kg": "not-a-number"},
                                  "members": [{"newAthlete": {"name": "Bad", "surname": "Number"}}]
                                }
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());

        // Invalid DATE must fail with 400
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "customFields": {"medical_cert_expiry": "2026-99-99"},
                                  "members": [{"newAthlete": {"name": "Bad", "surname": "Date"}}]
                                }
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());

        // Invalid BOOLEAN must fail with 400
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": true,
                                  "customFields": {"needs_parking": "maybe"},
                                  "members": [{"newAthlete": {"name": "Bad", "surname": "Bool"}}]
                                }
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BUG-18b [MEDIUM]: PATCH /api/v1/participants/{id} skips custom registration field validation")
    void updateParticipantMustValidateCustomFields() throws Exception {
        long divId = createDivision("Patch CF Div", 1, GenderRule.ANY, null, null, null, true);
        postJson("/api/v1/event-config/custom-fields", ADMIN_KEY, """
                {"fieldKey":"shirt","label":"Shirt","fieldType":"SELECT","required":true,"options":["S","M","L"]}
                """);
        JsonNode p = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "customFields": {"shirt": "M"},
                  "members": [{"newAthlete": {"name": "Valid", "surname": "Shirt"}}]
                }
                """.formatted(divId));

        // PATCH with an invalid SELECT option must be rejected with 400
        mockMvc.perform(patch("/api/v1/participants/{id}", p.get("id").asLong())
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"customFields\": {\"shirt\": \"INVALID_OPTION\"}}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("QR PNG generation (size clamping & 404) and Check-in boundaries (invalid, duplicate idempotency, DQ/WD)")
    void qrGenerationAndCheckInEdgeCases() throws Exception {
        long divId = createDivision("QR Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Qr", "surname": "Tester", "gender": "FEMALE"}}]
                }
                """.formatted(divId));
        long pId = p.get("id").asLong();
        String code = p.get("checkInCode").asText();

        // Size clamping: tiny size -> 128px, huge size -> 1024px (no OOM DoS)
        byte[] minPng = mockMvc.perform(get("/api/v1/participants/{id}/qr?size=1", pId))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andReturn().getResponse().getContentAsByteArray();
        BufferedImage minImg = ImageIO.read(new ByteArrayInputStream(minPng));
        assertThat(minImg.getWidth()).isEqualTo(128);
        assertThat(minImg.getHeight()).isEqualTo(128);

        byte[] maxPng = mockMvc.perform(get("/api/v1/participants/{id}/qr?size=99999", pId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        BufferedImage maxImg = ImageIO.read(new ByteArrayInputStream(maxPng));
        assertThat(maxImg.getWidth()).isEqualTo(1024);
        assertThat(maxImg.getHeight()).isEqualTo(1024);

        // Non-existent participant QR -> 404
        mockMvc.perform(get("/api/v1/participants/999999/qr"))
                .andExpect(status().isNotFound());

        // Invalid check-in code -> 404; empty check-in request -> 400
        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"checkInCode\":\"F2-DOESNOTEXIST\"}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());

        // First check-in succeeds; duplicate check-in is idempotent and preserves checkedInAt
        JsonNode firstCheckIn = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/participants/check-in")
                                .header("X-API-Key", JUDGE_KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"checkInCode\":\"" + code.toLowerCase(Locale.ROOT) + "\"}"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.checkedIn").value(true))
                        .andReturn().getResponse().getContentAsString());
        String firstCheckedInAt = firstCheckIn.get("checkedInAt").asText();

        Thread.sleep(30);
        JsonNode secondCheckIn = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/participants/check-in")
                                .header("X-API-Key", JUDGE_KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"checkInCode\":\"" + code + "\"}"))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        // H2 rounds sub-microsecond nanos on reload; original timestamp must be preserved (within 2ms, not bumped by 30ms+)
        long diffMs = Math.abs(
                Instant.parse(secondCheckIn.get("checkedInAt").asText()).toEpochMilli()
                        - Instant.parse(firstCheckedInAt).toEpochMilli()
        );
        assertThat(diffMs).isLessThanOrEqualTo(2L);

        // DISQUALIFIED participant cannot check in -> 409 Conflict
        JsonNode dq = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "DQ Person", "waiverAccepted": true}
                """.formatted(divId));
        mockMvc.perform(patch("/api/v1/participants/{id}", dq.get("id").asLong())
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DISQUALIFIED\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + dq.get("id").asLong() + "}"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("BUG-19 [MEDIUM]: WAITLISTED participant must NOT be allowed to check in")
    void waitlistedParticipantMustNotBeAllowedToCheckIn() throws Exception {
        long divId = createDivision("Cap 1 Div", 1, GenderRule.ANY, null, null, 1, true);
        postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "First", "surname": "Approved"}}]
                }
                """.formatted(divId));
        JsonNode waitlisted = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Second", "surname": "Waitlisted"}}]
                }
                """.formatted(divId));
        assertThat(waitlisted.get("status").asText()).isEqualTo("WAITLISTED");

        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"checkInCode\":\"" + waitlisted.get("checkInCode").asText() + "\"}"))
                .andExpect(status().isConflict());
    }

    // =========================================================================
    // 4. CSV IMPORT & EXPORT STRESS TESTS
    // =========================================================================

    @Test
    @DisplayName("CSV Stress: 250-row batch import, quoted commas & escaped quotes, blank/header-only CSV & full export")
    void csvBatch250RowsQuotedCommasAndEmptyFiles() throws Exception {
        // Blank CSV
        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content("   "))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRows").value(0))
                .andExpect(jsonPath("$.errors[0]").value("CSV content is empty"));

        // Header-only CSV
        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content("division,display_name,athlete_name,athlete_surname\n"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRows").value(0))
                .andExpect(jsonPath("$.importedCount").value(0));

        // Missing required division header
        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content("display_name,athlete_name\nJohn Doe,John\n"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedCount").value(0))
                .andExpect(jsonPath("$.skippedCount").value(1));

        // Quoted commas and escaped double quotes
        String quotedCsv = """
                division,display_name,athlete_name,athlete_surname,box_club,country
                "RX Men","Rossi, ""The Tank"" Marco",Marco,Rossi,"CrossFit Roma, North",ITA
                """;
        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(quotedCsv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedCount").value(1))
                .andExpect(jsonPath("$.skippedCount").value(0));

        // 250-row batch import stress test
        StringBuilder batch = new StringBuilder();
        batch.append("division,display_name,athlete_name,athlete_surname,email,gender,box_club,country\n");
        for (int i = 1; i <= 250; i++) {
            batch.append("Open 250,Athlete ").append(i)
                    .append(",First").append(i)
                    .append(",Last").append(i)
                    .append(",ath").append(i).append("@example.com")
                    .append(",").append(i % 2 == 0 ? "FEMALE" : "MALE")
                    .append(",Box ").append(i % 10)
                    .append(",ITA\n");
        }

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(batch.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRows").value(250))
                .andExpect(jsonPath("$.importedCount").value(250))
                .andExpect(jsonPath("$.skippedCount").value(0));

        // Export all participants CSV and verify 251 data rows + 1 header
        String exported = mockMvc.perform(get("/api/v1/participants/export-csv")
                        .header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String[] lines = exported.split("\n");
        assertThat(lines.length).isEqualTo(252);
        assertThat(exported).contains("\"Rossi, \"\"The Tank\"\" Marco\"");
    }

    @Test
    @DisplayName("BUG-20 [HIGH - Security]: CSV exports must neutralize spreadsheet formula injection prefixes (=, +, -, @)")
    void csvExportsMustNeutralizeSpreadsheetFormulaPrefixes() throws Exception {
        long divId = createDivision("Formula Div", 1, GenderRule.ANY, null, null, null, true);
        // Benign spreadsheet formula strings (no weaponized commands)
        postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "displayName": "=SUM(1,2)",
                  "boxClub": "+1+1",
                  "country": "@SUM(1,2)",
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "-1+2", "surname": "Formula", "gender": "MALE"}}]
                }
                """.formatted(divId));

        String participantsCsv = mockMvc.perform(get("/api/v1/participants/export-csv?divisionId=" + divId)
                        .header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        String dataRow = participantsCsv.split("\n")[1];
        // Neutralized cells should not contain raw unprefixed formula triggers at cell boundaries
        assertThat(dataRow)
                .as("Participants CSV export emitted raw unescaped formula injection cells: %s", dataRow)
                .doesNotContain(",=SUM(1,2),")
                .doesNotContain(",\"=SUM(1,2)\",")
                .doesNotContain(",+1+1,")
                .doesNotContain(",@SUM(1,2),");

        String leaderboardCsv = mockMvc.perform(get("/api/v1/leaderboard/division/{id}/export-csv", divId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String lbRow = leaderboardCsv.split("\n")[1];
        assertThat(lbRow)
                .as("Leaderboard CSV export emitted raw unescaped formula injection cells: %s", lbRow)
                .doesNotContain(",=SUM(1,2),")
                .doesNotContain(",\"=SUM(1,2)\",")
                .doesNotContain(",+1+1,");
    }

    @Test
    @DisplayName("BUG-21 [CRITICAL]: Partial CSV import failure inside ParticipantService.register throws 500 UnexpectedRollbackException and rolls back valid rows")
    void csvPartialImportFailureDuringRegisterMustNotRollBackValidRowsOrReturn500() throws Exception {
        long divId = createDivision("Women Only CSV", 1, GenderRule.FEMALE, null, null, null, true);

        // Row 1 is valid FEMALE; Row 2 fails ParticipantService.register() with BadRequestException (MALE in FEMALE division)
        String csv = """
                division,display_name,athlete_name,athlete_surname,gender
                Women Only CSV,Valid Giulia,Giulia,Verdi,FEMALE
                Women Only CSV,Invalid Marco,Marco,Rossi,MALE
                """;

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(csv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRows").value(2))
                .andExpect(jsonPath("$.importedCount").value(1))
                .andExpect(jsonPath("$.skippedCount").value(1))
                .andExpect(jsonPath("$.errors", hasSize(1)));

        // Valid Row 1 must actually be persisted (not rolled back!)
        assertThat(participantRepository.findAllByDivisionIdOrderByBibNumberAscDisplayNameAsc(divId))
                .extracting(Participant::getDisplayName)
                .containsExactly("Valid Giulia");
    }

    @Test
    @DisplayName("BUG-22 [HIGH]: UTF-8 BOM (\\uFEFF) at start of CSV breaks first header column and skips every row")
    void csvImportMustHandleUtf8BomHeader() throws Exception {
        String bomCsv = "\uFEFFdivision,display_name,athlete_name,athlete_surname,gender\n"
                + "BOM Div,Elena Neri,Elena,Neri,FEMALE\n"
                + "BOM Div,Luca Blu,Luca,Blu,MALE\n";

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(bomCsv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRows").value(2))
                .andExpect(jsonPath("$.importedCount").value(2))
                .andExpect(jsonPath("$.skippedCount").value(0));
    }

    @Test
    @DisplayName("BUG-23 [HIGH]: RFC 4180 quoted fields with embedded newlines break BufferedReader.readLine() CSV import")
    void csvImportMustHandleQuotedFieldsWithEmbeddedNewlines() throws Exception {
        String multilineCsv = "division,display_name,athlete_name,athlete_surname,box_club,country\n"
                + "Multiline Div,Marco Rossi,Marco,Rossi,\"CrossFit\nRoma\",ITA\n";

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(multilineCsv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRows").value(1))
                .andExpect(jsonPath("$.importedCount").value(1))
                .andExpect(jsonPath("$.skippedCount").value(0));

        List<Participant> imported = participantRepository.findAll();
        assertThat(imported).hasSize(1);
        assertThat(imported.get(0).getBoxClub()).isEqualTo("CrossFit\nRoma");
        assertThat(imported.get(0).getCountry()).isEqualTo("ITA");
    }

    @Test
    @DisplayName("BUG-24 [MEDIUM]: Malformed CSV row with unclosed quote silently imports corrupted data instead of skipping")
    void csvImportMustRejectMalformedUnclosedQuoteRow() throws Exception {
        String malformedCsv = "division,display_name,athlete_name,athlete_surname,country\n"
                + "Malformed Div,\"Unclosed Quote,Elena,Neri,ITA\n";

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(malformedCsv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedCount").value(0))
                .andExpect(jsonPath("$.skippedCount").value(1))
                .andExpect(jsonPath("$.errors", hasSize(greaterThanOrEqualTo(1))));
    }

    @Test
    @DisplayName("BUG-24b [MEDIUM]: Re-importing duplicate CSV rows with identical email in same division creates duplicate athletes/participants")
    void csvImportMustNotSilentlyDuplicateSameAthleteEmailInSameDivision() throws Exception {
        String duplicateCsv = """
                division,display_name,athlete_name,athlete_surname,email,gender
                Dup CSV Div,Elena Neri,Elena,Neri,elena@example.com,FEMALE
                Dup CSV Div,Elena Neri,Elena,Neri,elena@example.com,FEMALE
                """;

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(duplicateCsv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedCount").value(1))
                .andExpect(jsonPath("$.skippedCount").value(1));
    }

    // =========================================================================
    // 5. ERROR HANDLING, OPENAPI & DB SCHEMA PARITY
    // =========================================================================

    @Test
    @DisplayName("Error Handling & DB Parity: malformed JSON, invalid enum/path var, FK/unique 409, OpenAPI & V2 seed sequence")
    void errorHandlingOpenApiAndSchemaParityBaseline() throws Exception {
        // Malformed JSON -> 400
        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // Invalid path variable type -> 400
        mockMvc.perform(get("/api/v1/divisions/not-a-long"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // Invalid enum in query param -> 400
        mockMvc.perform(get("/api/v1/movements?category=INVALID_CATEGORY"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        // Invalid enum in JSON body -> 400
        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Bad Enum\",\"genderRule\":\"ALIEN\"}"))
                .andExpect(status().isBadRequest());

        // DataIntegrityViolationException on FK delete -> 409 Conflict (NOT 500!)
        long divId = createDivision("FK Protected Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", ADMIN_KEY, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Linked", "surname": "Athlete"}}]
                }
                """.formatted(divId));
        long athleteId = p.get("members").get(0).get("athleteId").asLong();

        mockMvc.perform(delete("/api/v1/divisions/{id}", divId)
                        .header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());

        mockMvc.perform(delete("/api/v1/athletes/{id}", athleteId)
                        .header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());

        // Duplicate division name (case-insensitive) -> 409 Conflict
        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"fk protected div\"}"))
                .andExpect(status().isConflict());

        // V2 seed movements sequence continuity: inserting a new movement after 65 seeded rows succeeds with ID > 65
        JsonNode newMov = postJson("/api/v1/movements", ADMIN_KEY, """
                {"name": "Turkish Get-Up", "category": "ODD_OBJECT", "defaultUnit": "KG"}
                """);
        assertThat(newMov.get("id").asLong()).isGreaterThan(65L);

        // OpenAPI /v3/api-docs generates valid spec containing key paths & security schemes
        JsonNode openApi = objectMapper.readTree(
                mockMvc.perform(get("/v3/api-docs"))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        assertThat(openApi.get("info").get("title").asText()).isEqualTo("F2LiveScoring API");
        assertThat(openApi.get("components").get("securitySchemes").has("ApiKeyAuth")).isTrue();
        assertThat(openApi.get("components").get("securitySchemes").has("JudgeCodeHeader")).isTrue();
        assertThat(openApi.get("paths").has("/api/v1/participants")).isTrue();
        assertThat(openApi.get("paths").has("/api/v1/participants/import-csv")).isTrue();
        assertThat(openApi.get("paths").has("/api/v1/leaderboard/division/{divisionId}")).isTrue();
    }

    @Test
    @DisplayName("BUG-25a [HIGH]: Wrong HTTP method returns 500 instead of 405 Method Not Allowed")
    void wrongHttpMethodMustReturn405Not500() throws Exception {
        mockMvc.perform(delete("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    @DisplayName("BUG-25b [HIGH]: Unsupported Content-Type returns 500 instead of 415 Unsupported Media Type")
    void unsupportedMediaTypeMustReturn415Not500() throws Exception {
        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain text"))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    @DisplayName("BUG-25c [HIGH]: Missing required query parameter returns 500 instead of 400 Bad Request")
    void missingRequiredQueryParameterMustReturn400Not500() throws Exception {
        mockMvc.perform(get("/api/v1/movements/search"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/scores/export-csv"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BUG-25d [HIGH]: Unknown API route returns 500 instead of 404 Not Found")
    void unknownApiRouteMustReturn404Not500() throws Exception {
        mockMvc.perform(get("/api/v1/non-existent-endpoint"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("BUG-26 [MEDIUM]: Oversized string exceeding VARCHAR column returns misleading 409 Conflict instead of 400 Bad Request")
    void oversizedFieldExceedingColumnLengthShouldReturn400Not409() throws Exception {
        String name250 = "X".repeat(250); // division.name is VARCHAR(150), no @Size validation on DTO
        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"" + name250 + "\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("BUG-27 [LOW]: EventConfig accepts inverted registrationStartDate > registrationEndDate window")
    void eventConfigRejectsInvertedRegistrationDateRange() throws Exception {
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Inverted Dates",
                                  "registrationStartDate": "2026-12-20T10:00:00",
                                  "registrationEndDate": "2026-12-10T10:00:00"
                                }
                                """))
                .andExpect(status().isBadRequest());
    }

    // =========================================================================
    // HELPER METHODS
    // =========================================================================

    private long createDivision(
            String name, int teamSize, GenderRule genderRule,
            Integer minAge, Integer maxAge, Integer maxParticipants, boolean active
    ) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("teamSize", teamSize);
        body.put("genderRule", genderRule.name());
        if (minAge != null) body.put("minAge", minAge);
        if (maxAge != null) body.put("maxAge", maxAge);
        if (maxParticipants != null) body.put("maxParticipants", maxParticipants);
        body.put("active", active);
        return postJson("/api/v1/divisions", ADMIN_KEY, objectMapper.writeValueAsString(body)).get("id").asLong();
    }

    private long createArena(String name, int laneCount) throws Exception {
        return postJson("/api/v1/arenas", ADMIN_KEY, """
                {"name": "%s", "laneCount": %d}
                """.formatted(name, laneCount)).get("id").asLong();
    }

    private long createPublishedWorkout(long divisionId, int eventNumber, String name, boolean scoresRevealed) throws Exception {
        return postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "%s",
                  "eventNumber": %d,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "scoresRevealed": %s,
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(name, eventNumber, divisionId, scoresRevealed)).get("id").asLong();
    }

    private long createPublishedWorkoutWithSingleBlock(long divisionId, int eventNumber, String name, boolean scoresRevealed) throws Exception {
        JsonNode w = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "%s",
                  "eventNumber": %d,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "scoresRevealed": %s,
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(name, eventNumber, divisionId, scoresRevealed));
        return w.get("blocks").get(0).get("id").asLong();
    }

    private long seedMinimalHeatForWs() {
        AuthContext.set(new AuthPrincipal(Role.ADMIN, "test-admin", null));
        try {
            var div = divisionService.create(new DivisionRequest("WS Sec Div", null, 1, GenderRule.ANY, null, null, null, null, 0, true));
            var participant = participantService.register(new RegisterParticipantRequest(
                    div.id(), "WS Athlete", 1, "Box WS", "ITA", true, null,
                    List.of(new MemberInput(null, new AthleteRequest("WS", "Athlete", null, Gender.MALE, null, "Box WS", "ITA", null, null, null), true))
            ));
            var workout = workoutService.create(new WorkoutRequest(
                    "WS AMRAP", 1, div.id(), null, null, null, WorkoutStatus.PUBLISHED, null, true, false, null, 10,
                    List.of(new WorkoutBlockRequest(0, "AMRAP", WorkoutBlockType.AMRAP, null, 600L, null, true, "1", ScoreType.REPS, null, false, null, BigDecimal.ONE, List.of()))
            ));
            var arena = arenaService.create(new ArenaRequest("WS Sec Floor", 4, null, true));
            var heat = heatService.create(new HeatRequest(workout.id(), arena.id(), 1, "WS Heat 1", LocalDateTime.now(), 10, 0));
            heatService.assignLane(heat.id(), 1, new AssignLaneRequest(participant.id(), null));
            return heat.id();
        } finally {
            AuthContext.clear();
        }
    }

    private WebSocketStompClient createJsonStompClient() {
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new JacksonJsonMessageConverter());
        return client;
    }

    private StompSession connectStomp(String apiKey, BlockingQueue<Throwable> errors) throws Exception {
        WebSocketStompClient client = createJsonStompClient();
        StompHeaders headers = new StompHeaders();
        if (apiKey != null) {
            headers.add(ApiKeyService.HEADER_API_KEY, apiKey);
        }
        return client.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                headers,
                new StompSessionHandlerAdapter() {
                    @Override
                    public void handleException(StompSession s, StompCommand c, StompHeaders h, byte[] p, Throwable ex) {
                        errors.offer(ex);
                    }

                    @Override
                    public void handleTransportError(StompSession s, Throwable ex) {
                        errors.offer(ex);
                    }
                }
        ).get(5, TimeUnit.SECONDS);
    }

    private JsonNode postJson(String url, String apiKey, String jsonBody) throws Exception {
        var req = post(url)
                .contentType(MediaType.APPLICATION_JSON)
                .content(jsonBody);
        if (apiKey != null) {
            req.header("X-API-Key", apiKey);
        }
        MvcResult result = mockMvc.perform(req)
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }
}
