package org.demarzo.f2livescoring;

import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.service.LeaderboardService;
import org.demarzo.f2livescoring.service.ScoreFormatter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class ScoringAndLeaderboardRound2StressTest {

    private static final String ADMIN_KEY = "test-admin-key";
    private static final String HEAD_JUDGE_KEY = "test-head-judge-key";
    private static final String JUDGE_KEY = "test-judge-key";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private LeaderboardService leaderboardService;

    @BeforeEach
    void resetDatabase() {
        cleanTables();
    }

    @AfterEach
    void cleanupDatabase() {
        cleanTables();
    }

    private void cleanTables() {
        jdbcTemplate.execute("DELETE FROM judge_note");
        jdbcTemplate.execute("DELETE FROM announcement");
        jdbcTemplate.execute("UPDATE broadcast_state SET active_scene='IDLE', active_heat_id=NULL, active_division_id=NULL, active_slide_id=NULL, ticker_text=NULL WHERE id=1");
        jdbcTemplate.execute("DELETE FROM broadcast_slide");
        jdbcTemplate.execute("DELETE FROM appeal");
        jdbcTemplate.execute("DELETE FROM score_audit_log");
        jdbcTemplate.execute("DELETE FROM score");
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
        jdbcTemplate.execute("""
                UPDATE event_config SET
                    name='F2 Live Competition',
                    description='Reset for Round 2 test',
                    registration_open=TRUE,
                    registration_start_date=NULL,
                    registration_end_date=NULL,
                    waiver_text=NULL,
                    scoring_system='LOW_POINT',
                    high_point_table_json=NULL,
                    high_point_max=100,
                    high_point_step=5,
                    tiebreak_strategy='COUNTBACK_THEN_LAST_WORKOUT',
                    auto_validate_scores=TRUE,
                    require_athlete_confirmation=FALSE,
                    leaderboard_frozen=FALSE,
                    frozen_after_event_number=NULL
                WHERE id=1
                """);
    }

    // =========================================================================
    // GROUP 1: LEADERBOARD & SCORING MATH DEEP EDGE CASES
    // =========================================================================

    @Test
    void multiBlockWorkoutWithMixedMultipliersUnderLowAndHighPoint() throws Exception {
        long divId = createDivision("Mixed Mult Div", null, null);
        long p1 = createParticipant(divId, "Alpha").get("id").asLong();
        long p2 = createParticipant(divId, "Beta").get("id").asLong();
        long p3 = createParticipant(divId, "Gamma").get("id").asLong();

        // 4 scored blocks with multipliers: 0.0, 0.5, 1.5, 2.0
        JsonNode workout = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Mixed Multipliers Event",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreLabel":"1A","scoreType":"REPS","pointsMultiplier":0.0},
                    {"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"REPS","pointsMultiplier":0.5},
                    {"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreLabel":"1C","scoreType":"REPS","pointsMultiplier":1.5},
                    {"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreLabel":"1D","scoreType":"REPS","pointsMultiplier":2.0}
                  ]
                }
                """.formatted(divId));

        long b0 = workout.get("blocks").get(0).get("id").asLong();
        long b1 = workout.get("blocks").get(1).get("id").asLong();
        long b2 = workout.get("blocks").get(2).get("id").asLong();
        long b3 = workout.get("blocks").get(3).get("id").asLong();

        // b0 (0.0x): p1=1st, p2=2nd, p3=3rd -> 0, 0, 0
        submitReps(p1, b0, 300); submitReps(p2, b0, 200); submitReps(p3, b0, 100);
        // b1 (0.5x): p1=1st, p2=2nd, p3=3rd
        submitReps(p1, b1, 300); submitReps(p2, b1, 200); submitReps(p3, b1, 100);
        // b2 (1.5x): p2=1st, p3=2nd, p1=3rd
        submitReps(p2, b2, 300); submitReps(p3, b2, 200); submitReps(p1, b2, 100);
        // b3 (2.0x): p3=1st, p1=2nd, p2=3rd
        submitReps(p3, b3, 300); submitReps(p1, b3, 200); submitReps(p2, b3, 100);

        // LOW_POINT:
        // p1: 1*0 + 1*0.5 + 3*1.5 + 2*2.0 = 0 + 0.5 + 4.5 + 4.0 = 9.0
        // p2: 2*0 + 2*0.5 + 1*1.5 + 3*2.0 = 0 + 1.0 + 1.5 + 6.0 = 8.5
        // p3: 3*0 + 3*0.5 + 2*1.5 + 1*2.0 = 0 + 1.5 + 3.0 + 2.0 = 6.5
        MvcResult lowRes = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode lowLb = objectMapper.readTree(lowRes.getResponse().getContentAsString());
        assertThat(lowLb.get("standings").get(0).get("participantId").asLong()).isEqualTo(p3);
        assertThat(lowLb.get("standings").get(0).get("totalPoints").decimalValue()).isEqualByComparingTo("6.5");
        assertThat(lowLb.get("standings").get(1).get("participantId").asLong()).isEqualTo(p2);
        assertThat(lowLb.get("standings").get(1).get("totalPoints").decimalValue()).isEqualByComparingTo("8.5");
        assertThat(lowLb.get("standings").get(2).get("participantId").asLong()).isEqualTo(p1);
        assertThat(lowLb.get("standings").get(2).get("totalPoints").decimalValue()).isEqualByComparingTo("9");

        // HIGH_POINT with table [100, 80, 60]:
        // p3: 0 + 60*0.5(30) + 80*1.5(120) + 100*2.0(200) = 350
        // p2: 0 + 80*0.5(40) + 100*1.5(150) + 60*2.0(120) = 310
        // p1: 0 + 100*0.5(50) + 60*1.5(90) + 80*2.0(160) = 300
        updateEventConfig("""
                {
                  "name": "High Point Mixed Mult",
                  "scoringSystem": "HIGH_POINT",
                  "highPointTable": [100, 80, 60],
                  "autoValidateScores": true
                }
                """);
        MvcResult highRes = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode highLb = objectMapper.readTree(highRes.getResponse().getContentAsString());
        assertThat(highLb.get("standings").get(0).get("participantId").asLong()).isEqualTo(p3);
        assertThat(highLb.get("standings").get(0).get("totalPoints").decimalValue()).isEqualByComparingTo("350");
        assertThat(highLb.get("standings").get(1).get("participantId").asLong()).isEqualTo(p2);
        assertThat(highLb.get("standings").get(1).get("totalPoints").decimalValue()).isEqualByComparingTo("310");
        assertThat(highLb.get("standings").get(2).get("participantId").asLong()).isEqualTo(p1);
        assertThat(highLb.get("standings").get(2).get("totalPoints").decimalValue()).isEqualByComparingTo("300");
    }

    @Test
    void highPointTableShortEmptyAndNegativeValueValidation() throws Exception {
        // Negative value in highPointTable must be rejected with 400
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Neg Table",
                                  "scoringSystem": "HIGH_POINT",
                                  "highPointTable": [100, -10, 50],
                                  "autoValidateScores": true
                                }
                                """))
                .andExpect(status().isBadRequest());

        // Short table [100, 80] with step 35 across 5 athletes -> 100, 80, 45, 10, 0 (floored at 0)
        updateEventConfig("""
                {
                  "name": "Short Table",
                  "scoringSystem": "HIGH_POINT",
                  "highPointTable": [100, 80],
                  "highPointMax": 100,
                  "highPointStep": 35,
                  "autoValidateScores": true
                }
                """);
        long divId = createDivision("Short Table Div", null, null);
        long[] p = new long[5];
        for (int i = 0; i < 5; i++) {
            p[i] = createParticipant(divId, "P" + (i + 1)).get("id").asLong();
        }
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();
        for (int i = 0; i < 5; i++) {
            submitReps(p[i], b1, 500 - i * 50);
        }

        MvcResult res = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode lb = objectMapper.readTree(res.getResponse().getContentAsString());
        assertThat(lb.get("standings").get(0).get("totalPoints").decimalValue()).isEqualByComparingTo("100");
        assertThat(lb.get("standings").get(1).get("totalPoints").decimalValue()).isEqualByComparingTo("80");
        assertThat(lb.get("standings").get(2).get("totalPoints").decimalValue()).isEqualByComparingTo("45");
        assertThat(lb.get("standings").get(3).get("totalPoints").decimalValue()).isEqualByComparingTo("10");
        assertThat(lb.get("standings").get(4).get("totalPoints").decimalValue()).isEqualByComparingTo("0");

        // Empty table -> falls back to linear highPointMax=50, highPointStep=20 -> 50, 30, 10, 0, 0
        updateEventConfig("""
                {
                  "name": "Empty Table Linear",
                  "scoringSystem": "HIGH_POINT",
                  "highPointTable": [],
                  "highPointMax": 50,
                  "highPointStep": 20,
                  "autoValidateScores": true
                }
                """);
        MvcResult linRes = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode linLb = objectMapper.readTree(linRes.getResponse().getContentAsString());
        assertThat(linLb.get("standings").get(0).get("totalPoints").decimalValue()).isEqualByComparingTo("50");
        assertThat(linLb.get("standings").get(2).get("totalPoints").decimalValue()).isEqualByComparingTo("10");
        assertThat(linLb.get("standings").get(3).get("totalPoints").decimalValue()).isEqualByComparingTo("0");
    }

    @Test
    void threeWayTiesAcrossAllTiebreakStrategiesAndCappedZeroNullPenaltyEdgeCases() throws Exception {
        long divId = createDivision("3-Way Tie Div", null, null);
        long pA = createParticipant(divId, "A").get("id").asLong();
        long pB = createParticipant(divId, "B").get("id").asLong();
        long pC = createParticipant(divId, "C").get("id").asLong();
        long pD = createParticipant(divId, "D").get("id").asLong();
        long pE = createParticipant(divId, "E").get("id").asLong();

        long b1 = createSingleBlockWorkout(divId, "E1", 1, "FOR_TIME", "TIME", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();
        long b2 = createSingleBlockWorkout(divId, "E2", 2, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();
        long b3 = createSingleBlockWorkout(divId, "E3", 3, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();

        // E1 (FOR_TIME): A=1st (200s + 10s penalty = 210s), B=2nd (250s), C=3rd (CAPPED 50 reps, penaltyReps 60 -> clamped to 0),
        //                D=3rd (CAPPED reps=null -> 0, tied with C!), E=DNS
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + pA + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":200,\"penaltySeconds\":10}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + pB + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":250}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + pC + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"CAPPED\",\"reps\":50,\"penaltyReps\":60}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + pD + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"CAPPED\"}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + pE + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"DNS\"}");

        // E2: C=1st, B=2nd, A=3rd, D=DNF(5), E=WD
        submitReps(pC, b2, 200); submitReps(pB, b2, 180); submitReps(pA, b2, 150);
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + pD + ",\"workoutBlockId\":" + b2 + ",\"outcome\":\"DNF\",\"reps\":5}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + pE + ",\"workoutBlockId\":" + b2 + ",\"outcome\":\"WD\"}");

        // E3: B=2nd, A=2nd, C=2nd (3-way tie at 2nd? Wait: give D=1st so A,B,C tie at 2nd!)
        // Totals LOW_POINT:
        // A: 1 + 3 + 2 = 6 (ranks [1, 3, 2])
        // B: 2 + 2 + 2 = 6 (ranks [2, 2, 2])
        // C: 3 + 1 + 2 = 6 (ranks [3, 1, 2])
        submitReps(pD, b3, 300);
        submitReps(pA, b3, 200); submitReps(pB, b3, 200); submitReps(pC, b3, 200);
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + pE + ",\"workoutBlockId\":" + b3 + ",\"outcome\":\"DQ\"}");

        // 1. COUNTBACK_ONLY: A ([1,3,2]) and C ([3,1,2]) each have one 1st, one 2nd, one 3rd -> TIED #1; B ([2,2,2]) has zero 1sts -> #3!
        updateEventConfig("{\"name\":\"CB Only\",\"scoringSystem\":\"LOW_POINT\",\"tiebreakStrategy\":\"COUNTBACK_ONLY\",\"autoValidateScores\":true}");
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].overallRank").value(1))
                .andExpect(jsonPath("$.standings[0].tied").value(true))
                .andExpect(jsonPath("$.standings[1].overallRank").value(1))
                .andExpect(jsonPath("$.standings[1].tied").value(true))
                .andExpect(jsonPath("$.standings[2].participantId").value(pB))
                .andExpect(jsonPath("$.standings[2].overallRank").value(3))
                .andExpect(jsonPath("$.standings[2].tied").value(false));

        // 2. LAST_WORKOUT_ONLY: A, B, C all tied 2nd on E3 -> 3-way tie at rank #1!
        updateEventConfig("{\"name\":\"LW Only\",\"scoringSystem\":\"LOW_POINT\",\"tiebreakStrategy\":\"LAST_WORKOUT_ONLY\",\"autoValidateScores\":true}");
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].overallRank").value(1))
                .andExpect(jsonPath("$.standings[0].tied").value(true))
                .andExpect(jsonPath("$.standings[1].overallRank").value(1))
                .andExpect(jsonPath("$.standings[1].tied").value(true))
                .andExpect(jsonPath("$.standings[2].overallRank").value(1))
                .andExpect(jsonPath("$.standings[2].tied").value(true))
                .andExpect(jsonPath("$.standings[3].overallRank").value(4));

        // 3. COUNTBACK_THEN_LAST_WORKOUT: A and C still tied #1 (identical countback & identical E3 rank 2), B is #3
        updateEventConfig("{\"name\":\"CB then LW\",\"scoringSystem\":\"LOW_POINT\",\"tiebreakStrategy\":\"COUNTBACK_THEN_LAST_WORKOUT\",\"autoValidateScores\":true}");
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].overallRank").value(1))
                .andExpect(jsonPath("$.standings[0].tied").value(true))
                .andExpect(jsonPath("$.standings[1].overallRank").value(1))
                .andExpect(jsonPath("$.standings[1].tied").value(true))
                .andExpect(jsonPath("$.standings[2].participantId").value(pB))
                .andExpect(jsonPath("$.standings[2].overallRank").value(3));
    }

    @Test
    void blockWithOnlyDnsOrDisqualifiedScoresMustNotAwardFakeRank1OrCorruptTiebreaks() throws Exception {
        updateEventConfig("""
                {
                  "name": "DNS Only Block Bug",
                  "scoringSystem": "HIGH_POINT",
                  "highPointTable": [100, 90, 80],
                  "tiebreakStrategy": "COUNTBACK_THEN_LAST_WORKOUT",
                  "autoValidateScores": true
                }
                """);
        long divId = createDivision("DNS Only Div", null, null);
        long p1 = createParticipant(divId, "Alice").get("id").asLong();
        long p2 = createParticipant(divId, "Bob").get("id").asLong();
        long p3 = createParticipant(divId, "Charlie").get("id").asLong();

        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long b2 = createSingleBlockWorkout(divId, "E2", 2, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long b3 = createSingleBlockWorkout(divId, "E3 Future", 3, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        // E1: Bob 1st (100), Alice 2nd (90), Charlie 3rd (80)
        submitReps(p2, b1, 200); submitReps(p1, b1, 180); submitReps(p3, b1, 150);
        // E2: Alice 1st (100), Bob 2nd (90), Charlie 3rd (80)
        // Before E3: Alice=190 [2,1], Bob=190 [1,2] -> Alice clearly leads #1 (tied=false) via E2 last-workout tiebreak!
        submitReps(p1, b2, 200); submitReps(p2, b2, 180); submitReps(p3, b2, 150);

        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].participantId").value(p1))
                .andExpect(jsonPath("$.standings[0].tied").value(false));

        // Now ONLY Charlie submits DNS on future E3 before Alice & Bob have competed in E3!
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p3 + ",\"workoutBlockId\":" + b3 + ",\"outcome\":\"DNS\"}");

        MvcResult res = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode lb = objectMapper.readTree(res.getResponse().getContentAsString());

        // 1. Alice MUST STILL beat Bob (not tied!), because nobody has posted a valid score in E3 yet!
        assertThat(lb.get("standings").get(0).get("participantId").asLong()).isEqualTo(p1);
        assertThat(lb.get("standings").get(0).get("tied").asBoolean())
                .as("A single DNS on an unrun Event 3 must not inject fake rank #1 into rankHistory and wipe out Alice's Event 2 tiebreak win")
                .isFalse();

        // 2. Charlie's DNS on E3 MUST NOT be assigned rank #1!
        JsonNode charlieE3 = lb.get("standings").get(2).get("placements").get(2);
        assertThat(charlieE3.get("rank").isNull() || charlieE3.get("rank").asInt() > 1)
                .as("A DNS score must never be awarded block rank #1 (got rank=%s)", charlieE3.get("rank"))
                .isTrue();
    }

    @Test
    void timeBlockCompletedWithNullTimeMustNotEarnHighPointFinishPoints() throws Exception {
        updateEventConfig("""
                {
                  "name": "Null Time High Point",
                  "scoringSystem": "HIGH_POINT",
                  "highPointTable": [100, 95, 90],
                  "autoValidateScores": true
                }
                """);
        long divId = createDivision("Null Time Div", null, null);
        long p1 = createParticipant(divId, "Finisher").get("id").asLong();
        long p2 = createParticipant(divId, "Blank Time").get("id").asLong();
        long p3 = createParticipant(divId, "DNS Athlete").get("id").asLong();

        long b1 = createSingleBlockWorkout(divId, "For Time WOD", 1, "FOR_TIME", "TIME", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":300}");
        MvcResult blankRes = mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p2 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\"}"))
                .andReturn();
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p3 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"DNS\"}");

        // Either submitting TIME+COMPLETED with null timeSeconds is rejected with 400,
        // OR if accepted, it MUST be treated as bottom (0 pts in HIGH_POINT) rather than earning 95 pts for "-"!
        if (blankRes.getResponse().getStatus() == 201) {
            MvcResult lbRes = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode lb = objectMapper.readTree(lbRes.getResponse().getContentAsString());
            JsonNode blankRow = null;
            for (JsonNode row : lb.get("standings")) {
                if (row.get("participantId").asLong() == p2) {
                    blankRow = row;
                }
            }
            assertThat(blankRow).isNotNull();
            assertThat(blankRow.get("totalPoints").decimalValue())
                    .as("COMPLETED score with null timeSeconds ('-') must NOT receive 2nd-place High-Point points (95 pts)")
                    .isEqualByComparingTo("0");
        } else {
            assertThat(blankRes.getResponse().getStatus()).isEqualTo(400);
        }
    }

    @Test
    void unrevealedEvent2CutMustNotLeakOrReorderPublicEvent1Leaderboard() throws Exception {
        long divId = createDivision("Unrevealed Cut Div", null, null);
        long alice = createParticipant(divId, "Alice").get("id").asLong();
        long bob = createParticipant(divId, "Bob").get("id").asLong();

        long b1 = createSingleBlockWorkout(divId, "Event 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();
        // Event 2 has scoresRevealed = false (leaderboard is NOT globally frozen!)
        JsonNode w2 = createSingleBlockWorkout(divId, "Event 2 Secret", 2, "AMRAP", "REPS", BigDecimal.ONE, false);
        long w2Id = w2.get("id").asLong();
        long b2 = w2.get("blocks").get(0).get("id").asLong();

        // Event 1: Alice 1st (1 pt), Bob 2nd (2 pts)
        submitReps(alice, b1, 200);
        submitReps(bob, b1, 150);

        // Event 2 (unrevealed): Bob wins -> Bob #1 overall, Alice #2 overall -> apply cut Top 1 eliminates Alice after Event 2
        submitReps(bob, b2, 250);
        submitReps(alice, b2, 50);
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w2Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(alice));

        // Public leaderboard only reveals Event 1 -> MUST keep Alice #1 with cut=false, NOT spoil unrevealed Event 2 cut!
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(1)))
                .andExpect(jsonPath("$.standings[0].participantId").value(alice))
                .andExpect(jsonPath("$.standings[0].cut").value(false))
                .andExpect(jsonPath("$.standings[0].cutAfterEventNumber").value(nullValue()));
    }

    @Test
    void divisionLeadersMustNotCrownArbitraryAthleteWhenZeroScoresExist() throws Exception {
        long zeroDivId = createDivision("Zero Scores Div", null, null);
        createParticipant(zeroDivId, "Aaron Zero");
        createParticipant(zeroDivId, "Zoe Zero");

        MvcResult res = mockMvc.perform(get("/api/v1/leaderboard/leaders"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode summaries = objectMapper.readTree(res.getResponse().getContentAsString());

        JsonNode zeroSummary = null;
        for (JsonNode s : summaries) {
            if (s.get("divisionId").asLong() == zeroDivId) {
                zeroSummary = s;
            }
        }
        assertThat(zeroSummary).isNotNull();
        assertThat(zeroSummary.get("leaderParticipantId").isNull())
                .as("Division with zero recorded scores must not arbitrarily crown the alphabetically first athlete as division leader")
                .isTrue();
    }

    @Test
    void divisionLeadersMustNotCrownDisqualifiedParticipantAsLeader() throws Exception {
        long dqDivId = createDivision("Only DQ Div", null, null);
        long dqAthlete = createParticipant(dqDivId, "Disqualified Only").get("id").asLong();
        long dqBlock = createSingleBlockWorkout(dqDivId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();
        submitReps(dqAthlete, dqBlock, 200);
        mockMvc.perform(patch("/api/v1/participants/{id}", dqAthlete)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DISQUALIFIED\"}"))
                .andExpect(status().isOk());

        MvcResult res = mockMvc.perform(get("/api/v1/leaderboard/leaders"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode summaries = objectMapper.readTree(res.getResponse().getContentAsString());

        JsonNode dqSummary = null;
        for (JsonNode s : summaries) {
            if (s.get("divisionId").asLong() == dqDivId) {
                dqSummary = s;
            }
        }
        assertThat(dqSummary).isNotNull();
        assertThat(dqSummary.get("leaderParticipantId").isNull())
                .as("Division whose only scored participant is DISQUALIFIED must not crown them as division leader")
                .isTrue();
    }

    // =========================================================================
    // GROUP 2: IN-PLACE WORKOUT/BLOCK MUTATIONS & LIFECYCLE GUARDS
    // =========================================================================

    @Test
    void workoutUpdateAddingBlockRemovingTrailingUnscoredAndBlockingScoredRemoval() throws Exception {
        long divId = createDivision("Block Mutation OK Div", null, null);
        long p1 = createParticipant(divId, "Mutate Athlete").get("id").asLong();

        JsonNode w = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Expandable WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"}
                  ]
                }
                """.formatted(divId));
        long wId = w.get("id").asLong();
        long b1Id = w.get("blocks").get(0).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + b1Id + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":300}");

        // 1. Adding a second block to an already-scored workout succeeds and keeps b1Id & its scores intact
        mockMvc.perform(put("/api/v1/workouts/{id}", wId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Expandable WOD",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"},
                                    {"blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"WEIGHT"}
                                  ]
                                }
                                """.formatted(divId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blocks", hasSize(2)))
                .andExpect(jsonPath("$.blocks[0].id").value(b1Id));

        // 2. Removing trailing unscored block 1B succeeds
        mockMvc.perform(put("/api/v1/workouts/{id}", wId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Expandable WOD",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"}
                                  ]
                                }
                                """.formatted(divId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blocks", hasSize(1)));

        // 3. Removing block 1A (which HAS scores) returns 409 Conflict
        mockMvc.perform(put("/api/v1/workouts/{id}", wId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Expandable WOD",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": []
                                }
                                """.formatted(divId)))
                .andExpect(status().isConflict());

        // 4. Marking scored block 1A as scored=false returns 409 Conflict
        mockMvc.perform(put("/api/v1/workouts/{id}", wId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Expandable WOD",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"blockType":"FOR_TIME","timeCapSeconds":600,"scored":false,"scoreLabel":"1A"}
                                  ]
                                }
                                """.formatted(divId)))
                .andExpect(status().isConflict());

        // 5. Updating eventNumber to conflict with another workout in same division returns 409 Conflict
        long w2Id = createSingleBlockWorkout(divId, "Event 2", 2, "AMRAP", "REPS", BigDecimal.ONE, true).get("id").asLong();
        mockMvc.perform(put("/api/v1/workouts/{id}", w2Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Event 2 Clash",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED"
                                }
                                """.formatted(divId)))
                .andExpect(status().isConflict());
    }

    @Test
    void changingScoreTypeOnBlockWithExistingScoresIsRejected() throws Exception {
        long divId = createDivision("ScoreType Mutate Div", null, null);
        long p1 = createParticipant(divId, "Runner").get("id").asLong();
        JsonNode w = createSingleBlockWorkout(divId, "Time WOD", 1, "FOR_TIME", "TIME", BigDecimal.ONE, true);
        long wId = w.get("id").asLong();
        long bId = w.get("blocks").get(0).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + bId + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":320}");

        // Changing scoreType from TIME to WEIGHT when TIME scores already exist would silently turn "05:20" into "0 kg"!
        mockMvc.perform(put("/api/v1/workouts/{id}", wId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Time WOD",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"blockType":"FOR_WEIGHT","timeCapSeconds":600,"scored":true,"scoreLabel":"1","scoreType":"WEIGHT"}
                                  ]
                                }
                                """.formatted(divId)))
                .andExpect(status().isConflict());
    }

    @Test
    void reorderingScoredBlocksMustNotCorruptBlockToScoreAssignments() throws Exception {
        long divId = createDivision("Reorder Blocks Div", null, null);
        long p1 = createParticipant(divId, "Multi Athlete").get("id").asLong();

        JsonNode w = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Two Part Event",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"orderIndex":0,"name":"Sprint","blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"},
                    {"orderIndex":1,"name":"Heavy Clean","blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"WEIGHT"}
                  ]
                }
                """.formatted(divId));
        long wId = w.get("id").asLong();
        long timeBlockId = w.get("blocks").get(0).get("id").asLong();
        long weightBlockId = w.get("blocks").get(1).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + timeBlockId + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":310}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + weightBlockId + ",\"outcome\":\"COMPLETED\",\"numericValue\":140}");

        // Admin reorders the two blocks in PUT: sends 1B (WEIGHT) first and 1A (TIME) second!
        MvcResult putRes = mockMvc.perform(put("/api/v1/workouts/{id}", wId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Two Part Event",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"orderIndex":0,"name":"Heavy Clean","blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"WEIGHT"},
                                    {"orderIndex":1,"name":"Sprint","blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"}
                                  ]
                                }
                                """.formatted(divId)))
                .andReturn();

        // Either rejected (409) OR if accepted, existing scores MUST preserve their true formatted values ("140 kg" and "05:10"), NOT turn into "0 kg" and "-"!
        if (putRes.getResponse().getStatus() == 200) {
            MvcResult lbRes = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode placements = objectMapper.readTree(lbRes.getResponse().getContentAsString())
                    .get("standings").get(0).get("placements");
            List<String> formatted = List.of(
                    placements.get(0).get("formattedScore").asText(),
                    placements.get(1).get("formattedScore").asText()
            );
            assertThat(formatted)
                    .as("Reordering blocks must preserve recorded scores (140 kg & 05:10), not corrupt them via positional overwrite")
                    .containsExactly("140 kg", "05:10");
        } else {
            assertThat(putRes.getResponse().getStatus()).isEqualTo(409);
        }
    }

    @Test
    void removingLeadingUnscoredBlockMustNotCorruptFollowingScoredBlocks() throws Exception {
        long divId = createDivision("Remove Rest Div", null, null);
        long p1 = createParticipant(divId, "Rest Athlete").get("id").asLong();

        // [REST (unscored), 1A (TIME, has score), 1B (WEIGHT, no score yet)]
        JsonNode w = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Warmup + Scored",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"orderIndex":0,"name":"Prep Rest","blockType":"REST","timeCapSeconds":60,"scored":false},
                    {"orderIndex":1,"name":"Part A","blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"},
                    {"orderIndex":2,"name":"Part B","blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"WEIGHT"}
                  ]
                }
                """.formatted(divId));
        long wId = w.get("id").asLong();
        long block1AId = w.get("blocks").get(1).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + block1AId + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":255}");

        // Admin removes the leading unscored REST block and submits [1A, 1B]
        MvcResult putRes = mockMvc.perform(put("/api/v1/workouts/{id}", wId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Warmup + Scored",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"orderIndex":0,"name":"Part A","blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"},
                                    {"orderIndex":1,"name":"Part B","blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"WEIGHT"}
                                  ]
                                }
                                """.formatted(divId)))
                .andReturn();

        if (putRes.getResponse().getStatus() == 200) {
            MvcResult lbRes = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode placements = objectMapper.readTree(lbRes.getResponse().getContentAsString())
                    .get("standings").get(0).get("placements");
            assertThat(placements.get(0).get("scoreLabel").asText()).isEqualTo("1A");
            assertThat(placements.get(0).get("formattedScore").asText())
                    .as("Removing a leading unscored REST block must keep 1A's 04:15 score attached to 1A, not rebind it to 1B as '0 kg'!")
                    .isEqualTo("04:15");
            assertThat(placements.get(1).get("scoreLabel").asText()).isEqualTo("1B");
            assertThat(placements.get(1).get("formattedScore").asText()).isEqualTo("-");
        } else {
            assertThat(putRes.getResponse().getStatus()).isEqualTo(409);
        }
    }

    @Test
    void removingMiddleUnscoredRestBlockBetweenTwoScoredBlocksSucceedsAndPreservesScores() throws Exception {
        long divId = createDivision("Remove Middle Rest Div", null, null);
        long p1 = createParticipant(divId, "Middle Rest Athlete").get("id").asLong();

        // [1A (TIME, has score), REST (unscored, no score), 1B (WEIGHT, has score)]
        JsonNode w = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "DT + Rest + Clean",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"orderIndex":0,"name":"DT","blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"},
                    {"orderIndex":1,"name":"Rest","blockType":"REST","timeCapSeconds":180,"scored":false},
                    {"orderIndex":2,"name":"Max Clean","blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"WEIGHT"}
                  ]
                }
                """.formatted(divId));
        long wId = w.get("id").asLong();
        long block1AId = w.get("blocks").get(0).get("id").asLong();
        long block1BId = w.get("blocks").get(2).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + block1AId + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":300}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + block1BId + ",\"outcome\":\"COMPLETED\",\"numericValue\":135}");

        // Removing ONLY the unscored middle REST block while preserving both 1A and 1B should succeed (200 OK)
        // and preserve both recorded scores ("05:00" and "135 kg") instead of rejecting because trailing index 2 is 1B!
        mockMvc.perform(put("/api/v1/workouts/{id}", wId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "DT + Clean",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"orderIndex":0,"name":"DT","blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"},
                                    {"orderIndex":1,"name":"Max Clean","blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"WEIGHT"}
                                  ]
                                }
                                """.formatted(divId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.blocks", hasSize(2)));

        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].placements[0].formattedScore").value("05:00"))
                .andExpect(jsonPath("$.standings[0].placements[1].formattedScore").value("135 kg"));
    }

    @Test
    void changingEventNumberOfWorkoutWithExistingCutsMustNotEraseCutAthletesOwnScore() throws Exception {
        long divId = createDivision("Renumber Cut Div", null, null);
        long p1 = createParticipant(divId, "Advancer").get("id").asLong();
        long p2 = createParticipant(divId, "Cut On E1").get("id").asLong();

        JsonNode w1 = createSingleBlockWorkout(divId, "Qualifier", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w1Id = w1.get("id").asLong();
        long b1 = w1.get("blocks").get(0).get("id").asLong();

        submitReps(p1, b1, 200);
        submitReps(p2, b1, 150);

        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(p2));

        // Admin renumbers Qualifier from eventNumber=1 to eventNumber=5 after cuts were already applied!
        MvcResult putRes = mockMvc.perform(put("/api/v1/workouts/{id}", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Qualifier",
                                  "eventNumber": 5,
                                  "divisionId": %d,
                                  "status": "PUBLISHED"
                                }
                                """.formatted(divId)))
                .andReturn();

        // Either rejected (409) when cuts/scores exist, OR if allowed, cutAfterEventNumber must be updated so p2's own Qualifier score is NOT erased into "CUT"!
        if (putRes.getResponse().getStatus() == 200) {
            mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.standings[1].participantId").value(p2))
                    .andExpect(jsonPath("$.standings[1].placements[0].formattedScore").value("150 reps"));
        } else {
            assertThat(putRes.getResponse().getStatus()).isEqualTo(409);
        }
    }

    @Test
    void scoredRestBlockWithNullScoreTypeIsRejectedOrHasValidScoreType() throws Exception {
        long divId = createDivision("Scored Rest Div", null, null);
        MvcResult res = mockMvc.perform(post("/api/v1/workouts")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Invalid Scored Rest",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"blockType":"REST","timeCapSeconds":120,"scored":true}
                                  ]
                                }
                                """.formatted(divId)))
                .andReturn();

        if (res.getResponse().getStatus() == 201) {
            JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
            assertThat(body.get("blocks").get(0).get("scoreType").isNull())
                    .as("A block with scored=true must never be persisted with scoreType=null")
                    .isFalse();
        } else {
            assertThat(res.getResponse().getStatus()).isEqualTo(400);
        }
    }

    @Test
    void submitScoreRejectsWaitlistedAndPendingParticipants() throws Exception {
        long divId = createDivision("Capacity Score Div", null, 1);
        long approvedId = createParticipant(divId, "Approved Athlete").get("id").asLong();
        JsonNode waitlisted = createParticipant(divId, "Waitlisted Athlete");
        long waitlistedId = waitlisted.get("id").asLong();
        assertThat(waitlisted.get("status").asText()).isEqualTo("WAITLISTED");

        long pendingDivId = createDivision("Pending Score Div", null, null);
        long pendingId = createParticipant(pendingDivId, "Pending Athlete").get("id").asLong();
        mockMvc.perform(patch("/api/v1/participants/{id}", pendingId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"PENDING\"}"))
                .andExpect(status().isOk());

        long activeBlockId = createSingleBlockWorkout(divId, "Active WOD", 1, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();
        long pendingBlockId = createSingleBlockWorkout(pendingDivId, "Pending WOD", 1, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();

        // Sanity: approved participant succeeds
        submitReps(approvedId, activeBlockId, 150);

        // WAITLISTED participant cannot compete -> must be rejected (4xx)
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + waitlistedId + ",\"workoutBlockId\":" + activeBlockId + ",\"reps\":100}"))
                .andExpect(status().is4xxClientError());

        // PENDING participant is not approved -> must be rejected (4xx)
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + pendingId + ",\"workoutBlockId\":" + pendingBlockId + ",\"reps\":100}"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void submitScoreRejectsArchivedWorkout() throws Exception {
        long divId = createDivision("Archived Score Div", null, null);
        long approvedId = createParticipant(divId, "Approved Athlete").get("id").asLong();

        JsonNode archivedWod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Archived WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "ARCHIVED",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId));
        long archivedBlockId = archivedWod.get("blocks").get(0).get("id").asLong();

        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + approvedId + ",\"workoutBlockId\":" + archivedBlockId + ",\"reps\":100}"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void applyCutOnArchivedWorkoutIsRejected() throws Exception {
        long divId = createDivision("Archived Cut Div", null, null);
        createParticipant(divId, "P1");
        createParticipant(divId, "P2");

        JsonNode archivedWod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Archived Event",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "ARCHIVED",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId));
        long archivedWodId = archivedWod.get("id").asLong();

        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", archivedWodId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":1}"))
                .andExpect(status().is4xxClientError());
    }

    // =========================================================================
    // GROUP 3: HIGH-CONTENTION CROSS-OPERATION CONCURRENCY (12–16 THREADS)
    // =========================================================================

    @Test
    void highContentionMixedOperationsOnSameScoreZero500sAndLinearAuditChain() throws Exception {
        updateEventConfig("""
                {
                  "name": "Mixed Concurrency Event",
                  "scoringSystem": "LOW_POINT",
                  "autoValidateScores": false,
                  "requireAthleteConfirmation": false
                }
                """);
        long divId = createDivision("High Contention Div", null, null);
        JsonNode p1 = createParticipant(divId, "Contested Athlete");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long blockId = createSingleBlockWorkout(divId, "Contested WOD", 1, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();

        JsonNode initial = postJson("/api/v1/scores", JUDGE_KEY,
                "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + blockId + ",\"outcome\":\"COMPLETED\",\"reps\":100,\"notes\":\"seed\"}");
        long scoreId = initial.get("id").asLong();

        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicReference<Long> openedAppealId = new AtomicReference<>(null);
        List<Future<String>> futures = new ArrayList<>();

        for (int t = 0; t < threads; t++) {
            final int idx = t;
            futures.add(pool.submit(() -> {
                barrier.await(15, TimeUnit.SECONDS);
                return switch (idx % 6) {
                    case 0 -> {
                        int status = mockMvc.perform(post("/api/v1/scores")
                                        .header("X-API-Key", JUDGE_KEY)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + blockId
                                                + ",\"outcome\":\"COMPLETED\",\"reps\":" + (200 + idx) + ",\"notes\":\"j-" + idx + "\"}"))
                                .andReturn().getResponse().getStatus();
                        yield "submit-judge:" + status;
                    }
                    case 1 -> {
                        int status = mockMvc.perform(post("/api/v1/scores/{id}/confirm", scoreId)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"confirmationPin\":\"" + pin + "\"}"))
                                .andReturn().getResponse().getStatus();
                        yield "confirm:" + status;
                    }
                    case 2 -> {
                        int status = mockMvc.perform(post("/api/v1/scores/{id}/validate", scoreId)
                                        .header("X-API-Key", HEAD_JUDGE_KEY))
                                .andReturn().getResponse().getStatus();
                        yield "validate:" + status;
                    }
                    case 3 -> {
                        MvcResult res = mockMvc.perform(post("/api/v1/appeals")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"scoreId\":" + scoreId + ",\"reason\":\"Race protest " + idx + "\",\"participantPin\":\"" + pin + "\"}"))
                                .andReturn();
                        int status = res.getResponse().getStatus();
                        if (status == 201) {
                            long aid = objectMapper.readTree(res.getResponse().getContentAsString()).get("id").asLong();
                            openedAppealId.compareAndSet(null, aid);
                        }
                        yield "appeal-create:" + status;
                    }
                    case 4 -> {
                        // Brief spin up to 150ms for an appeal ID if one gets created, then try to review it
                        Long aid = openedAppealId.get();
                        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(150);
                        while (aid == null && System.nanoTime() < deadline) {
                            Thread.yield();
                            aid = openedAppealId.get();
                        }
                        if (aid == null) {
                            yield "appeal-review:skipped";
                        }
                        int status = mockMvc.perform(post("/api/v1/appeals/{id}/review", aid)
                                        .header("X-API-Key", HEAD_JUDGE_KEY)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"decision\":\"APPROVED\",\"resolutionNotes\":\"Resolved\",\"scoreAdjustment\":{\"reps\":333}}"))
                                .andReturn().getResponse().getStatus();
                        yield "appeal-review:" + status;
                    }
                    default -> {
                        int status = mockMvc.perform(post("/api/v1/scores/{id}/lock", scoreId)
                                        .header("X-API-Key", HEAD_JUDGE_KEY))
                                .andReturn().getResponse().getStatus();
                        yield "lock:" + status;
                    }
                };
            }));
        }

        List<String> results = new ArrayList<>();
        for (Future<String> f : futures) {
            results.add(f.get(45, TimeUnit.SECONDS));
        }
        pool.shutdownNow();

        // ZERO 5xx errors (no deadlocks, lock timeouts, or unhandled optimistic lock exceptions!)
        assertThat(results)
                .as("16-thread mixed concurrency must never produce HTTP 5xx errors (got: %s)", results)
                .noneMatch(r -> r.endsWith(":500") || r.endsWith(":503"));

        // Verify linear audit chain integrity
        List<Map<String, Object>> audits = jdbcTemplate.queryForList(
                "SELECT id, action, actor_role, previous_snapshot_json, new_snapshot_json FROM score_audit_log WHERE score_id = ? ORDER BY id ASC",
                scoreId);
        assertThat(audits).isNotEmpty();
        assertThat(audits.get(0).get("ACTION")).isEqualTo("CREATED");

        boolean seenLocked = false;
        for (int i = 1; i < audits.size(); i++) {
            JsonNode prevNew = objectMapper.readTree((String) audits.get(i - 1).get("NEW_SNAPSHOT_JSON"));
            JsonNode currPrev = objectMapper.readTree((String) audits.get(i).get("PREVIOUS_SNAPSHOT_JSON"));
            assertThat(currPrev.get("reps").asInt())
                    .as("Audit chain forked at entry #%d (%s)", i, audits.get(i).get("ACTION"))
                    .isEqualTo(prevNew.get("reps").asInt());
            assertThat(currPrev.get("status").asText())
                    .as("Audit status chain forked at entry #%d", i)
                    .isEqualTo(prevNew.get("status").asText());
            assertThat(currPrev.get("athleteConfirmed").asBoolean())
                    .as("Audit athleteConfirmed chain forked at entry #%d", i)
                    .isEqualTo(prevNew.get("athleteConfirmed").asBoolean());

            String action = (String) audits.get(i).get("ACTION");
            if (seenLocked) {
                assertThat(action)
                        .as("Non-ADMIN action '%s' must not mutate score after LOCKED", action)
                        .isIn("LOCKED", "UPDATED");
            }
            if ("LOCKED".equals(action)) {
                seenLocked = true;
            }
        }

        // Active appeal count must be 0 or 1, matching score.status == UNDER_APPEAL
        Integer openAppeals = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM appeal WHERE score_id = ? AND status IN ('OPEN','UNDER_REVIEW')",
                Integer.class, scoreId);
        String finalScoreStatus = jdbcTemplate.queryForObject(
                "SELECT status FROM score WHERE id = ?", String.class, scoreId);
        assertThat(openAppeals).isBetween(0, 1);
        if (openAppeals == 1) {
            assertThat(finalScoreStatus).isEqualTo("UNDER_APPEAL");
        } else {
            assertThat(finalScoreStatus).isNotEqualTo("UNDER_APPEAL");
        }
    }

    @Test
    void concurrentSubmitScoreAndCreateAppealOnSameScoreMustNotDeadlockOr500() throws Exception {
        long divId = createDivision("ABBA Lock Div", null, null);
        JsonNode p1 = createParticipant(divId, "Deadlock Probe");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long blockId = createSingleBlockWorkout(divId, "Probe WOD", 1, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();
        long scoreId = postJson("/api/v1/scores", JUDGE_KEY,
                "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + blockId + ",\"outcome\":\"COMPLETED\",\"reps\":100}")
                .get("id").asLong();

        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<String> failures5xx = new ArrayList<>();

        for (int round = 0; round < 5; round++) {
            final int r = round;
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Future<String>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int idx = t;
                futures.add(pool.submit(() -> {
                    barrier.await(15, TimeUnit.SECONDS);
                    if (idx % 2 == 0) {
                        // Locks Participant(P) -> Score(S)
                        int st = mockMvc.perform(post("/api/v1/scores")
                                        .header("X-API-Key", JUDGE_KEY)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + blockId
                                                + ",\"outcome\":\"COMPLETED\",\"reps\":" + (100 + r * 20 + idx) + "}"))
                                .andReturn().getResponse().getStatus();
                        return "submit:" + st;
                    } else {
                        // Locks Score(S) -> INSERT INTO appeal (FK participant_id -> Participant(P))
                        int st = mockMvc.perform(post("/api/v1/appeals")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"scoreId\":" + scoreId + ",\"reason\":\"ABBA " + r + "-" + idx
                                                + "\",\"participantPin\":\"" + pin + "\"}"))
                                .andReturn().getResponse().getStatus();
                        return "appeal:" + st;
                    }
                }));
            }
            for (Future<String> f : futures) {
                String res = f.get(45, TimeUnit.SECONDS);
                if (res.endsWith(":500") || res.endsWith(":503")) {
                    failures5xx.add("round=" + r + " " + res);
                }
            }
            // Resolve any open appeal between rounds so the next round hits the exact same race window again
            List<Long> openIds = jdbcTemplate.queryForList(
                    "SELECT id FROM appeal WHERE score_id = ? AND status IN ('OPEN','UNDER_REVIEW')", Long.class, scoreId);
            assertThat(openIds).hasSizeLessThanOrEqualTo(1);
            for (Long aid : openIds) {
                mockMvc.perform(post("/api/v1/appeals/{id}/review", aid)
                                .header("X-API-Key", HEAD_JUDGE_KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"decision\":\"REJECTED\",\"resolutionNotes\":\"Reset for next round\"}"))
                        .andExpect(status().isOk());
            }
        }
        pool.shutdownNow();

        assertThat(failures5xx)
                .as("Concurrent submitOrUpdate (Participant->Score) + AppealService.create (Score->INSERT appeal FK Participant) must never deadlock or return 500")
                .isEmpty();
    }

    @Test
    void concurrentWorkoutCloneWithSameEventNumberReturnsClean409Never500() throws Exception {
        long srcDiv = createDivision("Clone Race Src", null, null);
        long dstDiv = createDivision("Clone Race Dst", null, null);
        long srcWodId = createSingleBlockWorkout(srcDiv, "Source WOD", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("id").asLong();

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<Integer>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                return mockMvc.perform(post("/api/v1/workouts/{id}/clone", srcWodId)
                                .header("X-API-Key", ADMIN_KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"targetDivisionId\":" + dstDiv + ",\"newEventNumber\":2}"))
                        .andReturn().getResponse().getStatus();
            }));
        }

        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : futures) {
            statuses.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdownNow();

        assertThat(statuses.stream().filter(s -> s == 201).count()).isEqualTo(1L);
        assertThat(statuses.stream().filter(s -> s == 409).count()).isEqualTo(threads - 1L);
    }

    // =========================================================================
    // GROUP 4: CROSS-MODULE LIFECYCLE & DELETION CASCADES
    // =========================================================================

    @Test
    void fullCrossModuleLifecycleHeatFinalizeScorePinAppealRecutFreezeCsvExport() throws Exception {
        updateEventConfig("""
                {
                  "name": "Cross-Module Championship",
                  "scoringSystem": "LOW_POINT",
                  "tiebreakStrategy": "COUNTBACK_THEN_LAST_WORKOUT",
                  "autoValidateScores": true,
                  "requireAthleteConfirmation": true
                }
                """);

        long divId = createDivision("Cross-Module Men", null, null);
        long arenaId = postJson("/api/v1/arenas", ADMIN_KEY, "{\"name\":\"Center Court\",\"laneCount\":4}").get("id").asLong();
        postJson("/api/v1/judges", HEAD_JUDGE_KEY, "{\"name\":\"Ref\",\"surname\":\"One\",\"code\":\"REF-01\",\"headJudge\":false}");

        JsonNode p1 = createParticipant(divId, "Mario");
        JsonNode p2 = createParticipant(divId, "Luigi");
        JsonNode p3 = createParticipant(divId, "Toad");
        long p1Id = p1.get("id").asLong(), p2Id = p2.get("id").asLong(), p3Id = p3.get("id").asLong();
        String p1Pin = p1.get("confirmationPin").asText();
        String p2Pin = p2.get("confirmationPin").asText();
        String p3Pin = p3.get("confirmationPin").asText();

        JsonNode w1 = createSingleBlockWorkout(divId, "Event 1 Sprint", 1, "FOR_TIME", "TIME", BigDecimal.ONE, true);
        long w1Id = w1.get("id").asLong();
        long b1Id = w1.get("blocks").get(0).get("id").asLong();

        JsonNode w2 = createSingleBlockWorkout(divId, "Event 2 Final", 2, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w2Id = w2.get("id").asLong();
        long b2Id = w2.get("blocks").get(0).get("id").asLong();

        // 1. Generate heat -> start timer -> live judge -> finish -> stop timer
        MvcResult heatRes = mockMvc.perform(post("/api/v1/heats/generate")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "firstHeatStartTime": "2026-12-10T10:00:00",
                                  "seedingStrategy": "ALPHABETICAL"
                                }
                                """.formatted(w1Id, arenaId)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode heat = objectMapper.readTree(heatRes.getResponse().getContentAsString()).get(0);
        long heatId = heat.get("id").asLong();

        Map<Long, Long> laneIdByParticipant = new HashMap<>();
        Map<Long, Integer> laneNumByParticipant = new HashMap<>();
        for (JsonNode lane : heat.get("lanes")) {
            if (!lane.get("participantId").isNull()) {
                long pid = lane.get("participantId").asLong();
                laneIdByParticipant.put(pid, lane.get("id").asLong());
                laneNumByParticipant.put(pid, lane.get("laneNumber").asInt());
            }
        }

        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/heats/{heatId}/lanes/{lane}/live-update", heatId, laneNumByParticipant.get(p1Id))
                        .header("X-API-Key", JUDGE_KEY)
                        .header("X-Judge-Code", "REF-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repDelta\":50,\"liveStatus\":\"FINISHED\",\"finishTimeSeconds\":300}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/heats/{id}/timer/complete", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());

        // 2. Finalize live lanes into official scores (autoValidate=true + requireAthleteConfirmation=true -> SUBMITTED until PIN confirmed!)
        long s1Id = postJson("/api/v1/scores", JUDGE_KEY,
                "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1Id + ",\"heatLaneId\":" + laneIdByParticipant.get(p1Id) + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":300}")
                .get("id").asLong();
        long s2Id = postJson("/api/v1/scores", JUDGE_KEY,
                "{\"participantId\":" + p2Id + ",\"workoutBlockId\":" + b1Id + ",\"heatLaneId\":" + laneIdByParticipant.get(p2Id) + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":320}")
                .get("id").asLong();
        long s3Id = postJson("/api/v1/scores", JUDGE_KEY,
                "{\"participantId\":" + p3Id + ",\"workoutBlockId\":" + b1Id + ",\"heatLaneId\":" + laneIdByParticipant.get(p3Id) + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":350}")
                .get("id").asLong();

        // 3. Athlete PIN confirmation promotes all three SUBMITTED -> VALIDATED
        mockMvc.perform(post("/api/v1/scores/{id}/confirm", s1Id).contentType(MediaType.APPLICATION_JSON).content("{\"confirmationPin\":\"" + p1Pin + "\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VALIDATED"));
        mockMvc.perform(post("/api/v1/scores/{id}/confirm", s2Id).contentType(MediaType.APPLICATION_JSON).content("{\"confirmationPin\":\"" + p2Pin + "\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VALIDATED"));
        mockMvc.perform(post("/api/v1/scores/{id}/confirm", s3Id).contentType(MediaType.APPLICATION_JSON).content("{\"confirmationPin\":\"" + p3Pin + "\"}")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("VALIDATED"));

        // 4. Cut Top 2 -> Toad (#3) is cut after Event 1
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(p3Id));

        // 5. Toad appeals Event 1 score -> Head Judge approves adjustment (280s, new #1!)
        long appealId = postJson("/api/v1/appeals", null,
                "{\"scoreId\":" + s3Id + ",\"reason\":\"Timer glitch\",\"participantPin\":\"" + p3Pin + "\"}")
                .get("id").asLong();
        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\",\"resolutionNotes\":\"Video confirmed 280s\",\"scoreAdjustment\":{\"timeSeconds\":280}}"))
                .andExpect(status().isOk());

        // 6. Re-apply cut on Event 1 -> Toad is un-cut and advances, Luigi (#3 now) is cut!
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.advancingParticipantIds", containsInAnyOrder((int) p3Id, (int) p1Id)))
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(p2Id));

        // 7. Event 2 scores for finalists (Toad & Mario) while leaderboard frozen after Event 1
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\":true,\"frozenAfterEventNumber\":1}"))
                .andExpect(status().isOk());

        postJson("/api/v1/scores", HEAD_JUDGE_KEY, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b2Id + ",\"outcome\":\"COMPLETED\",\"reps\":220}");
        postJson("/api/v1/scores", HEAD_JUDGE_KEY, "{\"participantId\":" + p3Id + ",\"workoutBlockId\":" + b2Id + ",\"outcome\":\"COMPLETED\",\"reps\":180}");

        // While frozen at Event 1: public leaderboard & CSV hide Event 2; Toad leads Event 1!
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(1)))
                .andExpect(jsonPath("$.standings[0].participantId").value(p3Id));
        String frozenScoresCsv = mockMvc.perform(get("/api/v1/scores/export-csv").param("workoutId", String.valueOf(w2Id)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(frozenScoresCsv).doesNotContain("Mario").doesNotContain("Toad");

        // 8. Unfreeze -> Mario (2+1=3, won E2) jumps to #1 over Toad (1+2=3), Luigi stays CUT at #3; CSV exports show final standings
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\":false}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(2)))
                .andExpect(jsonPath("$.standings[0].participantId").value(p1Id))
                .andExpect(jsonPath("$.standings[1].participantId").value(p3Id))
                .andExpect(jsonPath("$.standings[2].participantId").value(p2Id))
                .andExpect(jsonPath("$.standings[2].cut").value(true));

        String lbCsv = mockMvc.perform(get("/api/v1/leaderboard/division/{id}/export-csv", divId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(lbCsv).contains("Mario").contains("Toad").contains("CUT");
        String w2Csv = mockMvc.perform(get("/api/v1/scores/export-csv").param("workoutId", String.valueOf(w2Id)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(w2Csv).contains("Mario").contains("220 reps").contains("Toad").contains("180 reps");
    }

    @Test
    void movingScoredParticipantToAnotherDivisionIsRejected() throws Exception {
        long divA = createDivision("Score Move Div A", null, null);
        long divB = createDivision("Score Move Div B", null, null);

        long pA = createParticipant(divA, "Scored Mover").get("id").asLong();
        long bA = createSingleBlockWorkout(divA, "Div A WOD", 1, "AMRAP", "REPS", BigDecimal.ONE, true)
                .get("blocks").get(0).get("id").asLong();
        submitReps(pA, bA, 150);

        // Moving a participant who already has recorded scores in Div A into Div B leaves cross-division orphaned scores!
        mockMvc.perform(patch("/api/v1/participants/{id}", pA)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"divisionId\":" + divB + "}"))
                .andExpect(status().isConflict());
    }

    @Test
    void deletingReferencedEntitiesReturnsClean409AndCascadesWorkWithout500() throws Exception {
        long divScored = createDivision("Del Scored Div", null, null);
        long divWorkoutOnly = createDivision("Del WOD Div", null, null);
        long divBroadcastOnly = createDivision("Del Broadcast Div", null, null);
        long arenaId = postJson("/api/v1/arenas", ADMIN_KEY, "{\"name\":\"Del Arena\",\"laneCount\":2}").get("id").asLong();

        // Create Athlete + Participant via registration (creates ParticipantMember)
        JsonNode regP1 = postJson("/api/v1/participants", ADMIN_KEY, """
                {
                  "divisionId": %d,
                  "displayName": "Scored Ref",
                  "waiverAccepted": true,
                  "members": [{"newAthlete":{"name":"Scored","surname":"Ref","gender":"MALE"}}]
                }
                """.formatted(divScored));
        long p1Id = regP1.get("id").asLong();
        long athlete1Id = regP1.get("members").get(0).get("athleteId").asLong();
        String p1Pin = regP1.get("confirmationPin").asText();

        JsonNode regP2 = postJson("/api/v1/participants", ADMIN_KEY, """
                {
                  "divisionId": %d,
                  "displayName": "Heat Ref",
                  "waiverAccepted": true,
                  "members": [{"newAthlete":{"name":"Heat","surname":"Ref","gender":"MALE"}}]
                }
                """.formatted(divScored));
        long p2Id = regP2.get("id").asLong();
        long athlete2Id = regP2.get("members").get(0).get("athleteId").asLong();

        JsonNode regP3 = postJson("/api/v1/participants", ADMIN_KEY, """
                {
                  "divisionId": %d,
                  "displayName": "Clean Delete Me",
                  "waiverAccepted": true,
                  "members": [{"newAthlete":{"name":"Free","surname":"Athlete","gender":"FEMALE"}}]
                }
                """.formatted(divScored));
        long p3Id = regP3.get("id").asLong();
        long athlete3Id = regP3.get("members").get(0).get("athleteId").asLong();

        // Custom movement used in a workout block + an unreferenced movement
        long usedMovId = postJson("/api/v1/movements", ADMIN_KEY, "{\"name\":\"Custom Round2 Movement\",\"category\":\"WEIGHTLIFTING\"}").get("id").asLong();
        long unusedMovId = postJson("/api/v1/movements", ADMIN_KEY, "{\"name\":\"Unused Round2 Movement\",\"category\":\"OTHER\"}").get("id").asLong();

        JsonNode wod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "FK Workout",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {
                      "blockType": "AMRAP",
                      "timeCapSeconds": 300,
                      "scored": true,
                      "scoreType": "REPS",
                      "movements": [{"movementId": %d, "reps": 10}]
                    }
                  ]
                }
                """.formatted(divScored, usedMovId));
        long wodId = wod.get("id").asLong();
        long blockId = wod.get("blocks").get(0).get("id").asLong();

        // Heat referencing p1 & p2
        JsonNode heat = postJson("/api/v1/heats", ADMIN_KEY,
                "{\"workoutId\":" + wodId + ",\"arenaId\":" + arenaId + ",\"heatNumber\":1}");
        long heatId = heat.get("id").asLong();
        long lane1Id = heat.get("lanes").get(0).get("id").asLong();
        mockMvc.perform(put("/api/v1/heats/{id}/lanes/1", heatId).header("X-API-Key", HEAD_JUDGE_KEY)
                .contentType(MediaType.APPLICATION_JSON).content("{\"participantId\":" + p1Id + "}")).andExpect(status().isOk());
        mockMvc.perform(put("/api/v1/heats/{id}/lanes/2", heatId).header("X-API-Key", HEAD_JUDGE_KEY)
                .contentType(MediaType.APPLICATION_JSON).content("{\"participantId\":" + p2Id + "}")).andExpect(status().isOk());

        // Score & Appeal on p1 (referencing heatLane1)
        long scoreId = postJson("/api/v1/scores", JUDGE_KEY,
                "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + blockId + ",\"heatLaneId\":" + lane1Id + ",\"reps\":100}")
                .get("id").asLong();
        postJson("/api/v1/appeals", null,
                "{\"scoreId\":" + scoreId + ",\"reason\":\"FK appeal\",\"participantPin\":\"" + p1Pin + "\"}");

        // Workout-only division
        createSingleBlockWorkout(divWorkoutOnly, "Only WOD", 1, "AMRAP", "REPS", BigDecimal.ONE, true);

        // Broadcast + Announcement referencing divBroadcastOnly (ON DELETE SET NULL!)
        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"activeScene\":\"TOP_10_LEADERBOARD\",\"activeDivisionId\":" + divBroadcastOnly + "}"))
                .andExpect(status().isOk());
        postJson("/api/v1/announcements", HEAD_JUDGE_KEY,
                "{\"title\":\"Div Notice\",\"message\":\"Hi\",\"targetDivisionId\":" + divBroadcastOnly + "}");

        // --- VERIFY CLEAN 409 ON ALL FK-REFERENCED DELETES (NEVER 500!) ---
        mockMvc.perform(delete("/api/v1/participants/{id}", p1Id).header("X-API-Key", ADMIN_KEY)).andExpect(status().isConflict());
        mockMvc.perform(delete("/api/v1/participants/{id}", p2Id).header("X-API-Key", ADMIN_KEY)).andExpect(status().isConflict());
        mockMvc.perform(delete("/api/v1/athletes/{id}", athlete1Id).header("X-API-Key", ADMIN_KEY)).andExpect(status().isConflict());
        mockMvc.perform(delete("/api/v1/athletes/{id}", athlete2Id).header("X-API-Key", ADMIN_KEY)).andExpect(status().isConflict());
        mockMvc.perform(delete("/api/v1/divisions/{id}", divScored).header("X-API-Key", ADMIN_KEY)).andExpect(status().isConflict());
        mockMvc.perform(delete("/api/v1/divisions/{id}", divWorkoutOnly).header("X-API-Key", ADMIN_KEY)).andExpect(status().isConflict());
        mockMvc.perform(delete("/api/v1/movements/{id}", usedMovId).header("X-API-Key", ADMIN_KEY)).andExpect(status().isConflict());
        mockMvc.perform(delete("/api/v1/heats/{id}", heatId).header("X-API-Key", ADMIN_KEY)).andExpect(status().isConflict());

        // --- VERIFY CLEAN 204 ON UNREFERENCED / ON-DELETE-SET-NULL / CASCADE DELETES ---
        // Deleting unreferenced participant p3 cascades participant_member and frees athlete3
        mockMvc.perform(delete("/api/v1/participants/{id}", p3Id).header("X-API-Key", ADMIN_KEY)).andExpect(status().isNoContent());
        mockMvc.perform(delete("/api/v1/athletes/{id}", athlete3Id).header("X-API-Key", ADMIN_KEY)).andExpect(status().isNoContent());
        mockMvc.perform(delete("/api/v1/movements/{id}", unusedMovId).header("X-API-Key", ADMIN_KEY)).andExpect(status().isNoContent());
        // Deleting division referenced only by broadcast_state & announcement (ON DELETE SET NULL) succeeds!
        mockMvc.perform(delete("/api/v1/divisions/{id}", divBroadcastOnly).header("X-API-Key", ADMIN_KEY)).andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/broadcast/state"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeDivisionId").value(nullValue()));
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private void updateEventConfig(String json) throws Exception {
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk());
    }

    private long createDivision(String name, String scoringSystemOverride, Integer maxParticipants) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"name\":\"").append(name).append("\",\"teamSize\":1,\"genderRule\":\"ANY\"");
        if (scoringSystemOverride != null) {
            sb.append(",\"scoringSystemOverride\":\"").append(scoringSystemOverride).append("\"");
        }
        if (maxParticipants != null) {
            sb.append(",\"maxParticipants\":").append(maxParticipants);
        }
        sb.append("}");
        return postJson("/api/v1/divisions", ADMIN_KEY, sb.toString()).get("id").asLong();
    }

    private JsonNode createParticipant(long divisionId, String displayName) throws Exception {
        return postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId":%d,"displayName":"%s","waiverAccepted":true}
                """.formatted(divisionId, displayName));
    }

    private JsonNode createSingleBlockWorkout(
            long divisionId,
            String name,
            int eventNumber,
            String blockType,
            String scoreType,
            BigDecimal multiplier,
            boolean scoresRevealed
    ) throws Exception {
        return postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "%s",
                  "eventNumber": %d,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "scoresRevealed": %s,
                  "blocks": [
                    {
                      "blockType": "%s",
                      "timeCapSeconds": 600,
                      "scored": true,
                      "scoreLabel": "%d",
                      "scoreType": "%s",
                      "pointsMultiplier": %s
                    }
                  ]
                }
                """.formatted(name, eventNumber, divisionId, scoresRevealed, blockType, eventNumber, scoreType, multiplier.toPlainString()));
    }

    private void submitReps(long participantId, long blockId, int reps) throws Exception {
        postJson("/api/v1/scores", JUDGE_KEY,
                "{\"participantId\":" + participantId + ",\"workoutBlockId\":" + blockId + ",\"outcome\":\"COMPLETED\",\"reps\":" + reps + "}");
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
