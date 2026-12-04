package org.demarzo.f2livescoring;

import jakarta.websocket.*;
import org.demarzo.f2livescoring.config.F2Properties;
import org.demarzo.f2livescoring.dto.HeatDtos.LiveLaneUpdateRequest;
import org.demarzo.f2livescoring.dto.HeatDtos.TimerActionRequest;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteRequest;
import org.demarzo.f2livescoring.model.GenderRule;
import org.demarzo.f2livescoring.model.LaneLiveStatus;
import org.demarzo.f2livescoring.model.Participant;
import org.demarzo.f2livescoring.model.ParticipantStatus;
import org.demarzo.f2livescoring.repository.ArenaRepository;
import org.demarzo.f2livescoring.repository.DivisionRepository;
import org.demarzo.f2livescoring.repository.JudgeNoteRepository;
import org.demarzo.f2livescoring.repository.JudgeRepository;
import org.demarzo.f2livescoring.repository.ParticipantRepository;
import org.demarzo.f2livescoring.security.ApiKeyService;
import org.demarzo.f2livescoring.security.AuthContext;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Round 2 Iterative Stress Test Suite (built on integrated Round 1 commit b8c025b).
 *
 * Targets deeper security/PII boundaries, STOMP 1.2 & HTTP protocol fuzzing,
 * Division/Athlete/Participant mutation invariants & concurrency, and CSV export/import edge cases.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SecurityRegistrationCsvRound2StressTest {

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
    private ArenaRepository arenaRepository;

    @Autowired
    private DivisionRepository divisionRepository;

    @Autowired
    private JudgeRepository judgeRepository;

    @Autowired
    private ParticipantRepository participantRepository;

    @Autowired
    private JudgeNoteRepository judgeNoteRepository;

    @BeforeEach
    void resetState() {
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
    void cleanup() {
        f2Properties.getSecurity().setEnabled(true);
        AuthContext.clear();
    }

    // =========================================================================
    // 1. EXHAUSTIVE ENDPOINT RBAC, PII & PRIVACY LEAK AUDIT
    // =========================================================================

    @Test
    @DisplayName("R2-BUG-1 [HIGH - PII]: Public GET /api/v1/athletes & /{id} expose personal email and dateOfBirth")
    void publicAthleteEndpointsMustNotExposeEmailAndDateOfBirthPii() throws Exception {
        JsonNode created = postJson("/api/v1/athletes", ADMIN_KEY, """
                {
                  "name": "Giulia",
                  "surname": "Private",
                  "email": "giulia.personal@private.example",
                  "gender": "FEMALE",
                  "dateOfBirth": "1994-05-17",
                  "boxClub": "CrossFit Roma",
                  "country": "ITA",
                  "bio": "Public bio"
                }
                """);
        long athleteId = created.get("id").asLong();

        // Staff (JUDGE+) may still see email and dateOfBirth
        mockMvc.perform(get("/api/v1/athletes/{id}", athleteId).header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value("giulia.personal@private.example"))
                .andExpect(jsonPath("$.dateOfBirth").value("1994-05-17"));

        // Unauthenticated PUBLIC caller must NOT receive personal email or dateOfBirth
        JsonNode publicSingle = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/athletes/{id}", athleteId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        assertThat(publicSingle.get("email").isNull())
                .as("Public GET /api/v1/athletes/{id} leaked athlete email=%s", publicSingle.get("email"))
                .isTrue();
        assertThat(publicSingle.get("dateOfBirth").isNull())
                .as("Public GET /api/v1/athletes/{id} leaked athlete dateOfBirth=%s", publicSingle.get("dateOfBirth"))
                .isTrue();

        JsonNode publicList = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/athletes?q=Giulia"))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        assertThat(publicList.get(0).get("email").isNull())
                .as("Public GET /api/v1/athletes leaked athlete email=%s", publicList.get(0).get("email"))
                .isTrue();
        assertThat(publicList.get(0).get("dateOfBirth").isNull())
                .as("Public GET /api/v1/athletes leaked athlete dateOfBirth=%s", publicList.get(0).get("dateOfBirth"))
                .isTrue();
    }

    @Test
    @DisplayName("R2-BUG-2a [HIGH - PII]: Public GET /api/v1/participants & /{id} expose private customFields and checkInCode")
    void publicParticipantEndpointsMustNotExposePrivateCustomFieldsOrCheckInCode() throws Exception {
        postJson("/api/v1/event-config/custom-fields", ADMIN_KEY, """
                {"fieldKey":"emergency_phone","label":"Emergency Contact","fieldType":"TEXT","required":true}
                """);
        long divId = createDivision("PII Div", 1, GenderRule.ANY, null, null, null, true);

        // Registering athlete receives their own checkInCode & customFields on POST creation
        JsonNode created = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "customFields": {"emergency_phone": "+39-333-555-0199"},
                  "members": [{"newAthlete": {"name": "Elena", "surname": "Safe", "gender": "FEMALE"}}]
                }
                """.formatted(divId));
        long participantId = created.get("id").asLong();
        assertThat(created.get("checkInCode").asText()).startsWith("F2-");

        // Staff (JUDGE+) can still read customFields and checkInCode
        mockMvc.perform(get("/api/v1/participants/{id}", participantId).header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checkInCode").isNotEmpty())
                .andExpect(jsonPath("$.customFields.emergency_phone").value("+39-333-555-0199"));

        // Unauthenticated PUBLIC GET /api/v1/participants/{id} must NOT expose private customFields or checkInCode
        JsonNode publicSingle = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/participants/{id}", participantId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        assertThat(publicSingle.get("checkInCode").isNull())
                .as("Public GET /api/v1/participants/{id} leaked checkInCode=%s", publicSingle.get("checkInCode"))
                .isTrue();
        assertThat(publicSingle.get("customFields") == null || publicSingle.get("customFields").isNull() || publicSingle.get("customFields").isEmpty())
                .as("Public GET /api/v1/participants/{id} leaked private customFields=%s", publicSingle.get("customFields"))
                .isTrue();

        // Public GET /api/v1/participants/{id}/schedule must NOT expose checkInCode either
        JsonNode publicSchedule = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/participants/{id}/schedule", participantId))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        assertThat(publicSchedule.get("checkInCode").isNull())
                .as("Public GET /api/v1/participants/{id}/schedule leaked checkInCode=%s", publicSchedule.get("checkInCode"))
                .isTrue();
    }

    @Test
    @DisplayName("R2-BUG-2b [HIGH - RBAC]: GET /api/v1/participants/by-code/{checkInCode} lacks @RequireRole(Role.JUDGE)")
    void lookupParticipantByCheckInCodeMustRequireJudgeRole() throws Exception {
        long divId = createDivision("ByCode Auth Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode created = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Check", "surname": "Lookup", "gender": "MALE"}}]
                }
                """.formatted(divId));
        String checkInCode = created.get("checkInCode").asText();

        // Mirrors JudgeController /by-code/{code} which requires JUDGE role
        mockMvc.perform(get("/api/v1/participants/by-code/{code}", checkInCode))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/v1/participants/by-code/{code}", checkInCode)
                        .header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(created.get("id").asLong()));
    }

    @Test
    @DisplayName("R2-BUG-3 [HIGH - Privacy]: Public GET /api/v1/heats, /{id}, /{id}/live, /speaker/heat/{id} & /heats/export-csv leak DRAFT & unreleased workouts")
    void publicHeatSpeakerAndHeatCsvEndpointsMustNotLeakDraftOrUnreleasedWorkouts() throws Exception {
        long divId = createDivision("Draft Heat Div", 1, GenderRule.ANY, null, null, null, true);
        JsonNode p = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Secret Heat Athlete", "waiverAccepted": true}
                """.formatted(divId));

        JsonNode draftWod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "TOP SECRET DRAFT FINALE",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "DRAFT",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId));
        Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS);
        JsonNode futureWod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "FUTURE UNRELEASED WOD",
                  "eventNumber": 2,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "releaseAt": "%s",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId, tomorrow));

        long arenaId = createArena("Secret Floor", 4);
        JsonNode draftHeat = postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId": %d, "arenaId": %d, "heatNumber": 1, "name": "Draft Heat 1"}
                """.formatted(draftWod.get("id").asLong(), arenaId));
        long draftHeatId = draftHeat.get("id").asLong();
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", draftHeatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p.get("id").asLong() + "}"))
                .andExpect(status().isOk());

        postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId": %d, "arenaId": %d, "heatNumber": 1, "name": "Future Heat 1"}
                """.formatted(futureWod.get("id").asLong(), arenaId));

        // Staff (JUDGE) can see both heats
        mockMvc.perform(get("/api/v1/heats").header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));

        // Public GET /api/v1/heats must hide DRAFT & future releaseAt workout heats
        mockMvc.perform(get("/api/v1/heats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Public GET /api/v1/heats/{id} and /live must NOT expose DRAFT heat
        int byIdStatus = mockMvc.perform(get("/api/v1/heats/{id}", draftHeatId))
                .andReturn().getResponse().getStatus();
        assertThat(byIdStatus).isIn(403, 404);

        int liveStatus = mockMvc.perform(get("/api/v1/heats/{id}/live", draftHeatId))
                .andReturn().getResponse().getStatus();
        assertThat(liveStatus).isIn(403, 404);

        // Public GET /api/v1/speaker/heat/{heatId} must NOT expose DRAFT workout details
        int speakerStatus = mockMvc.perform(get("/api/v1/speaker/heat/{heatId}", draftHeatId))
                .andReturn().getResponse().getStatus();
        assertThat(speakerStatus).isIn(403, 404);

        // Public GET /api/v1/heats/export-csv must NOT dump DRAFT or future workout heats
        String publicCsv = mockMvc.perform(get("/api/v1/heats/export-csv"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(publicCsv)
                .doesNotContain("TOP SECRET DRAFT FINALE")
                .doesNotContain("FUTURE UNRELEASED WOD");
    }

    @Test
    @DisplayName("RBAC Exhaustive Audit: Mutating & private endpoints across all 15 controllers enforce exact minimum roles")
    void exhaustiveControllerRbacRegressionCheck() throws Exception {
        // Every ADMIN-only mutation blocks HEAD_JUDGE (403) and PUBLIC (401)
        String[][] adminEndpoints = {
                {"POST", "/api/v1/divisions", "{\"name\":\"X\"}"},
                {"PUT", "/api/v1/divisions/1", "{\"name\":\"X\"}"},
                {"DELETE", "/api/v1/divisions/1", null},
                {"POST", "/api/v1/athletes", "{\"name\":\"A\",\"surname\":\"B\"}"},
                {"PUT", "/api/v1/athletes/1", "{\"name\":\"A\",\"surname\":\"B\"}"},
                {"DELETE", "/api/v1/athletes/1", null},
                {"PATCH", "/api/v1/participants/1", "{\"displayName\":\"X\"}"},
                {"DELETE", "/api/v1/participants/1", null},
                {"POST", "/api/v1/participants/1/undo-check-in", null},
                {"POST", "/api/v1/movements", "{\"name\":\"M\"}"},
                {"PUT", "/api/v1/movements/1", "{\"name\":\"M\"}"},
                {"DELETE", "/api/v1/movements/1", null},
                {"POST", "/api/v1/arenas", "{\"name\":\"A\"}"},
                {"PUT", "/api/v1/arenas/1", "{\"name\":\"A\"}"},
                {"DELETE", "/api/v1/arenas/1", null},
                {"DELETE", "/api/v1/judges/1", null},
                {"DELETE", "/api/v1/announcements/1", null},
                {"POST", "/api/v1/broadcast/slides", "{\"title\":\"S\",\"slideType\":\"SPONSOR\"}"},
                {"PUT", "/api/v1/broadcast/slides/1", "{\"title\":\"S\",\"slideType\":\"SPONSOR\"}"},
                {"DELETE", "/api/v1/broadcast/slides/1", null},
                {"POST", "/api/v1/workouts", "{\"name\":\"W\",\"eventNumber\":1,\"divisionId\":1}"},
                {"PUT", "/api/v1/workouts/1", "{\"name\":\"W\",\"eventNumber\":1,\"divisionId\":1}"},
                {"PATCH", "/api/v1/workouts/1/status", "{\"status\":\"PUBLISHED\"}"},
                {"POST", "/api/v1/workouts/1/clone", "{\"targetDivisionId\":2}"},
                {"POST", "/api/v1/workouts/1/apply-cut", "{\"topN\":2}"},
                {"DELETE", "/api/v1/workouts/1", null},
                {"POST", "/api/v1/heats", "{\"workoutId\":1,\"arenaId\":1}"},
                {"PUT", "/api/v1/heats/1", "{\"workoutId\":1,\"arenaId\":1}"},
                {"DELETE", "/api/v1/heats/1", null},
                {"POST", "/api/v1/heats/generate", "{\"workoutId\":1,\"arenaId\":1,\"firstHeatStartTime\":\"2026-12-01T09:00:00\"}"},
                {"POST", "/api/v1/heats/shift-schedule", "{\"shiftMinutes\":10}"},
                {"POST", "/api/v1/event-config/custom-fields", "{\"fieldKey\":\"k\",\"label\":\"L\",\"fieldType\":\"TEXT\"}"},
                {"PUT", "/api/v1/event-config/custom-fields/1", "{\"fieldKey\":\"k\",\"label\":\"L\",\"fieldType\":\"TEXT\"}"},
                {"DELETE", "/api/v1/event-config/custom-fields/1", null}
        };
        for (String[] ep : adminEndpoints) {
            assertRoleStatus(ep[0], ep[1], ep[2], null, 401);
            assertRoleStatus(ep[0], ep[1], ep[2], JUDGE_KEY, 403);
            assertRoleStatus(ep[0], ep[1], ep[2], HEAD_JUDGE_KEY, 403);
        }

        // HEAD_JUDGE-only endpoints block JUDGE (403) and PUBLIC (401)
        String[][] headJudgeEndpoints = {
                {"POST", "/api/v1/announcements", "{\"title\":\"T\",\"message\":\"M\"}"},
                {"PUT", "/api/v1/announcements/1", "{\"title\":\"T\",\"message\":\"M\"}"},
                {"POST", "/api/v1/appeals/1/review", "{\"decision\":\"REJECTED\"}"},
                {"PUT", "/api/v1/broadcast/state", "{\"activeScene\":\"IDLE\"}"},
                {"PUT", "/api/v1/heats/1/lanes/1", "{}"},
                {"POST", "/api/v1/heats/swap-lanes", "{\"sourceHeatId\":1,\"sourceLaneNumber\":1,\"targetHeatId\":1,\"targetLaneNumber\":2}"},
                {"POST", "/api/v1/heats/1/timer/start", null},
                {"POST", "/api/v1/judges", "{\"name\":\"J\",\"surname\":\"K\"}"},
                {"PUT", "/api/v1/judges/1", "{\"name\":\"J\",\"surname\":\"K\"}"},
                {"DELETE", "/api/v1/judge-notes/1", null},
                {"POST", "/api/v1/scores/1/validate", "{}"},
                {"POST", "/api/v1/scores/1/lock", "{}"}
        };
        for (String[] ep : headJudgeEndpoints) {
            assertRoleStatus(ep[0], ep[1], ep[2], null, 401);
            assertRoleStatus(ep[0], ep[1], ep[2], JUDGE_KEY, 403);
        }

        // JUDGE-only endpoints block PUBLIC (401)
        String[][] judgeEndpoints = {
                {"GET", "/api/v1/judges", null},
                {"GET", "/api/v1/judges/1", null},
                {"GET", "/api/v1/judges/by-code/X", null},
                {"GET", "/api/v1/judge-notes", null},
                {"POST", "/api/v1/judge-notes", "{\"message\":\"hi\"}"},
                {"GET", "/api/v1/appeals", null},
                {"GET", "/api/v1/appeals/1", null},
                {"POST", "/api/v1/participants/check-in", "{\"participantId\":1}"},
                {"GET", "/api/v1/participants/export-csv", null},
                {"POST", "/api/v1/scores", "{\"participantId\":1,\"workoutBlockId\":1,\"reps\":10}"},
                {"GET", "/api/v1/scores/1/audit", null},
                {"POST", "/api/v1/heats/1/lanes/1/live-update", "{\"repDelta\":1}"}
        };
        for (String[] ep : judgeEndpoints) {
            assertRoleStatus(ep[0], ep[1], ep[2], null, 401);
        }
    }

    // =========================================================================
    // 2. STOMP 1.2 & HTTP PROTOCOL FUZZING
    // =========================================================================

    @Test
    @DisplayName("R2-BUG-4 [CRITICAL - STOMP 1.2 Auth]: StompAuthChannelInterceptor ignores STOMP 1.2 'STOMP' handshake command")
    void stomp12StompHandshakeFrameMustAuthenticateAndRejectInvalidApiKeys() throws Exception {
        // 1. STOMP 1.2 handshake using 'STOMP' command with INVALID API key must be REJECTED (ERROR, not CONNECTED)
        String badKeyFrame = "STOMP\naccept-version:1.2\nhost:localhost\nX-API-Key:completely-invalid-key\n\n\u0000";
        String badKeyResponse = sendRawStompFrameAndAwaitResponse(badKeyFrame).replace("\u0000", "");
        assertThat(badKeyResponse)
                .as("STOMP 1.2 'STOMP' command with invalid X-API-Key bypassed ApiKeyService and returned CONNECTED: %s", badKeyResponse)
                .doesNotStartWith("CONNECTED");

        // 2. STOMP 1.2 handshake using 'STOMP' command with VALID JUDGE key must authenticate StompPrincipal
        // so subscribing to /topic/judge-notes succeeds (not downgraded to ANONYMOUS/Unauthorized!)
        String goodKeyFrame = "STOMP\naccept-version:1.2\nhost:localhost\nX-API-Key:" + JUDGE_KEY + "\n\n\u0000";
        String subscribeFrame = "SUBSCRIBE\nid:sub-0\ndestination:/topic/judge-notes\nreceipt:r-1\n\n\u0000";
        List<String> frames = sendRawStompSequence(goodKeyFrame, subscribeFrame).stream()
                .map(s -> s.replace("\u0000", ""))
                .toList();
        assertThat(frames).anySatisfy(f -> assertThat(f).startsWith("CONNECTED"));
        assertThat(frames)
                .as("Valid JUDGE using STOMP 1.2 'STOMP' command was silently downgraded to ANONYMOUS and rejected on /topic/judge-notes: %s", frames)
                .noneSatisfy(f -> assertThat(f).startsWith("ERROR"));
    }

    @Test
    @DisplayName("STOMP Fuzzing: matrix params, trailing slash/dot, backslashes, URL-encoded %2f/%3f/%2a, /user & /app SUBSCRIBE, malformed/large payloads")
    void stompProtocolFuzzingDoesNotLeakJudgeNotesOrBypassSendAuth() throws Exception {
        long heatId = seedRunningHeat();

        // 1. Fuzz SUBSCRIBE destinations as PUBLIC and verify NONE receive a private judge note
        String[] fuzzSubscribeTargets = {
                "/topic/judge-notes;a=1",
                "/topic/judge-notes/",
                "/topic/judge-notes.",
                "/topic/judge-notes%2f",
                "/topic%2fjudge-notes",
                "/topic/judge-note%3f",
                "/topic/%2a",
                "/topic\\judge-notes",
                "/user/topic/judge-notes",
                "/app/judge-notes"
        };
        for (String target : fuzzSubscribeTargets) {
            BlockingQueue<String> leaked = new LinkedBlockingQueue<>();
            WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
            client.setMessageConverter(new StringMessageConverter());
            StompSession session = client.connectAsync(
                    "ws://localhost:" + port + "/ws",
                    new WebSocketHttpHeaders(),
                    new StompHeaders(),
                    new StompSessionHandlerAdapter() {}
            ).get(5, TimeUnit.SECONDS);

            try {
                try {
                    session.subscribe(target, new StompFrameHandler() {
                        @Override
                        public Type getPayloadType(StompHeaders headers) {
                            return String.class;
                        }

                        @Override
                        public void handleFrame(StompHeaders headers, Object payload) {
                            leaked.offer((String) payload);
                        }
                    });
                } catch (Exception ignored) {
                    // Immediate disconnect/error is fine
                }
                Thread.sleep(100);
                mockMvc.perform(post("/api/v1/judge-notes")
                                .header("X-API-Key", JUDGE_KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"message\":\"FUZZ SECRET " + target.replace("\\", "_") + "\"}"))
                        .andExpect(status().isCreated());
                assertThat(leaked.poll(250, TimeUnit.MILLISECONDS))
                        .as("PUBLIC SUBSCRIBE fuzz target '%s' leaked private judge-notes!", target)
                        .isNull();
            } finally {
                if (session.isConnected()) {
                    session.disconnect();
                }
            }
        }

        // 2. Fuzz SEND destinations as JUDGE trying to trigger HEAD_JUDGE timer control
        String[] timerFuzzDestinations = {
                "/app/heats/" + heatId + "/timer/",
                "/app/heats/" + heatId + "/timer;a=1",
                "/app/heats/" + heatId + "/timer.",
                "/app/heats/" + heatId + "/%74imer",
                "/app/heats/" + heatId + "\\timer",
                "/app/heats/" + heatId + "/./timer"
        };
        for (String dest : timerFuzzDestinations) {
            StompSession judgeSession = connectJsonStomp(JUDGE_KEY, new LinkedBlockingQueue<>());
            try {
                try {
                    judgeSession.send(dest, new TimerActionRequest("stop", null));
                } catch (Exception ignored) {
                    // Expected rejection
                }
                Thread.sleep(100);
            } finally {
                if (judgeSession.isConnected()) {
                    judgeSession.disconnect();
                }
            }
        }
        // Heat must STILL be RUNNING (no JUDGE timer bypass!)
        mockMvc.perform(get("/api/v1/heats/{id}", heatId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timer.status").value("RUNNING"));

        // 3. Malformed JSON & oversized STOMP payloads must not corrupt lane state or crash broker
        WebSocketStompClient rawClient = new WebSocketStompClient(new StandardWebSocketClient());
        rawClient.setMessageConverter(new StringMessageConverter());
        StompHeaders judgeHeaders = new StompHeaders();
        judgeHeaders.add(ApiKeyService.HEADER_API_KEY, JUDGE_KEY);
        StompSession rawJudge = rawClient.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                judgeHeaders,
                new StompSessionHandlerAdapter() {}
        ).get(5, TimeUnit.SECONDS);
        try {
            rawJudge.send("/app/heats/" + heatId + "/lanes/1/update", "{broken-json");
            String hugeNotes = "{\"message\":\"" + "A".repeat(40_000) + "\"}";
            rawJudge.send("/app/judge-notes", hugeNotes);
            Thread.sleep(300);
        } finally {
            if (rawJudge.isConnected()) {
                rawJudge.disconnect();
            }
        }
        // Broker & heat endpoint remain healthy after malformed/large frames
        mockMvc.perform(get("/api/v1/heats/{id}", heatId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes[0].currentReps").value(0));
    }

    @Test
    @DisplayName("R2-BUG-5 [MEDIUM - CORS]: ApiKeyAuthFilter 401 response omits CORS headers when Origin is sent")
    void invalidApiKey401ResponseMustIncludeCorsHeadersForAllowedOrigin() throws Exception {
        // Baseline: valid CORS request includes Access-Control-Allow-Origin and does NOT set Allow-Credentials=true with wildcard
        MvcResult okCors = mockMvc.perform(get("/api/v1/divisions")
                        .header("Origin", "https://scoreboard.example.com"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://scoreboard.example.com"))
                .andReturn();
        assertThat(okCors.getResponse().getHeader("Access-Control-Allow-Credentials")).isNull();

        // Invalid API key rejected early in ApiKeyAuthFilter should STILL carry CORS header so browsers can read the 401 JSON
        mockMvc.perform(get("/api/v1/divisions")
                        .header("Origin", "https://scoreboard.example.com")
                        .header("X-API-Key", "invalid-key"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://scoreboard.example.com"));
    }

    @Test
    @DisplayName("HTTP Protocol Fuzzing: invalid path param types, null/empty JSON bodies, unknown enums & extreme QR sizes")
    void httpProtocolFuzzingAndExtremeQrSizes() throws Exception {
        // Invalid path param types across controllers -> 400 (never 500)
        mockMvc.perform(get("/api/v1/scores/not-a-number")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/participants/abc/schedule")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/heats/xyz/live")).andExpect(status().isBadRequest());

        // Null / empty JSON bodies -> 400
        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("null"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(""))
                .andExpect(status().isBadRequest());

        // Unknown enum query & body values -> 400
        mockMvc.perform(get("/api/v1/participants?status=BOGUS_STATUS")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v1/scores?status=BOGUS_STATUS")).andExpect(status().isBadRequest());
        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"activeScene\":\"NON_EXISTENT_SCENE\"}"))
                .andExpect(status().isBadRequest());

        // QR endpoint extreme sizes (-1, 0, Integer.MIN_VALUE, 100000, Integer.MAX_VALUE) clamp safely without OOM
        long divId = createDivision("Extreme QR Div", 1, GenderRule.ANY, null, null, null, true);
        long pId = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "QR Extreme", "waiverAccepted": true}
                """.formatted(divId)).get("id").asLong();

        for (int tinySize : new int[]{-1, 0, Integer.MIN_VALUE}) {
            byte[] png = mockMvc.perform(get("/api/v1/participants/{id}/qr?size=" + tinySize, pId))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType(MediaType.IMAGE_PNG))
                    .andReturn().getResponse().getContentAsByteArray();
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
            assertThat(img.getWidth()).isEqualTo(128);
        }
        for (int hugeSize : new int[]{100_000, Integer.MAX_VALUE}) {
            byte[] png = mockMvc.perform(get("/api/v1/participants/{id}/qr?size=" + hugeSize, pId))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
            assertThat(img.getWidth()).isEqualTo(1024);
        }

        // Empty CSV body "" returns clean 200 CsvImportResult (not 400 "Malformed JSON request payload")
        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRows").value(0));
    }

    // =========================================================================
    // 3. DIVISION / ATHLETE / PARTICIPANT MUTATION & LIFECYCLE BUGS
    // =========================================================================

    @Test
    @DisplayName("R2-BUG-6a [HIGH]: PUT /api/v1/divisions/{id} allows shrinking maxParticipants below current registered count")
    void divisionUpdateMustNotShrinkMaxParticipantsBelowRegisteredCount() throws Exception {
        long divId = createDivision("Shrink Cap Div", 1, GenderRule.ANY, null, null, 10, true);
        for (int i = 1; i <= 4; i++) {
            postJson("/api/v1/participants", ADMIN_KEY, """
                    {"divisionId": %d, "displayName": "Ath %d", "waiverAccepted": true}
                    """.formatted(divId, i));
        }

        // Shrinking maxParticipants from 10 to 2 when 4 APPROVED participants already exist must be rejected (409 or 400)
        mockMvc.perform(put("/api/v1/divisions/{id}", divId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Shrink Cap Div", "teamSize": 1, "genderRule": "ANY", "maxParticipants": 2}
                                """))
                .andExpect(status().is4xxClientError());
    }

    @Test
    @DisplayName("R2-BUG-6b [HIGH]: PUT /api/v1/divisions/{id} allows changing teamSize, genderRule, or age bounds invalidating enrolled participants")
    void divisionUpdateMustNotInvalidateAlreadyEnrolledParticipants() throws Exception {
        long divId = createDivision("Mutable Rules Div", 1, GenderRule.MALE, 18, 35, null, true);
        postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{
                    "newAthlete": {
                      "name": "Marco",
                      "surname": "Young",
                      "gender": "MALE",
                      "dateOfBirth": "%s"
                    }
                  }]
                }
                """.formatted(divId, LocalDate.now().minusYears(25)));

        // Changing teamSize from 1 -> 2 with existing 1-member participants must be rejected
        mockMvc.perform(put("/api/v1/divisions/{id}", divId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Mutable Rules Div", "teamSize": 2, "genderRule": "MALE", "minAge": 18, "maxAge": 35}
                                """))
                .andExpect(status().is4xxClientError());

        // Changing genderRule from MALE -> FEMALE with existing MALE participant must be rejected
        mockMvc.perform(put("/api/v1/divisions/{id}", divId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Mutable Rules Div", "teamSize": 1, "genderRule": "FEMALE", "minAge": 18, "maxAge": 35}
                                """))
                .andExpect(status().is4xxClientError());

        // Raising minAge to 40 with existing 25-year-old participant must be rejected
        mockMvc.perform(put("/api/v1/divisions/{id}", divId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Mutable Rules Div", "teamSize": 1, "genderRule": "MALE", "minAge": 40, "maxAge": 50}
                                """))
                .andExpect(status().is4xxClientError());
    }

    @Test
    @DisplayName("R2-BUG-6c [MEDIUM]: Division creation allows MIXED genderRule with teamSize=1")
    void divisionCreationMustRejectMixedGenderRuleWithTeamSizeOne() throws Exception {
        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name": "Impossible Solo Mixed", "teamSize": 1, "genderRule": "MIXED"}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("R2-BUG-7a [HIGH]: PUT /api/v1/athletes/{id} allows mutating gender/DOB to violate enrolled division eligibility")
    void athleteUpdateMustNotViolateEnrolledDivisionEligibility() throws Exception {
        long divId = createDivision("Masters Women 35+", 1, GenderRule.FEMALE, 35, null, null, true);
        JsonNode p = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{
                    "newAthlete": {
                      "name": "Sara",
                      "surname": "Masters",
                      "gender": "FEMALE",
                      "dateOfBirth": "%s"
                    }
                  }]
                }
                """.formatted(divId, LocalDate.now().minusYears(40)));
        long athleteId = p.get("members").get(0).get("athleteId").asLong();

        // Changing enrolled athlete's gender to MALE must be rejected (409 or 400)
        mockMvc.perform(put("/api/v1/athletes/{id}", athleteId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Sara",
                                  "surname": "Masters",
                                  "gender": "MALE",
                                  "dateOfBirth": "%s"
                                }
                                """.formatted(LocalDate.now().minusYears(40))))
                .andExpect(status().is4xxClientError());

        // Changing enrolled athlete's DOB to 20 years old (or null) must be rejected
        mockMvc.perform(put("/api/v1/athletes/{id}", athleteId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Sara",
                                  "surname": "Masters",
                                  "gender": "FEMALE",
                                  "dateOfBirth": "%s"
                                }
                                """.formatted(LocalDate.now().minusYears(20))))
                .andExpect(status().is4xxClientError());
    }

    @Test
    @DisplayName("R2-BUG-7b [MEDIUM]: Athlete creation/update accepts future dateOfBirth")
    void athleteMustRejectFutureDateOfBirth() throws Exception {
        mockMvc.perform(post("/api/v1/athletes")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Future",
                                  "surname": "Baby",
                                  "gender": "MALE",
                                  "dateOfBirth": "%s"
                                }
                                """.formatted(LocalDate.now().plusYears(5))))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("R2-BUG-8a [CRITICAL - Capacity & Concurrency]: PATCH /api/v1/participants/{id} promoting WAITLISTED -> APPROVED bypasses maxParticipants (sequential & concurrent)")
    void patchPromoteWaitlistedToApprovedMustEnforceMaxParticipantsEvenConcurrently() throws Exception {
        // Part 1: Sequential promotion when division is already at full capacity (2/2)
        long fullDivId = createDivision("Promo Full Div", 1, GenderRule.ANY, null, null, 2, true);
        for (int i = 1; i <= 2; i++) {
            postJson("/api/v1/participants", ADMIN_KEY, """
                    {"divisionId": %d, "displayName": "Approved %d", "waiverAccepted": true}
                    """.formatted(fullDivId, i));
        }
        JsonNode waitlisted = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Waitlisted 1", "waiverAccepted": true}
                """.formatted(fullDivId));
        assertThat(waitlisted.get("status").asText()).isEqualTo("WAITLISTED");

        // Attempting to promote WAITLISTED -> APPROVED when already 2/2 must fail (409 Conflict)
        mockMvc.perform(patch("/api/v1/participants/{id}", waitlisted.get("id").asLong())
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"APPROVED\"}"))
                .andExpect(status().isConflict());

        // Part 2: Concurrent promotions competing for 1 vacated slot (maxParticipants=2, 1 withdrawn -> 1 slot open, 6 waitlisted race!)
        long raceDivId = createDivision("Promo Race Div", 1, GenderRule.ANY, null, null, 2, true);
        long p1Id = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Keeper", "waiverAccepted": true}
                """.formatted(raceDivId)).get("id").asLong();
        long p2Id = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Withdrawer", "waiverAccepted": true}
                """.formatted(raceDivId)).get("id").asLong();

        List<Long> waitlistedIds = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            JsonNode w = postJson("/api/v1/participants", ADMIN_KEY, """
                    {"divisionId": %d, "displayName": "WL %d", "waiverAccepted": true}
                    """.formatted(raceDivId, i));
            assertThat(w.get("status").asText()).isEqualTo("WAITLISTED");
            waitlistedIds.add(w.get("id").asLong());
        }
        // Withdraw p2 to open exactly 1 slot
        mockMvc.perform(patch("/api/v1/participants/{id}", p2Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\": \"WITHDRAWN\"}"))
                .andExpect(status().isOk());

        HttpClient client = HttpClient.newBuilder().build();
        ExecutorService exec = Executors.newFixedThreadPool(waitlistedIds.size());
        CountDownLatch ready = new CountDownLatch(waitlistedIds.size());
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        for (Long wlId : waitlistedIds) {
            results.add(exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/participants/" + wlId))
                        .header("X-API-Key", ADMIN_KEY)
                        .header("Content-Type", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"status\":\"APPROVED\"}"))
                        .build();
                return client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
            }));
        }
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        for (Future<Integer> f : results) {
            f.get(15, TimeUnit.SECONDS);
        }
        exec.shutdownNow();

        long approvedCount = participantRepository.findAllByDivisionIdOrderByBibNumberAscDisplayNameAsc(raceDivId).stream()
                .filter(p -> p.getStatus() == ParticipantStatus.APPROVED)
                .count();
        assertThat(approvedCount)
                .as("Concurrent WAITLISTED->APPROVED promotions oversubscribed capacity 2 (got %d APPROVED; keeper=%d)", approvedCount, p1Id)
                .isEqualTo(2);
    }

    @Test
    @DisplayName("R2-BUG-8b [HIGH]: Non-positive bibNumber (0 or negative) accepted on POST & PATCH /api/v1/participants")
    void participantBibNumberMustBePositiveOnCreateAndUpdate() throws Exception {
        long divId = createDivision("Bib Pos Div", 1, GenderRule.ANY, null, null, null, true);

        // Negative bib on POST must return 400
        mockMvc.perform(post("/api/v1/participants")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"divisionId": %d, "displayName": "Neg Bib", "bibNumber": -5, "waiverAccepted": true}
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());

        // Zero bib on POST must return 400
        mockMvc.perform(post("/api/v1/participants")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"divisionId": %d, "displayName": "Zero Bib", "bibNumber": 0, "waiverAccepted": true}
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());

        // Negative bib on PATCH must return 400
        long pId = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "Valid Bib", "bibNumber": 10, "waiverAccepted": true}
                """.formatted(divId)).get("id").asLong();
        mockMvc.perform(patch("/api/v1/participants/{id}", pId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bibNumber\": -1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("R2-BUG-8c [HIGH]: PATCH /api/v1/participants/{id} division move bypasses eligibility, teamSize, maxParticipants & corrupts existing scores")
    void patchDivisionMoveMustEnforceEligibilityCapacityAndRejectScoredParticipant() throws Exception {
        long openMenDiv = createDivision("Open Men", 1, GenderRule.MALE, null, null, null, true);
        long womenTeamDiv = createDivision("Women Pairs", 2, GenderRule.FEMALE, 35, null, null, true);
        long fullMenDiv = createDivision("Full Men", 1, GenderRule.MALE, null, null, 1, true);

        JsonNode mover = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Luca", "surname": "Mover", "gender": "MALE", "dateOfBirth": "%s"}}]
                }
                """.formatted(openMenDiv, LocalDate.now().minusYears(25)));
        long moverId = mover.get("id").asLong();

        // Fill fullMenDiv to 1/1
        postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Cap", "surname": "Holder", "gender": "MALE"}}]
                }
                """.formatted(fullMenDiv));

        // 1. Moving solo 25yo MALE into teamSize=2 FEMALE 35+ division must fail (400)
        mockMvc.perform(patch("/api/v1/participants/{id}", moverId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"divisionId\": " + womenTeamDiv + "}"))
                .andExpect(status().is4xxClientError());

        // 2. Moving APPROVED participant into already-full division (1/1) must fail (409)
        mockMvc.perform(patch("/api/v1/participants/{id}", moverId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"divisionId\": " + fullMenDiv + ", \"bibNumber\": 99}"))
                .andExpect(status().isConflict());

        // 3. Moving participant who ALREADY has scores in openMenDiv into another eligible division must fail (409)
        long eligibleMenDiv = createDivision("RX Men", 1, GenderRule.MALE, null, null, null, true);
        JsonNode wod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "WOD 1",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(openMenDiv));
        long blockId = wod.get("blocks").get(0).get("id").asLong();
        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId": %d, "workoutBlockId": %d, "reps": 180}
                """.formatted(moverId, blockId));

        mockMvc.perform(patch("/api/v1/participants/{id}", moverId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"divisionId\": " + eligibleMenDiv + ", \"bibNumber\": 50}"))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("R2-BUG-9 [MEDIUM]: POST /api/v1/participants/check-in ignores mismatched participantId when checkInCode is also provided")
    void checkInMustRejectConflictingCheckInCodeAndParticipantId() throws Exception {
        long divId = createDivision("CheckIn Mismatch Div", 1, GenderRule.ANY, null, null, 2, true);
        JsonNode p1 = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "P1", "waiverAccepted": true}
                """.formatted(divId));
        JsonNode p2 = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "P2", "waiverAccepted": true}
                """.formatted(divId));

        // Passing P1's checkInCode paired with P2's participantId is contradictory and must return 400 (not silently check in P1)
        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"checkInCode": "%s", "participantId": %d}
                                """.formatted(p1.get("checkInCode").asText(), p2.get("id").asLong())))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Check-in Regression: PENDING and WAITLISTED rejected by both code and ID; DELETE referenced Athlete returns 409")
    void checkInPendingAndWaitlistedRejectedByBothCodeAndId() throws Exception {
        long divId = createDivision("CheckIn Status Div", 1, GenderRule.ANY, null, null, 1, true);
        JsonNode p1 = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Pending", "surname": "Guy"}}]
                }
                """.formatted(divId));
        long p1Id = p1.get("id").asLong();
        String p1Code = p1.get("checkInCode").asText();
        long athleteId = p1.get("members").get(0).get("athleteId").asLong();

        // Set p1 to PENDING
        mockMvc.perform(patch("/api/v1/participants/{id}", p1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PENDING\"}"))
                .andExpect(status().isOk());

        // PENDING rejected by code AND by ID
        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"checkInCode\":\"" + p1Code + "\"}"))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p1Id + "}"))
                .andExpect(status().isConflict());

        // Waitlisted rejected by ID too
        JsonNode wl = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "WL", "surname": "Guy"}}]
                }
                """.formatted(divId));
        assertThat(wl.get("status").asText()).isEqualTo("WAITLISTED");
        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + wl.get("id").asLong() + "}"))
                .andExpect(status().isConflict());

        // Deleting athlete referenced by ParticipantMember returns clean 409 (never 500)
        mockMvc.perform(delete("/api/v1/athletes/{id}", athleteId)
                        .header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());
    }

    @Test
    @DisplayName("R2-BUG-14 [MEDIUM]: Creating a SELECT custom registration field with empty/null options must be rejected")
    void selectCustomFieldRequiresNonEmptyOptions() throws Exception {
        mockMvc.perform(post("/api/v1/event-config/custom-fields")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"fieldKey":"empty_select","label":"Empty Select","fieldType":"SELECT","required":true,"options":[]}
                                """))
                .andExpect(status().isBadRequest());
    }

    // =========================================================================
    // 4. ALL CSV EXPORTS & CONCURRENT CSV IMPORTS
    // =========================================================================

    @Test
    @DisplayName("CSV Exports Formula Neutralization Regression: ALL 4 exports neutralize =, +, -, @, \\t=, leading-space =, and \\r+")
    void allFourCsvExportsNeutralizeFormulaPrefixesIncludingLeadingWhitespaceTabAndCr() throws Exception {
        long divId = createDivision("=DivFormula", 1, GenderRule.ANY, null, null, null, true);
        // Note: displayName is trimmed on register(), whereas boxClub/country preserve leading tab/space/CR
        JsonNode p1 = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "displayName": "=1+1",
                  "boxClub": "\\t=1+1",
                  "country": "\\r+1+1",
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "@SUM(1,2)", "surname": "Safe", "gender": "MALE"}}]
                }
                """.formatted(divId));
        long p1Id = p1.get("id").asLong();
        postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "displayName": "-2+3",
                  "boxClub": " =SUM(1,2)",
                  "country": "+3+4",
                  "waiverAccepted": true,
                  "members": [{"newAthlete": {"name": "Second", "surname": "Formula", "gender": "FEMALE"}}]
                }
                """.formatted(divId));

        JsonNode wod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "+WODFormula",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "scoresRevealed": true,
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreLabel":"=1A","scoreType":"REPS"}]
                }
                """.formatted(divId));
        long wodId = wod.get("id").asLong();
        long blockId = wod.get("blocks").get(0).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId": %d, "workoutBlockId": %d, "reps": 100}
                """.formatted(p1Id, blockId));

        long arenaId = createArena("-ArenaFormula", 2);
        JsonNode heat = postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId": %d, "arenaId": %d, "heatNumber": 1}
                """.formatted(wodId, arenaId));
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heat.get("id").asLong())
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p1Id + "}"))
                .andExpect(status().isOk());

        // 1. Participants CSV
        String pCsv = mockMvc.perform(get("/api/v1/participants/export-csv?divisionId=" + divId)
                        .header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(pCsv).contains("'=DivFormula");
        assertThat(pCsv).contains("'=1+1");
        assertThat(pCsv).contains("'\t=1+1");
        assertThat(pCsv).contains("' =SUM(1,2)");
        assertThat(pCsv).contains("'\r+1+1");
        assertThat(pCsv).contains("'@SUM(1,2)");
        assertThat(pCsv).contains("'-2+3");
        assertThat(pCsv).contains("'+3+4");

        // 2. Leaderboard CSV
        String lbCsv = mockMvc.perform(get("/api/v1/leaderboard/division/{id}/export-csv", divId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(lbCsv).contains("'=1A (+WODFormula)");
        assertThat(lbCsv).contains("'=1+1");
        assertThat(lbCsv).contains("'\t=1+1");
        assertThat(lbCsv).contains("' =SUM(1,2)");

        // 3. Workout Scores CSV
        String sCsv = mockMvc.perform(get("/api/v1/scores/export-csv?workoutId=" + wodId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(sCsv).contains("'+WODFormula");
        assertThat(sCsv).contains("'=1A");
        assertThat(sCsv).contains("'=1+1");

        // 4. Heat Sheet CSV
        String hCsv = mockMvc.perform(get("/api/v1/heats/export-csv?workoutId=" + wodId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(hCsv).contains("'-ArenaFormula");
        assertThat(hCsv).contains("'=DivFormula");
        assertThat(hCsv).contains("'+WODFormula");
        assertThat(hCsv).contains("'=1+1");
        assertThat(hCsv).contains("'\t=1+1");
    }

    @Test
    @DisplayName("R2-BUG-10a [CRITICAL - Concurrency]: Concurrent CSV imports racing on auto-creating the same new division skip valid rows with unique constraint errors")
    void concurrentCsvImportsAutoCreatingSameNewDivisionMustNotDropValidRows() throws Exception {
        int threads = 8;
        int waves = 3;
        HttpClient client = HttpClient.newBuilder().build();
        int totalImported = 0;
        int totalSkipped = 0;
        List<String> allErrors = new ArrayList<>();

        for (int wave = 0; wave < waves; wave++) {
            final int w = wave;
            String divName = "Brand New Concurrent Div " + w;
            ExecutorService exec = Executors.newFixedThreadPool(threads);
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<JsonNode>> futures = new ArrayList<>();

            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(exec.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    String csv = "division,display_name,athlete_name,athlete_surname,email,gender\n"
                            + divName + ",Runner " + w + "_" + idx + ",First" + idx + ",Last" + idx
                            + ",csvrace" + w + "_" + idx + "@example.com,MALE\n";
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/participants/import-csv"))
                            .header("X-API-Key", ADMIN_KEY)
                            .header("Content-Type", "text/csv")
                            .POST(HttpRequest.BodyPublishers.ofString(csv))
                            .build();
                    HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                    assertThat(resp.statusCode()).isEqualTo(200);
                    return objectMapper.readTree(resp.body());
                }));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            for (Future<JsonNode> f : futures) {
                JsonNode res = f.get(15, TimeUnit.SECONDS);
                totalImported += res.get("importedCount").asInt();
                totalSkipped += res.get("skippedCount").asInt();
                res.get("errors").forEach(e -> allErrors.add(e.asText()));
            }
            exec.shutdownNow();
        }

        assertThat(totalSkipped)
                .as("Concurrent CSV imports racing to auto-create division dropped %d valid rows with errors: %s", totalSkipped, allErrors)
                .isZero();
        assertThat(totalImported).isEqualTo(threads * waves);
    }

    @Test
    @DisplayName("R2-BUG-10b [HIGH - Concurrency / Schema Parity]: Concurrent POST /api/v1/divisions with case-variant names inserts duplicate divisions and bricks findByNameIgnoreCase")
    void concurrentCaseVariantDivisionCreationMustNotInsertDuplicateDivisions() throws Exception {
        int waves = 5;
        HttpClient client = HttpClient.newBuilder().build();
        List<String> violations = new ArrayList<>();

        for (int wave = 0; wave < waves; wave++) {
            String base = "CaseRaceDiv" + wave;
            String[] variants = {
                    base,
                    base.toLowerCase(Locale.ROOT),
                    base.toUpperCase(Locale.ROOT),
                    "cAseRaceDiv" + wave,
                    "caSeRaceDiv" + wave,
                    "casERaceDiv" + wave,
                    "caseRAceDiv" + wave,
                    "caseRaCeDiv" + wave
            };
            ExecutorService exec = Executors.newFixedThreadPool(variants.length);
            CountDownLatch ready = new CountDownLatch(variants.length);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> statuses = new ArrayList<>();

            for (String name : variants) {
                statuses.add(exec.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/divisions"))
                            .header("X-API-Key", ADMIN_KEY)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"" + name + "\"}"))
                            .build();
                    return client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                }));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            List<Integer> returnedCodes = new ArrayList<>();
            for (Future<Integer> f : statuses) {
                returnedCodes.add(f.get(15, TimeUnit.SECONDS));
            }
            exec.shutdownNow();

            List<String> matching = divisionRepository.findAll().stream()
                    .map(d -> d.getName())
                    .filter(n -> n.equalsIgnoreCase(base))
                    .toList();
            if (matching.size() != 1 || returnedCodes.stream().anyMatch(c -> c != 201 && c != 409)) {
                violations.add("wave " + wave + ": persisted=" + matching + ", statuses=" + returnedCodes);
            }
        }

        assertThat(violations)
                .as("Concurrent case-variant division creation violated case-insensitive uniqueness: %s", violations)
                .isEmpty();
    }

    @Test
    @DisplayName("R2-BUG-10c [HIGH - Concurrency / Schema Parity]: Concurrent POST /api/v1/arenas with case-variant names must not insert duplicate arenas")
    void concurrentCaseVariantArenaCreationMustNotInsertDuplicateArenas() throws Exception {
        int waves = 5;
        HttpClient client = HttpClient.newBuilder().build();
        List<String> violations = new ArrayList<>();

        for (int wave = 0; wave < waves; wave++) {
            String base = "CaseRaceArena" + wave;
            String[] variants = {
                    base,
                    base.toLowerCase(Locale.ROOT),
                    base.toUpperCase(Locale.ROOT),
                    "cAseRaceArena" + wave,
                    "caSeRaceArena" + wave,
                    "casERaceArena" + wave,
                    "caseRAceArena" + wave,
                    "caseRaCeArena" + wave
            };
            ExecutorService exec = Executors.newFixedThreadPool(variants.length);
            CountDownLatch ready = new CountDownLatch(variants.length);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> statuses = new ArrayList<>();

            for (String name : variants) {
                statuses.add(exec.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/arenas"))
                            .header("X-API-Key", ADMIN_KEY)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"" + name + "\",\"laneCount\":6}"))
                            .build();
                    return client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                }));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            List<Integer> returnedCodes = new ArrayList<>();
            for (Future<Integer> f : statuses) {
                returnedCodes.add(f.get(15, TimeUnit.SECONDS));
            }
            exec.shutdownNow();

            List<String> matching = arenaRepository.findAll().stream()
                    .map(a -> a.getName())
                    .filter(n -> n.equalsIgnoreCase(base))
                    .toList();
            if (matching.size() != 1 || returnedCodes.stream().anyMatch(c -> c != 201 && c != 409)) {
                violations.add("wave " + wave + ": persisted=" + matching + ", statuses=" + returnedCodes);
            }
            assertThat(arenaRepository.findByNameIgnoreCase(base)).isPresent();
        }

        assertThat(violations)
                .as("Concurrent case-variant arena creation violated case-insensitive uniqueness: %s", violations)
                .isEmpty();
    }

    @Test
    @DisplayName("R2-BUG-10d [HIGH - Concurrency / Schema Parity]: Concurrent POST /api/v1/judges with case-variant codes must not insert duplicate judges")
    void concurrentCaseVariantJudgeCreationMustNotInsertDuplicateJudges() throws Exception {
        int waves = 5;
        HttpClient client = HttpClient.newBuilder().build();
        List<String> violations = new ArrayList<>();

        for (int wave = 0; wave < waves; wave++) {
            String base = "JdgRace-" + wave;
            String[] variants = {
                    base,
                    base.toLowerCase(Locale.ROOT),
                    base.toUpperCase(Locale.ROOT),
                    "jDgRace-" + wave,
                    "jdGRace-" + wave,
                    "jdgRAce-" + wave,
                    "jdgRaCe-" + wave,
                    "JDGraCE-" + wave
            };
            ExecutorService exec = Executors.newFixedThreadPool(variants.length);
            CountDownLatch ready = new CountDownLatch(variants.length);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Integer>> statuses = new ArrayList<>();

            for (int i = 0; i < variants.length; i++) {
                final int idx = i;
                final String code = variants[i];
                statuses.add(exec.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/judges"))
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"name\":\"Judge" + idx + "\",\"surname\":\"Race\",\"code\":\"" + code + "\"}"))
                            .build();
                    return client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                }));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            List<Integer> returnedCodes = new ArrayList<>();
            for (Future<Integer> f : statuses) {
                returnedCodes.add(f.get(15, TimeUnit.SECONDS));
            }
            exec.shutdownNow();

            List<String> matching = judgeRepository.findAll().stream()
                    .map(j -> j.getCode())
                    .filter(c -> c.equalsIgnoreCase(base))
                    .toList();
            if (matching.size() != 1 || returnedCodes.stream().anyMatch(c -> c != 201 && c != 409)) {
                violations.add("wave " + wave + ": persisted=" + matching + ", statuses=" + returnedCodes);
            }
            assertThat(judgeRepository.findByCodeIgnoreCase(base)).isPresent();
            mockMvc.perform(get("/api/v1/judges/by-code/{code}", base.toLowerCase(Locale.ROOT))
                            .header("X-API-Key", JUDGE_KEY))
                    .andExpect(status().isOk());
        }

        assertThat(violations)
                .as("Concurrent case-variant judge creation violated case-insensitive uniqueness: %s", violations)
                .isEmpty();
    }

    @Test
    @DisplayName("R2-BUG-11 [MEDIUM]: GET /api/v1/heats/export-csv ignores arenaId when workoutId is also provided")
    void heatSheetCsvExportMustApplyBothWorkoutIdAndArenaIdFiltersTogether() throws Exception {
        long divId = createDivision("Heat CSV Filter Div", 1, GenderRule.ANY, null, null, null, true);
        long wodId = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "WOD 1",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId)).get("id").asLong();
        long arenaA = createArena("Arena Alpha", 2);
        long arenaB = createArena("Arena Beta", 2);

        postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId": %d, "arenaId": %d, "heatNumber": 1}
                """.formatted(wodId, arenaA));
        postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId": %d, "arenaId": %d, "heatNumber": 2}
                """.formatted(wodId, arenaB));

        String csv = mockMvc.perform(get("/api/v1/heats/export-csv?workoutId=" + wodId + "&arenaId=" + arenaA))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(csv).contains("Arena Alpha");
        assertThat(csv)
                .as("GET /api/v1/heats/export-csv ignored arenaId=%d when workoutId=%d was also passed", arenaA, wodId)
                .doesNotContain("Arena Beta");
    }

    @Test
    @DisplayName("R2-BUG-12 [MEDIUM]: GET /api/v1/scores/export-csv returns 200 empty CSV instead of 404 for nonexistent workoutId")
    void exportWorkoutScoresCsvMustReturn404ForNonexistentWorkout() throws Exception {
        mockMvc.perform(get("/api/v1/scores/export-csv?workoutId=999999"))
                .andExpect(status().isNotFound());
    }

    @Test
    @DisplayName("R2-BUG-13a [HIGH]: CSV import bypasses @Email and positive bib_number validation")
    void csvImportMustValidateEmailFormatAndPositiveBibNumber() throws Exception {
        String csv = """
                division,display_name,athlete_name,athlete_surname,email,gender,bib_number
                Val CSV Div,Bad Email,John,BadEmail,not-a-valid-email,MALE,1
                Val CSV Div,Neg Bib,Jane,NegBib,jane@example.com,FEMALE,-7
                """;

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(csv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedCount").value(0))
                .andExpect(jsonPath("$.skippedCount").value(2))
                .andExpect(jsonPath("$.errors", hasSize(2)));
    }

    @Test
    @DisplayName("R2-BUG-13b [HIGH]: CSV import leaves orphan auto-created Division in DB when all its rows fail registration")
    void csvImportMustNotLeaveOrphanAutoCreatedDivisionWhenAllItsRowsFail() throws Exception {
        // Make a required custom field so every CSV row (which carries customFields=null) fails register()
        postJson("/api/v1/event-config/custom-fields", ADMIN_KEY, """
                {"fieldKey":"mandatory_code","label":"Mandatory Code","fieldType":"TEXT","required":true}
                """);

        String csv = """
                division,display_name,athlete_name,athlete_surname,gender
                Ghost Orphan Div,Failed Athlete,John,Doe,MALE
                """;

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(csv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedCount").value(0))
                .andExpect(jsonPath("$.skippedCount").value(1));

        assertThat(divisionRepository.findByNameIgnoreCase("Ghost Orphan Div"))
                .as("CSV import left orphan empty division 'Ghost Orphan Div' in DB after row failed!")
                .isEmpty();
    }

    @Test
    @DisplayName("R2-BUG-13c [HIGH]: Team CSV import with blank athlete columns imports 0-member team bypassing teamSize and genderRule")
    void teamCsvImportWithoutAthleteMembersMustNotBypassTeamSizeAndEligibility() throws Exception {
        createDivision("Mixed Pairs CSV", 2, GenderRule.MIXED, null, null, null, true);

        String csv = """
                division,display_name,athlete_name,athlete_surname,gender
                Mixed Pairs CSV,Empty Ghost Team,,,
                """;

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(csv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedCount").value(0))
                .andExpect(jsonPath("$.skippedCount").value(1));
    }

    @Test
    @DisplayName("CSV Import Edge Cases Regression: CRLF line endings, extra/missing columns, invalid teamSize & duplicate team email")
    void csvImportCrlfExtraMissingColumnsAndTeamValidation() throws Exception {
        createDivision("Team2 Div", 2, GenderRule.MIXED, null, null, null, true);

        // CRLF line endings + extra trailing columns + missing optional columns
        String crlfCsv = "division,display_name,athlete_name,athlete_surname,gender,extra_col\r\n"
                + "CRLF Div,Alice One,Alice,One,FEMALE,ignored_value\r\n"
                + "CRLF Div,Bob Two,Bob,Two\r\n" // fewer columns than header
                + "Team2 Div,Team Good,Tom,One,MALE,x\r\n"
                + "Team2 Div,Team Good,Tina,Two,FEMALE,y\r\n"
                + "Team2 Div,Team Short,Solo,Guy,MALE,z\r\n"; // only 1 member for teamSize=2

        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(crlfCsv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalRows").value(5))
                .andExpect(jsonPath("$.importedCount").value(3)) // Alice, Bob, Team Good
                .andExpect(jsonPath("$.skippedCount").value(1)); // Team Short

        // Duplicate email within same 2-member team is cleanly rejected
        String dupTeamEmailCsv = """
                division,display_name,athlete_name,athlete_surname,email,gender
                Team2 Div,Team DupEmail,M1,A,same@example.com,MALE
                Team2 Div,Team DupEmail,F1,B,same@example.com,FEMALE
                """;
        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(dupTeamEmailCsv))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedCount").value(0))
                .andExpect(jsonPath("$.skippedCount").value(2));
    }

    @Test
    @DisplayName("Concurrent CSV Imports Regression: parallel imports into pre-existing capped division enforce maxParticipants & unique bibs")
    void concurrentCsvImportsIntoExistingCappedDivisionEnforceCapacityAndUniqueBibs() throws Exception {
        int capacity = 3;
        int threads = 8;
        long divId = createDivision("PreExisting CSV Cap", 1, GenderRule.ANY, null, null, capacity, true);

        HttpClient client = HttpClient.newBuilder().build();
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<JsonNode>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final int idx = i;
            futures.add(exec.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                String csv = "division,display_name,athlete_name,athlete_surname,email,gender\n"
                        + "PreExisting CSV Cap,CSV Ath " + idx + ",F" + idx + ",L" + idx
                        + ",cap" + idx + "@example.com,MALE\n";
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/api/v1/participants/import-csv"))
                        .header("X-API-Key", ADMIN_KEY)
                        .header("Content-Type", "text/csv")
                        .POST(HttpRequest.BodyPublishers.ofString(csv))
                        .build();
                HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                assertThat(resp.statusCode()).isEqualTo(200);
                return objectMapper.readTree(resp.body());
            }));
        }

        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        go.countDown();
        for (Future<JsonNode> f : futures) {
            JsonNode res = f.get(15, TimeUnit.SECONDS);
            assertThat(res.get("importedCount").asInt()).isEqualTo(1);
            assertThat(res.get("skippedCount").asInt()).isZero();
        }
        exec.shutdownNow();

        List<Participant> all = participantRepository.findAllByDivisionIdOrderByBibNumberAscDisplayNameAsc(divId);
        assertThat(all).hasSize(threads);
        assertThat(all.stream().filter(p -> p.getStatus() == ParticipantStatus.APPROVED).count()).isEqualTo(capacity);
        assertThat(all.stream().filter(p -> p.getStatus() == ParticipantStatus.WAITLISTED).count()).isEqualTo(threads - capacity);
        assertThat(all.stream().map(Participant::getBibNumber).distinct().count()).isEqualTo(threads);
    }

    // =========================================================================
    // HELPER METHODS
    // =========================================================================

    private void assertRoleStatus(String method, String path, String body, String apiKey, int expectedStatus) throws Exception {
        var builder = switch (method) {
            case "GET" -> get(path);
            case "POST" -> post(path);
            case "PUT" -> put(path);
            case "PATCH" -> patch(path);
            case "DELETE" -> delete(path);
            default -> throw new IllegalArgumentException("Unsupported method: " + method);
        };
        if (apiKey != null) {
            builder.header("X-API-Key", apiKey);
        }
        if (body != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(body);
        }
        mockMvc.perform(builder).andExpect(status().is(expectedStatus));
    }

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

    private long seedRunningHeat() throws Exception {
        long divId = createDivision("WS Fuzz Div", 1, GenderRule.ANY, null, null, null, true);
        long pId = postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId": %d, "displayName": "WS Fuzz Ath", "waiverAccepted": true}
                """.formatted(divId)).get("id").asLong();
        long wodId = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "WS Fuzz WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId)).get("id").asLong();
        long arenaId = createArena("WS Fuzz Arena", 4);
        long heatId = postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId": %d, "arenaId": %d, "heatNumber": 1, "countdownSeconds": 0}
                """.formatted(wodId, arenaId)).get("id").asLong();
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + pId + "}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());
        return heatId;
    }

    private StompSession connectJsonStomp(String apiKey, BlockingQueue<Throwable> errors) throws Exception {
        WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
        client.setMessageConverter(new JacksonJsonMessageConverter());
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

    private String sendRawStompFrameAndAwaitResponse(String frame) throws Exception {
        BlockingQueue<String> responses = new LinkedBlockingQueue<>();
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        Session wsSession = container.connectToServer(new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                session.addMessageHandler(String.class, responses::offer);
            }
        }, ClientEndpointConfig.Builder.create().build(), URI.create("ws://localhost:" + port + "/ws"));

        try {
            wsSession.getBasicRemote().sendText(frame);
            String resp = responses.poll(2, TimeUnit.SECONDS);
            return resp != null ? resp : "";
        } finally {
            if (wsSession.isOpen()) {
                wsSession.close();
            }
        }
    }

    private List<String> sendRawStompSequence(String firstFrame, String secondFrame) throws Exception {
        BlockingQueue<String> responses = new LinkedBlockingQueue<>();
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        Session wsSession = container.connectToServer(new Endpoint() {
            @Override
            public void onOpen(Session session, EndpointConfig config) {
                session.addMessageHandler(String.class, responses::offer);
            }
        }, ClientEndpointConfig.Builder.create().build(), URI.create("ws://localhost:" + port + "/ws"));

        List<String> received = new ArrayList<>();
        try {
            wsSession.getBasicRemote().sendText(firstFrame);
            String first = responses.poll(2, TimeUnit.SECONDS);
            if (first != null) {
                received.add(first);
            }
            if (wsSession.isOpen()) {
                wsSession.getBasicRemote().sendText(secondFrame);
                String second = responses.poll(1500, TimeUnit.MILLISECONDS);
                if (second != null) {
                    received.add(second);
                }
            }
            return received;
        } finally {
            if (wsSession.isOpen()) {
                wsSession.close();
            }
        }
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
