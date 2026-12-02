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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class ScoringAndLeaderboardStressTest {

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
                    description='Reset for test',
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
    // SECTION A: CONCURRENT SCORE SUBMISSIONS & AUDIT LOG INTEGRITY
    // =========================================================================

    @Test
    void concurrentInitialScoreUpsertsOnSameParticipantAndBlockSucceedCleanly() throws Exception {
        long divId = createDivision("Concurrency Div", null);
        long pId = createParticipant(divId, "Runner One").get("id").asLong();
        JsonNode workout = createSingleBlockWorkout(divId, "WOD 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long blockId = workout.get("blocks").get(0).get("id").asLong();

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<Integer>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final int reps = 100 + i;
            futures.add(pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                MvcResult res = mockMvc.perform(post("/api/v1/scores")
                                .header("X-API-Key", JUDGE_KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":%d}
                                        """.formatted(pId, blockId, reps)))
                        .andReturn();
                return res.getResponse().getStatus();
            }));
        }

        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : futures) {
            statuses.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdownNow();

        // POST /api/v1/scores is explicitly an upsert ("Submit or update an official score"):
        // concurrent initial submissions for the same (participant, block) should upsert cleanly without 409/500 crashes
        assertThat(statuses)
                .as("All concurrent upsert requests on same (participant, block) should succeed cleanly without unique constraint 409/500 errors")
                .allMatch(s -> s == 201 || s == 200);

        Integer scoreCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM score WHERE participant_id = ? AND workout_block_id = ?",
                Integer.class, pId, blockId);
        assertThat(scoreCount).isEqualTo(1);
    }

    @Test
    void concurrentUpdatesToSameScorePreserveLinearAuditChainWithoutLostUpdates() throws Exception {
        long divId = createDivision("Audit Chain Div", null);
        long pId = createParticipant(divId, "Chain Athlete").get("id").asLong();
        JsonNode workout = createSingleBlockWorkout(divId, "WOD 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long blockId = workout.get("blocks").get(0).get("id").asLong();

        JsonNode initial = submitScore(JUDGE_KEY, pId, blockId, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":100,"notes":"initial"}
                """.formatted(pId, blockId));
        long scoreId = initial.get("id").asLong();

        int threads = 8;
        int rounds = 3;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger successCount = new AtomicInteger();

        for (int r = 0; r < rounds; r++) {
            final int roundBase = (r + 1) * 1000;
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                final int reps = roundBase + t;
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    MvcResult res = mockMvc.perform(post("/api/v1/scores")
                                    .header("X-API-Key", JUDGE_KEY)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("""
                                            {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":%d,"notes":"t-%d"}
                                            """.formatted(pId, blockId, reps, reps)))
                            .andReturn();
                    int status = res.getResponse().getStatus();
                    if (status == 201 || status == 200) {
                        successCount.incrementAndGet();
                    }
                    return status;
                }));
            }
            for (Future<Integer> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }
        }
        pool.shutdownNow();

        // Read audit entries in insertion order (id ASC) directly to inspect chain integrity
        List<Map<String, Object>> audits = jdbcTemplate.queryForList(
                "SELECT id, action, previous_snapshot_json, new_snapshot_json FROM score_audit_log WHERE score_id = ? ORDER BY id ASC",
                scoreId);

        assertThat(audits).hasSize(1 + successCount.get());
        assertThat(audits.get(0).get("ACTION")).isEqualTo("CREATED");

        // In a race-free linear audit history, each entry's previousSnapshot reps/notes must match the prior entry's newSnapshot
        // (comparing parsed fields avoids BigDecimal scale noise like 0 vs 0.000 while exposing genuine lost-update forks)
        for (int i = 1; i < audits.size(); i++) {
            JsonNode prevNew = objectMapper.readTree((String) audits.get(i - 1).get("NEW_SNAPSHOT_JSON"));
            JsonNode currPrev = objectMapper.readTree((String) audits.get(i).get("PREVIOUS_SNAPSHOT_JSON"));
            assertThat(currPrev.get("reps").asInt())
                    .as("Audit entry #%d forked from stale reps=%d instead of prior new reps=%d (concurrent lost update)",
                            i, currPrev.get("reps").asInt(), prevNew.get("reps").asInt())
                    .isEqualTo(prevNew.get("reps").asInt());
            assertThat(currPrev.get("notes").asText())
                    .as("Audit entry #%d forked from stale notes='%s' instead of prior new notes='%s'",
                            i, currPrev.get("notes").asText(), prevNew.get("notes").asText())
                    .isEqualTo(prevNew.get("notes").asText());
        }
    }

    @Test
    void concurrentScoreSubmissionsAcrossParallelBlocksAndParticipantsSucceed() throws Exception {
        long divId = createDivision("Parallel Blocks Div", null);
        List<Long> participantIds = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            participantIds.add(createParticipant(divId, "Athlete " + String.format("%02d", i)).get("id").asLong());
        }

        JsonNode workout = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Quad Score Event",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME","pointsMultiplier":1.0},
                    {"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"REPS","pointsMultiplier":1.0},
                    {"blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1C","scoreType":"WEIGHT","pointsMultiplier":1.0},
                    {"blockType":"INTERVAL","timeCapSeconds":300,"scored":true,"scoreLabel":"1D","scoreType":"CALORIES","pointsMultiplier":1.0}
                  ]
                }
                """.formatted(divId));
        long b1 = workout.get("blocks").get(0).get("id").asLong();
        long b2 = workout.get("blocks").get(1).get("id").asLong();
        long b3 = workout.get("blocks").get(2).get("id").asLong();
        long b4 = workout.get("blocks").get(3).get("id").asLong();

        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Integer>> futures = new ArrayList<>();
        for (int i = 0; i < participantIds.size(); i++) {
            final long pid = participantIds.get(i);
            final int rankIdx = i + 1;
            futures.add(pool.submit(() -> postScoreStatus(JUDGE_KEY, """
                    {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","timeSeconds":%d}
                    """.formatted(pid, b1, 200 + rankIdx * 10))));
            futures.add(pool.submit(() -> postScoreStatus(JUDGE_KEY, """
                    {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":%d}
                    """.formatted(pid, b2, 200 - rankIdx * 5))));
            futures.add(pool.submit(() -> postScoreStatus(JUDGE_KEY, """
                    {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":%d}
                    """.formatted(pid, b3, 150 - rankIdx * 2))));
            futures.add(pool.submit(() -> postScoreStatus(JUDGE_KEY, """
                    {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":%d}
                    """.formatted(pid, b4, 100 - rankIdx * 3))));
        }

        for (Future<Integer> f : futures) {
            assertThat(f.get(30, TimeUnit.SECONDS)).isEqualTo(201);
        }
        pool.shutdownNow();

        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(4)))
                .andExpect(jsonPath("$.standings", hasSize(10)))
                .andExpect(jsonPath("$.standings[0].participantId").value(participantIds.get(0)))
                .andExpect(jsonPath("$.standings[0].totalPoints").value(4))
                .andExpect(jsonPath("$.standings[9].participantId").value(participantIds.get(9)))
                .andExpect(jsonPath("$.standings[9].totalPoints").value(40));
    }

    // =========================================================================
    // SECTION B: SCORE TYPES, CAP+REPS, PENALTIES, BOUNDARIES & SCORE FORMATTER
    // =========================================================================

    @Test
    void allScoreTypesRankAndFormatCorrectlyWithPenaltiesCapAndTiebreaks() throws Exception {
        long divId = createDivision("All ScoreTypes Div", null);
        long p1 = createParticipant(divId, "Alpha").get("id").asLong();
        long p2 = createParticipant(divId, "Beta").get("id").asLong();
        long p3 = createParticipant(divId, "Gamma").get("id").asLong();

        JsonNode workout = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "All 7 Score Types",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"T","scoreType":"TIME","targetTotalReps":100,"tiebreakEnabled":true},
                    {"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreLabel":"R","scoreType":"REPS","tiebreakEnabled":true},
                    {"blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"W","scoreType":"WEIGHT","tiebreakEnabled":true},
                    {"blockType":"INTERVAL","timeCapSeconds":300,"scored":true,"scoreLabel":"D","scoreType":"DISTANCE","tiebreakEnabled":true},
                    {"blockType":"INTERVAL","timeCapSeconds":300,"scored":true,"scoreLabel":"C","scoreType":"CALORIES","tiebreakEnabled":true},
                    {"blockType":"INTERVAL","timeCapSeconds":60,"scored":true,"scoreLabel":"P","scoreType":"WATTS","tiebreakEnabled":true},
                    {"blockType":"LADDER","timeCapSeconds":300,"scored":true,"scoreLabel":"PTS","scoreType":"POINTS","tiebreakEnabled":true}
                  ]
                }
                """.formatted(divId));

        long bTime = workout.get("blocks").get(0).get("id").asLong();
        long bReps = workout.get("blocks").get(1).get("id").asLong();
        long bWeight = workout.get("blocks").get(2).get("id").asLong();
        long bDist = workout.get("blocks").get(3).get("id").asLong();
        long bCal = workout.get("blocks").get(4).get("id").asLong();
        long bWatts = workout.get("blocks").get(5).get("id").asLong();
        long bPoints = workout.get("blocks").get(6).get("id").asLong();

        // TIME: p1 = 300s + 30s penalty (330s -> 2nd), p2 = 315.5s (1st), p3 = CAPPED 90 reps - 5 penaltyReps = 85 reps (CAP + 15)
        submitScore(JUDGE_KEY, p1, bTime, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","timeSeconds":300,"penaltySeconds":30}
                """.formatted(p1, bTime));
        submitScore(JUDGE_KEY, p2, bTime, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","timeSeconds":315.5}
                """.formatted(p2, bTime));
        submitScore(JUDGE_KEY, p3, bTime, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"CAPPED","reps":90,"penaltyReps":5,"tiebreakSeconds":400}
                """.formatted(p3, bTime));

        // REPS: p1 = 100 - 10 penaltyReps = 90 (tb 200 -> 1st), p2 = 90 (tb null -> 2nd because recorded tb beats null), p3 = 5 - 20 penaltyReps -> clamped to 0 (3rd)
        submitScore(JUDGE_KEY, p1, bReps, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":100,"penaltyReps":10,"tiebreakSeconds":200}
                """.formatted(p1, bReps));
        submitScore(JUDGE_KEY, p2, bReps, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":90}
                """.formatted(p2, bReps));
        submitScore(JUDGE_KEY, p3, bReps, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":5,"penaltyReps":20}
                """.formatted(p3, bReps));

        // WEIGHT: p1 = 120.500 (tb 100), p2 = 120.5 (tb 100) -> exact tie despite scale difference! p3 = 0
        submitScore(JUDGE_KEY, p1, bWeight, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":120.500,"tiebreakSeconds":100}
                """.formatted(p1, bWeight));
        submitScore(JUDGE_KEY, p2, bWeight, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":120.5,"tiebreakSeconds":100}
                """.formatted(p2, bWeight));
        submitScore(JUDGE_KEY, p3, bWeight, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":0}
                """.formatted(p3, bWeight));

        // DISTANCE, CALORIES, WATTS, POINTS
        for (long bId : List.of(bDist, bCal, bWatts, bPoints)) {
            submitScore(JUDGE_KEY, p1, bId, """
                    {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":500.25}
                    """.formatted(p1, bId));
            submitScore(JUDGE_KEY, p2, bId, """
                    {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":400}
                    """.formatted(p2, bId));
            submitScore(JUDGE_KEY, p3, bId, """
                    {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":300}
                    """.formatted(p3, bId));
        }

        MvcResult res = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(7)))
                .andReturn();
        JsonNode lb = objectMapper.readTree(res.getResponse().getContentAsString());

        Map<Long, JsonNode> rows = new HashMap<>();
        for (JsonNode row : lb.get("standings")) {
            rows.put(row.get("participantId").asLong(), row);
        }

        // TIME placements
        assertThat(rows.get(p2).get("placements").get(0).get("rank").asInt()).isEqualTo(1);
        assertThat(rows.get(p2).get("placements").get(0).get("formattedScore").asText()).isEqualTo("05:15.5");
        assertThat(rows.get(p1).get("placements").get(0).get("rank").asInt()).isEqualTo(2);
        assertThat(rows.get(p1).get("placements").get(0).get("formattedScore").asText()).isEqualTo("05:30");
        assertThat(rows.get(p3).get("placements").get(0).get("rank").asInt()).isEqualTo(3);
        assertThat(rows.get(p3).get("placements").get(0).get("formattedScore").asText()).isEqualTo("CAP + 15 (85 reps)");

        // REPS placements
        assertThat(rows.get(p1).get("placements").get(1).get("rank").asInt()).isEqualTo(1);
        assertThat(rows.get(p1).get("placements").get(1).get("formattedScore").asText()).isEqualTo("90 reps");
        assertThat(rows.get(p2).get("placements").get(1).get("rank").asInt()).isEqualTo(2);
        assertThat(rows.get(p3).get("placements").get(1).get("formattedScore").asText()).isEqualTo("0 reps");

        // WEIGHT placements (p1 and p2 tied #1 despite 120.500 vs 120.5; p3 is #3)
        assertThat(rows.get(p1).get("placements").get(2).get("rank").asInt()).isEqualTo(1);
        assertThat(rows.get(p2).get("placements").get(2).get("rank").asInt()).isEqualTo(1);
        assertThat(rows.get(p3).get("placements").get(2).get("rank").asInt()).isEqualTo(3);
        assertThat(rows.get(p1).get("placements").get(2).get("formattedScore").asText()).isEqualTo("120.5 kg");

        // DISTANCE / CALORIES / WATTS / POINTS formatting
        assertThat(rows.get(p1).get("placements").get(3).get("formattedScore").asText()).isEqualTo("500.25 m");
        assertThat(rows.get(p1).get("placements").get(4).get("formattedScore").asText()).isEqualTo("500.25 cal");
        assertThat(rows.get(p1).get("placements").get(5).get("formattedScore").asText()).isEqualTo("500.25 W");
        assertThat(rows.get(p1).get("placements").get(6).get("formattedScore").asText()).isEqualTo("500.25 pts");
    }

    @Test
    void scoreFormatterFormatTimeHandlesSubsecondCarryWithoutLosingWholeSecond() {
        // Rounding 59.999s to 2 decimal places is 60.00s ("01:00"), NOT "00:59"!
        assertThat(ScoreFormatter.formatTime(new BigDecimal("59.999"))).isEqualTo("01:00");
        assertThat(ScoreFormatter.formatTime(new BigDecimal("59.995"))).isEqualTo("01:00");
        assertThat(ScoreFormatter.formatTime(new BigDecimal("10.996"))).isEqualTo("00:11");
        assertThat(ScoreFormatter.formatTime(new BigDecimal("0.999"))).isEqualTo("00:01");
        assertThat(ScoreFormatter.formatTime(new BigDecimal("3599.999"))).isEqualTo("60:00");
    }

    @Test
    void scoreFormatterAndLeaderboardStayConsistentWhenNumericValueNullAndRepsProvided() {
        WorkoutBlock calBlock = new WorkoutBlock();
        calBlock.setScoreType(ScoreType.CALORIES);

        Score repsOnly = new Score();
        repsOnly.setOutcome(ScoreOutcome.COMPLETED);
        repsOnly.setReps(150);
        repsOnly.setNumericValue(null);

        Score explicitLower = new Score();
        explicitLower.setOutcome(ScoreOutcome.COMPLETED);
        explicitLower.setNumericValue(new BigDecimal("100"));

        int cmp = leaderboardService.compareScores(repsOnly, explicitLower, calBlock);
        String formatted = ScoreFormatter.format(repsOnly, calBlock);

        // If LeaderboardService counts reps=150 as 150 cal (beating 100 cal), ScoreFormatter MUST NOT display "0 cal"!
        if (cmp < 0) {
            assertThat(formatted)
                    .as("Score ranked above 100 cal must not be formatted as '0 cal'")
                    .isEqualTo("150 cal");
        }
    }

    @Test
    void timeBlockCompletedWithNullTimeMustNotOutrankCappedAthletes() {
        WorkoutBlock timeBlock = new WorkoutBlock();
        timeBlock.setScoreType(ScoreType.TIME);
        timeBlock.setTargetTotalReps(135);

        Score missingTimeCompleted = new Score();
        missingTimeCompleted.setOutcome(ScoreOutcome.COMPLETED);
        missingTimeCompleted.setTimeSeconds(null);

        Score capped120 = new Score();
        capped120.setOutcome(ScoreOutcome.CAPPED);
        capped120.setReps(120);
        capped120.setTiebreakSeconds(new BigDecimal("400"));

        // A COMPLETED score with null timeSeconds ("-") MUST NOT rank ahead of a CAPPED score with 120 completed reps!
        assertThat(leaderboardService.compareScores(capped120, missingTimeCompleted, timeBlock))
                .as("CAPPED athlete with 120 reps must beat COMPLETED score with missing/null timeSeconds")
                .isNegative();
    }

    @Test
    void negativeTimePenaltyTiebreakAndNumericScoresAreRejected() throws Exception {
        long divId = createDivision("Negative Bounds Div", null);
        long pId = createParticipant(divId, "Bounds Athlete").get("id").asLong();
        JsonNode workout = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Bounds WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"},
                    {"blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"WEIGHT"}
                  ]
                }
                """.formatted(divId));
        long timeBlockId = workout.get("blocks").get(0).get("id").asLong();
        long weightBlockId = workout.get("blocks").get(1).get("id").asLong();

        // Negative timeSeconds
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","timeSeconds":-10}
                                """.formatted(pId, timeBlockId)))
                .andExpect(status().isBadRequest());

        // Negative penaltySeconds (would subtract time as a bonus!)
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","timeSeconds":300,"penaltySeconds":-200}
                                """.formatted(pId, timeBlockId)))
                .andExpect(status().isBadRequest());

        // Negative tiebreakSeconds
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"participantId":%d,"workoutBlockId":%d,"outcome":"CAPPED","reps":50,"tiebreakSeconds":-15}
                                """.formatted(pId, timeBlockId)))
                .andExpect(status().isBadRequest());

        // Negative numericValue
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":-100}
                                """.formatted(pId, weightBlockId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void hugeBigDecimalScoreAndMultiplierValuesReturn400ValidationError() throws Exception {
        long divId = createDivision("BigDecimal Overflow Div", null);
        long pId = createParticipant(divId, "Overflow Athlete").get("id").asLong();
        JsonNode workout = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Overflow WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"1A","scoreType":"TIME"},
                    {"blockType":"FOR_WEIGHT","timeCapSeconds":300,"scored":true,"scoreLabel":"1B","scoreType":"WEIGHT"}
                  ]
                }
                """.formatted(divId));
        long timeBlockId = workout.get("blocks").get(0).get("id").asLong();
        long weightBlockId = workout.get("blocks").get(1).get("id").asLong();

        // time_seconds is NUMERIC(10,3) -> max 9999999.999; overflow should return 400 Bad Request, not 409/500 DB error
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","timeSeconds":999999999999.999}
                                """.formatted(pId, timeBlockId)))
                .andExpect(status().isBadRequest());

        // numeric_value is NUMERIC(12,3) -> max 999999999.999
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","numericValue":9999999999999.999}
                                """.formatted(pId, weightBlockId)))
                .andExpect(status().isBadRequest());

        // points_multiplier is NUMERIC(6,2) -> max 9999.99
        mockMvc.perform(post("/api/v1/workouts")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Huge Multiplier WOD",
                                  "eventNumber": 2,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS","pointsMultiplier":99999.99}
                                  ]
                                }
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void scoreFindAllAppliesAllCombinedFilterParameters() throws Exception {
        long divId = createDivision("Filter Div", null);
        long p1 = createParticipant(divId, "First").get("id").asLong();
        long p2 = createParticipant(divId, "Second").get("id").asLong();
        JsonNode workout = createSingleBlockWorkout(divId, "WOD 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long workoutId = workout.get("id").asLong();
        long blockId = workout.get("blocks").get(0).get("id").asLong();

        submitScore(JUDGE_KEY, p1, blockId, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":120}
                """.formatted(p1, blockId));
        submitScore(JUDGE_KEY, p2, blockId, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":150}
                """.formatted(p2, blockId));

        // Combined workoutBlockId + participantId MUST return ONLY p2's score!
        mockMvc.perform(get("/api/v1/scores")
                        .param("workoutBlockId", String.valueOf(blockId))
                        .param("participantId", String.valueOf(p2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].participantId").value(p2));

        // Combined workoutId + participantId MUST return ONLY p2's score!
        mockMvc.perform(get("/api/v1/scores")
                        .param("workoutId", String.valueOf(workoutId))
                        .param("participantId", String.valueOf(p2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].participantId").value(p2));
    }

    // =========================================================================
    // SECTION C: LEADERBOARD ENGINE (LOW/HIGH POINT, TIES, TIEBREAKS, STATUSES, FREEZE/REVEAL)
    // =========================================================================

    @Test
    void lowPointHighPointCustomTableLinearStepDivisionOverrideTiesAndDnsDnfWdDq() throws Exception {
        // Global config: HIGH_POINT with custom table [100, 95, 90] and linear step 5 beyond table
        updateEventConfig("""
                {
                  "name": "Scoring Engine Test",
                  "scoringSystem": "HIGH_POINT",
                  "highPointTable": [100, 95, 90],
                  "highPointMax": 100,
                  "highPointStep": 5,
                  "tiebreakStrategy": "COUNTBACK_ONLY",
                  "autoValidateScores": true
                }
                """);

        long highDivId = createDivision("HighPoint Div", null);
        long lowOverrideDivId = createDivision("LowPoint Override Div", "LOW_POINT");

        long h1 = createParticipant(highDivId, "H1").get("id").asLong();
        long h2 = createParticipant(highDivId, "H2").get("id").asLong();
        long h3 = createParticipant(highDivId, "H3").get("id").asLong();
        long h4 = createParticipant(highDivId, "H4").get("id").asLong();
        long h5 = createParticipant(highDivId, "H5").get("id").asLong();
        long h6 = createParticipant(highDivId, "H6").get("id").asLong();

        // Event 1 with 1.5x multiplier
        JsonNode w1 = createSingleBlockWorkout(highDivId, "E1", 1, "AMRAP", "REPS", new BigDecimal("1.5"), true);
        long b1 = w1.get("blocks").get(0).get("id").asLong();

        // h1 & h2 tied 1st (both 200 reps -> rank 1 -> 100 * 1.5 = 150)
        // h3 is 3rd (standard competition ranking -> rank 3 -> 90 * 1.5 = 135)
        // h4 is 4th (beyond table: 90 - (4-3)*5 = 85 -> 85 * 1.5 = 127.5)
        // h5 is DNF with 10 reps (rank 5 -> 80 * 1.5 = 120)
        // h6 is DNS (bottom -> rank 6 -> 0 pts)
        submitScore(JUDGE_KEY, h1, b1, "{\"participantId\":" + h1 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"reps\":200}");
        submitScore(JUDGE_KEY, h2, b1, "{\"participantId\":" + h2 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"reps\":200}");
        submitScore(JUDGE_KEY, h3, b1, "{\"participantId\":" + h3 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"reps\":180}");
        submitScore(JUDGE_KEY, h4, b1, "{\"participantId\":" + h4 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"reps\":150}");
        submitScore(JUDGE_KEY, h5, b1, "{\"participantId\":" + h5 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"DNF\",\"reps\":10}");
        submitScore(JUDGE_KEY, h6, b1, "{\"participantId\":" + h6 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"DNS\"}");

        // Unrevealed Event 2 should be hidden from public but visible to staff
        JsonNode w2 = createSingleBlockWorkout(highDivId, "E2 Hidden", 2, "AMRAP", "REPS", BigDecimal.ONE, false);
        long b2 = w2.get("blocks").get(0).get("id").asLong();
        submitScore(JUDGE_KEY, h6, b2, "{\"participantId\":" + h6 + ",\"workoutBlockId\":" + b2 + ",\"outcome\":\"COMPLETED\",\"reps\":999}");

        MvcResult res = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", highDivId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scoringSystem").value("HIGH_POINT"))
                .andExpect(jsonPath("$.columns", hasSize(1)))
                .andReturn();
        JsonNode lb = objectMapper.readTree(res.getResponse().getContentAsString());

        assertThat(lb.get("standings").get(0).get("overallRank").asInt()).isEqualTo(1);
        assertThat(lb.get("standings").get(0).get("tied").asBoolean()).isTrue();
        assertThat(lb.get("standings").get(0).get("totalPoints").decimalValue()).isEqualByComparingTo("150");
        assertThat(lb.get("standings").get(1).get("overallRank").asInt()).isEqualTo(1);
        assertThat(lb.get("standings").get(1).get("tied").asBoolean()).isTrue();
        assertThat(lb.get("standings").get(2).get("participantId").asLong()).isEqualTo(h3);
        assertThat(lb.get("standings").get(2).get("overallRank").asInt()).isEqualTo(3);
        assertThat(lb.get("standings").get(2).get("totalPoints").decimalValue()).isEqualByComparingTo("135");
        assertThat(lb.get("standings").get(3).get("participantId").asLong()).isEqualTo(h4);
        assertThat(lb.get("standings").get(3).get("totalPoints").decimalValue()).isEqualByComparingTo("127.5");
        assertThat(lb.get("standings").get(4).get("participantId").asLong()).isEqualTo(h5);
        assertThat(lb.get("standings").get(4).get("totalPoints").decimalValue()).isEqualByComparingTo("120");
        assertThat(lb.get("standings").get(5).get("participantId").asLong()).isEqualTo(h6);
        assertThat(lb.get("standings").get(5).get("totalPoints").decimalValue()).isEqualByComparingTo("0");

        // Staff with includeUnpublished=true sees Event 2 as well
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}?includeUnpublished=true", highDivId)
                        .header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(2)));

        // Division override: LOW_POINT despite global HIGH_POINT
        long l1 = createParticipant(lowOverrideDivId, "L1").get("id").asLong();
        long l2 = createParticipant(lowOverrideDivId, "L2").get("id").asLong();
        JsonNode lw1 = createSingleBlockWorkout(lowOverrideDivId, "Low E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long lb1 = lw1.get("blocks").get(0).get("id").asLong();
        submitScore(JUDGE_KEY, l1, lb1, "{\"participantId\":" + l1 + ",\"workoutBlockId\":" + lb1 + ",\"outcome\":\"COMPLETED\",\"reps\":100}");
        submitScore(JUDGE_KEY, l2, lb1, "{\"participantId\":" + l2 + ",\"workoutBlockId\":" + lb1 + ",\"outcome\":\"WD\"}");

        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", lowOverrideDivId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scoringSystem").value("LOW_POINT"))
                .andExpect(jsonPath("$.standings[0].participantId").value(l1))
                .andExpect(jsonPath("$.standings[0].totalPoints").value(1))
                .andExpect(jsonPath("$.standings[1].participantId").value(l2))
                .andExpect(jsonPath("$.standings[1].totalPoints").value(2));

        // Linear step mode (clear custom table with empty list)
        updateEventConfig("""
                {
                  "name": "Linear Step Test",
                  "scoringSystem": "HIGH_POINT",
                  "highPointTable": [],
                  "highPointMax": 100,
                  "highPointStep": 40,
                  "tiebreakStrategy": "COUNTBACK_ONLY",
                  "autoValidateScores": true
                }
                """);
        // Ranks 1, 1, 3, 4 -> points: 100, 100, max(0, 100-80)=20, max(0, 100-120)=0 (with 1.5x -> 150, 150, 30, 0)
        MvcResult linearRes = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", highDivId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode linearLb = objectMapper.readTree(linearRes.getResponse().getContentAsString());
        assertThat(linearLb.get("standings").get(2).get("totalPoints").decimalValue()).isEqualByComparingTo("30");
        assertThat(linearLb.get("standings").get(3).get("totalPoints").decimalValue()).isEqualByComparingTo("0");
    }

    @Test
    void disqualifiedParticipantMustNotStealBlockRanksFromActiveAthletes() throws Exception {
        updateEventConfig("""
                {
                  "name": "DQ Rank Integrity",
                  "scoringSystem": "HIGH_POINT",
                  "highPointTable": [100, 95, 90],
                  "autoValidateScores": true
                }
                """);
        long divId = createDivision("DQ Div", null);
        long p1 = createParticipant(divId, "Cheater").get("id").asLong();
        long p2 = createParticipant(divId, "Legit Winner").get("id").asLong();
        long p3 = createParticipant(divId, "Legit RunnerUp").get("id").asLong();

        JsonNode w1 = createSingleBlockWorkout(divId, "E1", 1, "FOR_TIME", "TIME", BigDecimal.ONE, true);
        long b1 = w1.get("blocks").get(0).get("id").asLong();

        // p1 initially posts fastest time, then gets DISQUALIFIED
        submitScore(JUDGE_KEY, p1, b1, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":100}");
        submitScore(JUDGE_KEY, p2, b1, "{\"participantId\":" + p2 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":200}");
        submitScore(JUDGE_KEY, p3, b1, "{\"participantId\":" + p3 + ",\"workoutBlockId\":" + b1 + ",\"outcome\":\"COMPLETED\",\"timeSeconds\":300}");

        mockMvc.perform(patch("/api/v1/participants/{id}", p1)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DISQUALIFIED\"}"))
                .andExpect(status().isOk());

        MvcResult res = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode lb = objectMapper.readTree(res.getResponse().getContentAsString());

        // Legit Winner (p2) MUST receive block rank #1 and 100 pts (NOT rank #2 and 95 pts with nobody in 1st place!)
        JsonNode winner = lb.get("standings").get(0);
        assertThat(winner.get("participantId").asLong()).isEqualTo(p2);
        assertThat(winner.get("placements").get(0).get("rank").asInt())
                .as("Active 1st-place athlete must get block rank #1 after faster athlete is DISQUALIFIED")
                .isEqualTo(1);
        assertThat(winner.get("totalPoints").decimalValue()).isEqualByComparingTo("100");
    }

    @Test
    void lastWorkoutOnlyTiebreakMustNotFallBackToCountback() throws Exception {
        updateEventConfig("""
                {
                  "name": "Last Workout Only Test",
                  "scoringSystem": "LOW_POINT",
                  "tiebreakStrategy": "LAST_WORKOUT_ONLY",
                  "autoValidateScores": true
                }
                """);
        long divId = createDivision("Tiebreak Div", null);
        long pA = createParticipant(divId, "Athlete A").get("id").asLong();
        long pB = createParticipant(divId, "Athlete B").get("id").asLong();
        long pC = createParticipant(divId, "Athlete C").get("id").asLong();

        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long b2 = createSingleBlockWorkout(divId, "E2", 2, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long b3 = createSingleBlockWorkout(divId, "E3", 3, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        // E1: A=1st(1), B=2nd(2), C=3rd(3)
        submitScore(JUDGE_KEY, pA, b1, "{\"participantId\":" + pA + ",\"workoutBlockId\":" + b1 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, pB, b1, "{\"participantId\":" + pB + ",\"workoutBlockId\":" + b1 + ",\"reps\":180}");
        submitScore(JUDGE_KEY, pC, b1, "{\"participantId\":" + pC + ",\"workoutBlockId\":" + b1 + ",\"reps\":150}");

        // E2: C=1st(1), B=2nd(2), A=3rd(3)
        submitScore(JUDGE_KEY, pC, b2, "{\"participantId\":" + pC + ",\"workoutBlockId\":" + b2 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, pB, b2, "{\"participantId\":" + pB + ",\"workoutBlockId\":" + b2 + ",\"reps\":180}");
        submitScore(JUDGE_KEY, pA, b2, "{\"participantId\":" + pA + ",\"workoutBlockId\":" + b2 + ",\"reps\":150}");

        // E3 (last workout): C=1st(1), A & B TIED 2nd(2)
        // Totals: C=5 pts (#1), A=6 pts (history 1,3,2), B=6 pts (history 2,2,2)
        // Under LAST_WORKOUT_ONLY, A and B tied in E3 -> MUST remain tied at rank 2 (NOT broken by A's E1 win!)
        submitScore(JUDGE_KEY, pC, b3, "{\"participantId\":" + pC + ",\"workoutBlockId\":" + b3 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, pA, b3, "{\"participantId\":" + pA + ",\"workoutBlockId\":" + b3 + ",\"reps\":180}");
        submitScore(JUDGE_KEY, pB, b3, "{\"participantId\":" + pB + ",\"workoutBlockId\":" + b3 + ",\"reps\":180}");

        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].participantId").value(pC))
                .andExpect(jsonPath("$.standings[1].overallRank").value(2))
                .andExpect(jsonPath("$.standings[1].tied").value(true))
                .andExpect(jsonPath("$.standings[2].overallRank").value(2))
                .andExpect(jsonPath("$.standings[2].tied").value(true));
    }

    @Test
    void highPointTableWithNullElementMustBeRejectedAndNotCrashLeaderboardWith500() throws Exception {
        long divId = createDivision("Null Table Div", null);
        long p1 = createParticipant(divId, "P1").get("id").asLong();
        long p2 = createParticipant(divId, "P2").get("id").asLong();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        submitScore(JUDGE_KEY, p1, b1, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + b1 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, p2, b1, "{\"participantId\":" + p2 + ",\"workoutBlockId\":" + b1 + ",\"reps\":150}");

        MvcResult configRes = mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Null Entry Table",
                                  "scoringSystem": "HIGH_POINT",
                                  "highPointTable": [100, null, 80],
                                  "autoValidateScores": true
                                }
                                """))
                .andReturn();

        // Either rejected at config update with 400, OR if accepted must never crash leaderboard with 500 NPE
        if (configRes.getResponse().getStatus() == 200) {
            mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                    .andExpect(status().isOk());
        } else {
            assertThat(configRes.getResponse().getStatus()).isEqualTo(400);
        }
    }

    @Test
    void highPointLinearStepIntegerOverflowMustFloorAtZero() throws Exception {
        updateEventConfig("""
                {
                  "name": "Step Overflow",
                  "scoringSystem": "HIGH_POINT",
                  "highPointTable": [],
                  "highPointMax": 100,
                  "highPointStep": 1500000000,
                  "autoValidateScores": true
                }
                """);
        long divId = createDivision("Step Overflow Div", null);
        long p1 = createParticipant(divId, "P1").get("id").asLong();
        long p2 = createParticipant(divId, "P2").get("id").asLong();
        long p3 = createParticipant(divId, "P3").get("id").asLong();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        submitScore(JUDGE_KEY, p1, b1, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + b1 + ",\"reps\":300}");
        submitScore(JUDGE_KEY, p2, b1, "{\"participantId\":" + p2 + ",\"workoutBlockId\":" + b1 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, p3, b1, "{\"participantId\":" + p3 + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}");

        MvcResult res = mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode lb = objectMapper.readTree(res.getResponse().getContentAsString());

        // Rank 3: 100 - 2 * 1,500,000,000 must floor at 0 (NOT int-overflow to +1,294,967,396 pts putting p3 in 1st!)
        assertThat(lb.get("standings").get(0).get("participantId").asLong()).isEqualTo(p1);
        assertThat(lb.get("standings").get(2).get("participantId").asLong()).isEqualTo(p3);
        assertThat(lb.get("standings").get(2).get("totalPoints").decimalValue()).isEqualByComparingTo("0");
    }

    @Test
    void frozenLeaderboardMustNotLeakOrSortByPostFreezeCuts() throws Exception {
        long divId = createDivision("Freeze Cut Div", null);
        long alice = createParticipant(divId, "Alice").get("id").asLong();
        long bob = createParticipant(divId, "Bob").get("id").asLong();

        JsonNode w1 = createSingleBlockWorkout(divId, "Event 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long b1 = w1.get("blocks").get(0).get("id").asLong();
        JsonNode w2 = createSingleBlockWorkout(divId, "Event 2", 2, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w2Id = w2.get("id").asLong();
        long b2 = w2.get("blocks").get(0).get("id").asLong();

        // Event 1: Alice 1st (1 pt), Bob 2nd (2 pts)
        submitScore(JUDGE_KEY, alice, b1, "{\"participantId\":" + alice + ",\"workoutBlockId\":" + b1 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, bob, b1, "{\"participantId\":" + bob + ",\"workoutBlockId\":" + b1 + ",\"reps\":150}");

        // Freeze public leaderboard after Event 1 before Event 2 results & cut
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\":true,\"frozenAfterEventNumber\":1}"))
                .andExpect(status().isOk());

        // Event 2 (hidden by freeze): Bob wins big, Alice finishes last -> cut to Top 1 after Event 2 eliminates Alice
        submitScore(JUDGE_KEY, bob, b2, "{\"participantId\":" + bob + ",\"workoutBlockId\":" + b2 + ",\"reps\":250}");
        submitScore(JUDGE_KEY, alice, b2, "{\"participantId\":" + alice + ",\"workoutBlockId\":" + b2 + ",\"reps\":50}");
        // Make Bob unambiguously #1 after Event 2 (Bob 2+1=3, Alice 1+2=3 -> Bob won last workout E2 so Bob is #1!)
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w2Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(alice));

        // Public leaderboard frozen after Event 1 MUST still show Alice #1 (1 pt), cut=false, NOT spoil Event 2 cut!
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.frozen").value(true))
                .andExpect(jsonPath("$.columns", hasSize(1)))
                .andExpect(jsonPath("$.standings[0].participantId").value(alice))
                .andExpect(jsonPath("$.standings[0].cut").value(false))
                .andExpect(jsonPath("$.standings[0].cutAfterEventNumber").value(nullValue()));
    }

    @Test
    void publicScoreEndpointsMustRespectScoresRevealedAndLeaderboardFreeze() throws Exception {
        long divId = createDivision("Reveal Leak Div", null);
        long p1 = createParticipant(divId, "Secret Athlete").get("id").asLong();

        // Workout with scoresRevealed = false
        JsonNode secretWod = createSingleBlockWorkout(divId, "Secret Final", 1, "AMRAP", "REPS", BigDecimal.ONE, false);
        long secretWodId = secretWod.get("id").asLong();
        long secretBlockId = secretWod.get("blocks").get(0).get("id").asLong();
        JsonNode score = submitScore(JUDGE_KEY, p1, secretBlockId,
                "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + secretBlockId + ",\"reps\":222}");
        long scoreId = score.get("id").asLong();

        // Public leaderboard hides it...
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(0)));

        // ...so unauthenticated /api/v1/scores, /api/v1/scores/{id}, and /api/v1/scores/export-csv MUST NOT leak it!
        mockMvc.perform(get("/api/v1/scores").param("workoutId", String.valueOf(secretWodId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        mockMvc.perform(get("/api/v1/scores/{id}", scoreId))
                .andExpect(status().is4xxClientError());

        MvcResult csvRes = mockMvc.perform(get("/api/v1/scores/export-csv").param("workoutId", String.valueOf(secretWodId)))
                .andReturn();
        if (csvRes.getResponse().getStatus() == 200) {
            assertThat(csvRes.getResponse().getContentAsString())
                    .as("Public CSV export must not leak unrevealed workout scores")
                    .doesNotContain("Secret Athlete");
        }
    }

    @Test
    void publicScoreCsvExportMustNotLeakFrozenWorkoutScores() throws Exception {
        long divId = createDivision("Frozen CSV Div", null);
        long p1 = createParticipant(divId, "Frozen Podium Athlete").get("id").asLong();
        JsonNode finalWod = createSingleBlockWorkout(divId, "Podium Final", 2, "AMRAP", "REPS", BigDecimal.ONE, true);
        long finalWodId = finalWod.get("id").asLong();
        long finalBlockId = finalWod.get("blocks").get(0).get("id").asLong();
        submitScore(JUDGE_KEY, p1, finalBlockId,
                "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + finalBlockId + ",\"reps\":333}");

        // Freeze public leaderboard after Event 1 (hides Event 2!)
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\":true,\"frozenAfterEventNumber\":1}"))
                .andExpect(status().isOk());

        MvcResult csvRes = mockMvc.perform(get("/api/v1/scores/export-csv").param("workoutId", String.valueOf(finalWodId)))
                .andReturn();
        if (csvRes.getResponse().getStatus() == 200) {
            assertThat(csvRes.getResponse().getContentAsString())
                    .as("Public score CSV export must not leak scores of workouts hidden by leaderboard freeze")
                    .doesNotContain("Frozen Podium Athlete");
        }
    }

    @Test
    void publicWorkoutFindByIdMustNotExposeDraftOrFutureReleaseWorkout() throws Exception {
        long divId = createDivision("Draft Workout Div", null);
        JsonNode draftWod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Top Secret Draft Final",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "DRAFT",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId));
        long draftId = draftWod.get("id").asLong();

        Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS);
        JsonNode futureWod = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Scheduled Future WOD",
                  "eventNumber": 2,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "releaseAt": "%s",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId, tomorrow.toString()));
        long futureId = futureWod.get("id").asLong();

        // Public list hides both...
        mockMvc.perform(get("/api/v1/workouts").param("divisionId", String.valueOf(divId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // ...so public GET /api/v1/workouts/{id} must NOT expose DRAFT or unreleased workouts!
        mockMvc.perform(get("/api/v1/workouts/{id}", draftId))
                .andExpect(status().is4xxClientError());
        mockMvc.perform(get("/api/v1/workouts/{id}", futureId))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void negativePointsMultiplierOnWorkoutBlockIsRejected() throws Exception {
        long divId = createDivision("Neg Multiplier Div", null);
        mockMvc.perform(post("/api/v1/workouts")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Inverted WOD",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS","pointsMultiplier":-2.0}
                                  ]
                                }
                                """.formatted(divId)))
                .andExpect(status().isBadRequest());
    }

    // =========================================================================
    // SECTION D: COMPETITION CUTS (apply-cut)
    // =========================================================================

    @Test
    void applyCutMustNotEliminateParticipantTiedAtCutLineByAlphabeticalName() throws Exception {
        long divId = createDivision("Tie Cut Div", null);
        long alice = createParticipant(divId, "Alice").get("id").asLong();
        long bob = createParticipant(divId, "Bob").get("id").asLong();
        long charlie = createParticipant(divId, "Charlie").get("id").asLong();
        long dave = createParticipant(divId, "Dave").get("id").asLong();

        JsonNode w1 = createSingleBlockWorkout(divId, "Qualifier", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w1Id = w1.get("id").asLong();
        long b1 = w1.get("blocks").get(0).get("id").asLong();

        // Alice #1 (200), Bob & Charlie TIED #2 (both 150 reps, identical rank=2, tied=true), Dave #4 (100)
        submitScore(JUDGE_KEY, alice, b1, "{\"participantId\":" + alice + ",\"workoutBlockId\":" + b1 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, bob, b1, "{\"participantId\":" + bob + ",\"workoutBlockId\":" + b1 + ",\"reps\":150}");
        submitScore(JUDGE_KEY, charlie, b1, "{\"participantId\":" + charlie + ",\"workoutBlockId\":" + b1 + ",\"reps\":150}");
        submitScore(JUDGE_KEY, dave, b1, "{\"participantId\":" + dave + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}");

        // Cut Top 2: both Bob and Charlie have overallRank == 2 (tied=true)!
        // Charlie must NOT be eliminated merely because "Bob" < "Charlie" alphabetically!
        MvcResult cutRes = mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":2}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode cut = objectMapper.readTree(cutRes.getResponse().getContentAsString());

        List<Long> advancing = new ArrayList<>();
        cut.get("advancingParticipantIds").forEach(n -> advancing.add(n.asLong()));
        List<Long> eliminated = new ArrayList<>();
        cut.get("eliminatedParticipantIds").forEach(n -> eliminated.add(n.asLong()));

        assertThat(advancing)
                .as("Both Bob and Charlie tied at overallRank=2 must advance together")
                .containsExactlyInAnyOrder(alice, bob, charlie);
        assertThat(eliminated).containsExactly(dave);
    }

    @Test
    void reapplyingCutOnSameWorkoutReEvaluatesPreviouslyCutParticipants() throws Exception {
        long divId = createDivision("Reapply Cut Div", null);
        long p1 = createParticipant(divId, "One").get("id").asLong();
        long p2 = createParticipant(divId, "Two").get("id").asLong();
        long p3 = createParticipant(divId, "Three").get("id").asLong();

        JsonNode w1 = createSingleBlockWorkout(divId, "Event 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w1Id = w1.get("id").asLong();
        long b1 = w1.get("blocks").get(0).get("id").asLong();

        submitScore(JUDGE_KEY, p1, b1, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + b1 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, p2, b1, "{\"participantId\":" + p2 + ",\"workoutBlockId\":" + b1 + ",\"reps\":180}");
        JsonNode p3Score = submitScore(JUDGE_KEY, p3, b1, "{\"participantId\":" + p3 + ",\"workoutBlockId\":" + b1 + ",\"reps\":150}");

        // First cut: Top 2 -> p3 is eliminated (cutAfterEventNumber = 1)
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(p3));

        // Score correction (e.g. post-appeal): p3 actually scored 250 reps (#1)!
        submitScore(HEAD_JUDGE_KEY, p3, b1, "{\"participantId\":" + p3 + ",\"workoutBlockId\":" + b1 + ",\"reps\":250}");

        // Re-apply cut Top 2 on Event 1 -> p3 MUST advance (un-cut) and p2 must now be eliminated!
        MvcResult reCutRes = mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":2}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode reCut = objectMapper.readTree(reCutRes.getResponse().getContentAsString());

        List<Long> advancing = new ArrayList<>();
        reCut.get("advancingParticipantIds").forEach(n -> advancing.add(n.asLong()));
        List<Long> eliminated = new ArrayList<>();
        reCut.get("eliminatedParticipantIds").forEach(n -> eliminated.add(n.asLong()));

        assertThat(advancing)
                .as("Re-applying cut on Event 1 after score correction must un-cut p3 (now #1) and advance p3 & p1")
                .containsExactlyInAnyOrder(p3, p1);
        assertThat(eliminated).containsExactly(p2);
    }

    @Test
    void applyCutOnEvent1MustEvaluateStandingsThroughEvent1Only() throws Exception {
        long divId = createDivision("Cut Scope Div", null);
        long p1 = createParticipant(divId, "Strong E1").get("id").asLong();
        long p2 = createParticipant(divId, "Strong E2").get("id").asLong();

        JsonNode w1 = createSingleBlockWorkout(divId, "Event 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w1Id = w1.get("id").asLong();
        long b1 = w1.get("blocks").get(0).get("id").asLong();

        JsonNode w2 = createSingleBlockWorkout(divId, "Event 2", 2, "AMRAP", "REPS", new BigDecimal("2.0"), true);
        long b2 = w2.get("blocks").get(0).get("id").asLong();

        // Event 1: p1 clearly wins (200 vs 100)
        submitScore(JUDGE_KEY, p1, b1, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + b1 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, p2, b1, "{\"participantId\":" + p2 + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}");

        // Event 2 (2x weight) already has scores where p2 wins -> overall p2 leads (2+2=4 vs 1+4=5)
        submitScore(JUDGE_KEY, p2, b2, "{\"participantId\":" + p2 + ",\"workoutBlockId\":" + b2 + ",\"reps\":300}");
        submitScore(JUDGE_KEY, p1, b2, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + b2 + ",\"reps\":100}");

        // Applying cut on Event 1 MUST use standings as of Event 1 (p1 advances, p2 eliminated), NOT Event 2!
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.advancingParticipantIds[0]").value(p1))
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(p2));
    }

    @Test
    void submitScoreRejectsCutParticipantOnPostCutWorkout() throws Exception {
        long divId = createDivision("Post-Cut Score Div", null);
        long p1 = createParticipant(divId, "Advancer").get("id").asLong();
        long p2 = createParticipant(divId, "Cut Athlete").get("id").asLong();

        JsonNode w1 = createSingleBlockWorkout(divId, "Event 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w1Id = w1.get("id").asLong();
        long b1 = w1.get("blocks").get(0).get("id").asLong();
        JsonNode w2 = createSingleBlockWorkout(divId, "Final Event 2", 2, "AMRAP", "REPS", BigDecimal.ONE, true);
        long b2 = w2.get("blocks").get(0).get("id").asLong();

        submitScore(JUDGE_KEY, p1, b1, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + b1 + ",\"reps\":200}");
        submitScore(JUDGE_KEY, p2, b1, "{\"participantId\":" + p2 + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}");

        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(p2));

        // Submitting a score for cut participant p2 on Event 2 (post-cut) should be rejected (4xx)
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p2 + ",\"workoutBlockId\":" + b2 + ",\"reps\":300}"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void multiStageCutPreservesLaterCutAboveEarlierCutOnLeaderboard() throws Exception {
        long divId = createDivision("Multi Cut Div", null);
        long[] p = new long[6];
        for (int i = 0; i < 6; i++) {
            p[i] = createParticipant(divId, "Ath " + (i + 1)).get("id").asLong();
        }

        JsonNode w1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w1Id = w1.get("id").asLong();
        long b1 = w1.get("blocks").get(0).get("id").asLong();

        JsonNode w2 = createSingleBlockWorkout(divId, "E2", 2, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w2Id = w2.get("id").asLong();
        long b2 = w2.get("blocks").get(0).get("id").asLong();

        JsonNode w3 = createSingleBlockWorkout(divId, "E3 Final", 3, "AMRAP", "REPS", BigDecimal.ONE, true);
        long b3 = w3.get("blocks").get(0).get("id").asLong();

        // E1: p[0]..p[5] rank 1..6 -> cut Top 4 (p[4], p[5] cut after E1)
        for (int i = 0; i < 6; i++) {
            submitScore(JUDGE_KEY, p[i], b1, "{\"participantId\":" + p[i] + ",\"workoutBlockId\":" + b1 + ",\"reps\":" + (600 - i * 50) + "}");
        }
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":4}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eliminatedCount").value(2));

        // E2: p[0]..p[3] compete -> cut Top 2 (p[2], p[3] cut after E2)
        for (int i = 0; i < 4; i++) {
            submitScore(JUDGE_KEY, p[i], b2, "{\"participantId\":" + p[i] + ",\"workoutBlockId\":" + b2 + ",\"reps\":" + (400 - i * 50) + "}");
        }
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w2Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\":2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.advancingCount").value(2))
                .andExpect(jsonPath("$.eliminatedCount").value(2));

        // E3 Final: p[1] beats p[0]
        submitScore(JUDGE_KEY, p[1], b3, "{\"participantId\":" + p[1] + ",\"workoutBlockId\":" + b3 + ",\"reps\":500}");
        submitScore(JUDGE_KEY, p[0], b3, "{\"participantId\":" + p[0] + ",\"workoutBlockId\":" + b3 + ",\"reps\":400}");

        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings", hasSize(6)))
                // Non-cut finalists rank 1-2
                .andExpect(jsonPath("$.standings[0].cut").value(false))
                .andExpect(jsonPath("$.standings[1].cut").value(false))
                // Cut after E2 rank 3-4 (above cut after E1!)
                .andExpect(jsonPath("$.standings[2].participantId").value(p[2]))
                .andExpect(jsonPath("$.standings[2].cutAfterEventNumber").value(2))
                .andExpect(jsonPath("$.standings[2].placements[2].formattedScore").value("CUT"))
                .andExpect(jsonPath("$.standings[3].participantId").value(p[3]))
                .andExpect(jsonPath("$.standings[3].cutAfterEventNumber").value(2))
                // Cut after E1 rank 5-6
                .andExpect(jsonPath("$.standings[4].participantId").value(p[4]))
                .andExpect(jsonPath("$.standings[4].cutAfterEventNumber").value(1))
                .andExpect(jsonPath("$.standings[4].placements[1].formattedScore").value("CUT"))
                .andExpect(jsonPath("$.standings[4].placements[2].formattedScore").value("CUT"))
                .andExpect(jsonPath("$.standings[5].participantId").value(p[5]))
                .andExpect(jsonPath("$.standings[5].cutAfterEventNumber").value(1));
    }

    // =========================================================================
    // SECTION E: WORKOUT CLONING, UPDATES & FK-SAFE DELETION
    // =========================================================================

    @Test
    void workoutCloningDeepCopiesBlocksAndMovementsAndResetsStatusToDraft() throws Exception {
        long srcDivId = createDivision("Elite Source", null);
        long dstDivId = createDivision("Scaled Target", null);

        JsonNode src = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Hero WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "description": "Original desc",
                  "movementStandards": "Full depth",
                  "flowNotes": "Rotate clockwise",
                  "status": "PUBLISHED",
                  "scoresRevealed": true,
                  "isFinal": true,
                  "cutTopN": 10,
                  "defaultDurationMinutes": 20,
                  "blocks": [
                    {
                      "orderIndex": 0,
                      "name": "Part A",
                      "blockType": "FOR_TIME",
                      "rounds": 3,
                      "timeCapSeconds": 720,
                      "scored": true,
                      "scoreLabel": "1A",
                      "scoreType": "TIME",
                      "targetTotalReps": 90,
                      "tiebreakEnabled": true,
                      "tiebreakLabel": "After Round 2",
                      "pointsMultiplier": 1.5,
                      "movements": [
                        {"movementName": "Thruster", "reps": 21, "volume": 43, "unit": "KG", "notes": "RX bar"},
                        {"movementName": "Pull-Up", "reps": 21, "unit": "REPS"}
                      ]
                    },
                    {
                      "orderIndex": 1,
                      "name": "Rest",
                      "blockType": "REST",
                      "timeCapSeconds": 120,
                      "scored": false
                    }
                  ]
                }
                """.formatted(srcDivId));
        long srcId = src.get("id").asLong();

        JsonNode clone = postJson("/api/v1/workouts/" + srcId + "/clone", ADMIN_KEY, """
                {"targetDivisionId":%d,"newName":"Hero WOD Scaled","newEventNumber":2}
                """.formatted(dstDivId));

        assertThat(clone.get("id").asLong()).isNotEqualTo(srcId);
        assertThat(clone.get("divisionId").asLong()).isEqualTo(dstDivId);
        assertThat(clone.get("name").asText()).isEqualTo("Hero WOD Scaled");
        assertThat(clone.get("eventNumber").asInt()).isEqualTo(2);
        assertThat(clone.get("status").asText()).isEqualTo("DRAFT");
        assertThat(clone.get("blocks")).hasSize(2);
        assertThat(clone.get("blocks").get(0).get("id").asLong())
                .isNotEqualTo(src.get("blocks").get(0).get("id").asLong());
        assertThat(clone.get("blocks").get(0).get("movements")).hasSize(2);
        assertThat(clone.get("blocks").get(0).get("movements").get(0).get("id").asLong())
                .isNotEqualTo(src.get("blocks").get(0).get("movements").get(0).get("id").asLong());
        assertThat(clone.get("blocks").get(0).get("pointsMultiplier").decimalValue()).isEqualByComparingTo("1.5");

        // Mutating source workout must NOT affect clone (true deep copy)
        mockMvc.perform(put("/api/v1/workouts/{id}", srcId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Mutated Source",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreType":"REPS"}]
                                }
                                """.formatted(srcDivId)))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/workouts/{id}", clone.get("id").asLong())
                        .header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Hero WOD Scaled"))
                .andExpect(jsonPath("$.blocks", hasSize(2)))
                .andExpect(jsonPath("$.blocks[0].movements", hasSize(2)));
    }

    @Test
    void cloneWorkoutRejectsNonPositiveEventNumber() throws Exception {
        long srcDivId = createDivision("Clone Src NonPos", null);
        long dstDivId = createDivision("Clone Dst NonPos", null);
        long srcId = createSingleBlockWorkout(srcDivId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("id").asLong();

        mockMvc.perform(post("/api/v1/workouts/{id}/clone", srcId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetDivisionId\":" + dstDivId + ",\"newEventNumber\":0}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/workouts/{id}/clone", srcId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetDivisionId\":" + dstDivId + ",\"newEventNumber\":-3}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void cloneAndCreateWorkoutRejectDuplicateEventNumberInSameDivision() throws Exception {
        long divA = createDivision("Conflict Div A", null);
        long divB = createDivision("Conflict Div B", null);
        long wA1 = createSingleBlockWorkout(divA, "A Event 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("id").asLong();
        createSingleBlockWorkout(divB, "B Event 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);

        // Cloning A's Event 1 into B (which already has Event 1) without changing newEventNumber should fail with 409 Conflict
        mockMvc.perform(post("/api/v1/workouts/{id}/clone", wA1)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetDivisionId\":" + divB + "}"))
                .andExpect(status().isConflict());

        // Creating a duplicate Event 1 in Div A should also fail with 409 Conflict
        mockMvc.perform(post("/api/v1/workouts")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Duplicate Event 1",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED",
                                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":300,"scored":true,"scoreType":"REPS"}]
                                }
                                """.formatted(divA)))
                .andExpect(status().isConflict());
    }

    @Test
    void updatingWorkoutDivisionWhenScoresExistIsRejected() throws Exception {
        long divA = createDivision("Move Div A", null);
        long divB = createDivision("Move Div B", null);
        long pA = createParticipant(divA, "Athlete A").get("id").asLong();
        JsonNode wA = createSingleBlockWorkout(divA, "Event 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long wAId = wA.get("id").asLong();
        long bA = wA.get("blocks").get(0).get("id").asLong();

        submitScore(JUDGE_KEY, pA, bA, "{\"participantId\":" + pA + ",\"workoutBlockId\":" + bA + ",\"reps\":100}");

        // Reassigning workout's divisionId to divB when divA scores exist would strand divA scores -> must be rejected (4xx)
        mockMvc.perform(put("/api/v1/workouts/{id}", wAId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Moved Event 1",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "status": "PUBLISHED"
                                }
                                """.formatted(divB)))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void updatingWorkoutMetadataWhilePreservingBlocksSucceedsWhenScoresExist() throws Exception {
        long divId = createDivision("Update Scored WOD Div", null);
        long pId = createParticipant(divId, "Scored Athlete").get("id").asLong();
        JsonNode w = createSingleBlockWorkout(divId, "Original Name", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long workoutId = w.get("id").asLong();
        long blockId = w.get("blocks").get(0).get("id").asLong();

        submitScore(JUDGE_KEY, pId, blockId, "{\"participantId\":" + pId + ",\"workoutBlockId\":" + blockId + ",\"reps\":150}");

        // Editing workout name/description via PUT with the same block payload must NOT fail with 409 FK violation
        // by wiping and re-inserting workout_block rows that scores already reference!
        mockMvc.perform(put("/api/v1/workouts/{id}", workoutId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Updated Name With Typo Fix",
                                  "eventNumber": 1,
                                  "divisionId": %d,
                                  "description": "Clarified movement standards",
                                  "status": "PUBLISHED",
                                  "blocks": [
                                    {"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreLabel":"1","scoreType":"REPS","pointsMultiplier":1}
                                  ]
                                }
                                """.formatted(divId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Updated Name With Typo Fix"));
    }

    @Test
    void deletingWorkoutsWithAndWithoutForeignKeyReferencesReturnsCleanStatusCodes() throws Exception {
        long divId = createDivision("Delete FK Div", null);
        long p1 = createParticipant(divId, "FK Athlete").get("id").asLong();
        long arenaId = postJson("/api/v1/arenas", ADMIN_KEY, "{\"name\":\"FK Arena\",\"laneCount\":4}").get("id").asLong();

        // 1. Unreferenced workout -> 204 No Content
        long cleanWodId = createSingleBlockWorkout(divId, "Unreferenced WOD", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("id").asLong();
        mockMvc.perform(delete("/api/v1/workouts/{id}", cleanWodId).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isNoContent());

        // 2. Workout referenced only by JudgeNote (ON DELETE SET NULL) -> 204 No Content
        long noteWodId = createSingleBlockWorkout(divId, "Note WOD", 2, "AMRAP", "REPS", BigDecimal.ONE, true).get("id").asLong();
        postJson("/api/v1/judge-notes", JUDGE_KEY, "{\"workoutId\":" + noteWodId + ",\"message\":\"Check standards\"}");
        mockMvc.perform(delete("/api/v1/workouts/{id}", noteWodId).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isNoContent());

        // 3. Workout referenced by Score -> clean 409 Conflict (never 500)
        JsonNode scoredWod = createSingleBlockWorkout(divId, "Scored WOD", 3, "AMRAP", "REPS", BigDecimal.ONE, true);
        long scoredWodId = scoredWod.get("id").asLong();
        long scoredBlockId = scoredWod.get("blocks").get(0).get("id").asLong();
        submitScore(JUDGE_KEY, p1, scoredBlockId, "{\"participantId\":" + p1 + ",\"workoutBlockId\":" + scoredBlockId + ",\"reps\":100}");
        mockMvc.perform(delete("/api/v1/workouts/{id}", scoredWodId).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());

        // 4. Workout referenced by Heat -> clean 409 Conflict (never 500)
        long heatWodId = createSingleBlockWorkout(divId, "Heat WOD", 4, "AMRAP", "REPS", BigDecimal.ONE, true).get("id").asLong();
        postJson("/api/v1/heats", ADMIN_KEY, "{\"workoutId\":" + heatWodId + ",\"arenaId\":" + arenaId + ",\"heatNumber\":1}");
        mockMvc.perform(delete("/api/v1/workouts/{id}", heatWodId).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());
    }

    // =========================================================================
    // SECTION F: ATHLETE PIN CONFIRMATION & SCORE LIFECYCLE
    // =========================================================================

    @Test
    void athletePinConfirmationWorkflowHandlesWrongPinLockedNonOwnedAndAutoValidateModes() throws Exception {
        updateEventConfig("""
                {
                  "name": "PIN Confirm Test",
                  "scoringSystem": "LOW_POINT",
                  "autoValidateScores": false,
                  "requireAthleteConfirmation": true
                }
                """);
        long divId = createDivision("PIN Div", null);
        JsonNode p1 = createParticipant(divId, "Owner");
        JsonNode p2 = createParticipant(divId, "Other");
        long p1Id = p1.get("id").asLong();
        String p1Pin = p1.get("confirmationPin").asText();
        String p2Pin = p2.get("confirmationPin").asText();
        String wrongPin = p1Pin.equals("0000") ? "9999" : "0000";

        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long b2 = createSingleBlockWorkout(divId, "E2", 2, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        // Judge submits -> SUBMITTED (since autoValidate=false)
        JsonNode s1 = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}");
        long s1Id = s1.get("id").asLong();
        assertThat(s1.get("status").asText()).isEqualTo("SUBMITTED");

        // Wrong PIN -> 403
        mockMvc.perform(post("/api/v1/scores/{id}/confirm", s1Id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmationPin\":\"" + wrongPin + "\"}"))
                .andExpect(status().isForbidden());

        // Another participant's PIN (if distinct) -> 403
        if (!p2Pin.equals(p1Pin)) {
            mockMvc.perform(post("/api/v1/scores/{id}/confirm", s1Id)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"confirmationPin\":\"" + p2Pin + "\"}"))
                    .andExpect(status().isForbidden());
        }

        // Regular JUDGE attempting staffOverride=true without PIN -> 403
        mockMvc.perform(post("/api/v1/scores/{id}/confirm", s1Id)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"staffOverride\":true}"))
                .andExpect(status().isForbidden());

        // Correct PIN with autoValidate=false -> ATHLETE_CONFIRMED (not VALIDATED yet)
        mockMvc.perform(post("/api/v1/scores/{id}/confirm", s1Id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmationPin\":\"" + p1Pin + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.athleteConfirmed").value(true))
                .andExpect(jsonPath("$.status").value("ATHLETE_CONFIRMED"));

        // Lock score -> subsequent confirm attempt fails with 409 Conflict
        mockMvc.perform(post("/api/v1/scores/{id}/lock", s1Id).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("LOCKED"));

        mockMvc.perform(post("/api/v1/scores/{id}/confirm", s1Id)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmationPin\":\"" + p1Pin + "\"}"))
                .andExpect(status().isConflict());

        // Switch to autoValidateScores=true + requireAthleteConfirmation=true
        updateEventConfig("""
                {
                  "name": "PIN AutoValidate Test",
                  "scoringSystem": "LOW_POINT",
                  "autoValidateScores": true,
                  "requireAthleteConfirmation": true
                }
                """);
        JsonNode s2 = submitScore(JUDGE_KEY, p1Id, b2, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b2 + ",\"reps\":120}");
        long s2Id = s2.get("id").asLong();
        assertThat(s2.get("status").asText()).isEqualTo("SUBMITTED");

        // HEAD_JUDGE staffOverride -> confirms and auto-validates to VALIDATED
        mockMvc.perform(post("/api/v1/scores/{id}/confirm", s2Id)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"staffOverride\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.athleteConfirmed").value(true))
                .andExpect(jsonPath("$.status").value("VALIDATED"));
    }

    @Test
    void judgeCannotForgeAthleteConfirmationWithoutPinOnSubmit() throws Exception {
        updateEventConfig("""
                {
                  "name": "PIN Forge Guard",
                  "scoringSystem": "LOW_POINT",
                  "autoValidateScores": true,
                  "requireAthleteConfirmation": true
                }
                """);
        long divId = createDivision("Forge Div", null);
        long p1Id = createParticipant(divId, "Victim Athlete").get("id").asLong();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        // A regular JUDGE passes athleteConfirmed=true with NO athletePin:
        // must NOT forge athlete confirmation or bypass requireAthleteConfirmation!
        MvcResult res = mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":100,"athleteConfirmed":true}
                                """.formatted(p1Id, b1)))
                .andReturn();

        if (res.getResponse().getStatus() == 201) {
            JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
            assertThat(body.get("athleteConfirmed").asBoolean())
                    .as("Regular JUDGE must not be able to set athleteConfirmed=true without providing the athlete's PIN")
                    .isFalse();
            assertThat(body.get("status").asText()).isEqualTo("SUBMITTED");
        } else {
            assertThat(res.getResponse().getStatus()).isIn(400, 403);
        }
    }

    @Test
    void modifyingAlreadyConfirmedScoreWithoutPinMustResetAthleteConfirmation() throws Exception {
        updateEventConfig("""
                {
                  "name": "Reset Confirm On Edit",
                  "scoringSystem": "LOW_POINT",
                  "autoValidateScores": true,
                  "requireAthleteConfirmation": true
                }
                """);
        long divId = createDivision("Reset Confirm Div", null);
        JsonNode p1 = createParticipant(divId, "Confirmed Athlete");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        // 1. Submit & confirm with athlete's PIN -> VALIDATED, athleteConfirmed=true
        JsonNode initial = submitScore(JUDGE_KEY, p1Id, b1, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":200,"athletePin":"%s"}
                """.formatted(p1Id, b1, pin));
        assertThat(initial.get("athleteConfirmed").asBoolean()).isTrue();
        assertThat(initial.get("status").asText()).isEqualTo("VALIDATED");

        // 2. Judge alters score from 200 reps down to 100 reps WITHOUT athlete PIN!
        JsonNode modified = submitScore(JUDGE_KEY, p1Id, b1, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":100,"athleteConfirmed":false}
                """.formatted(p1Id, b1));

        // Athlete NEVER confirmed 100 reps -> athleteConfirmed MUST reset to false and status MUST return to SUBMITTED!
        assertThat(modified.get("athleteConfirmed").asBoolean())
                .as("Modifying an already-confirmed score without athlete PIN must invalidate prior athlete confirmation")
                .isFalse();
        assertThat(modified.get("status").asText())
                .as("Unconfirmed modified score under requireAthleteConfirmation=true must drop back to SUBMITTED")
                .isEqualTo("SUBMITTED");
    }

    @Test
    void confirmingAlreadyConfirmedScoreRejectsOrPreservesOriginalTimestampWithoutDuplicateAudit() throws Exception {
        long divId = createDivision("Double Confirm Div", null);
        JsonNode p1 = createParticipant(divId, "Repeat Athlete");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        JsonNode score = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}");
        long scoreId = score.get("id").asLong();

        MvcResult firstConfirm = mockMvc.perform(post("/api/v1/scores/{id}/confirm", scoreId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmationPin\":\"" + pin + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String firstConfirmedAt = objectMapper.readTree(firstConfirm.getResponse().getContentAsString())
                .get("athleteConfirmedAt").asText();

        Thread.sleep(20);

        MvcResult secondConfirm = mockMvc.perform(post("/api/v1/scores/{id}/confirm", scoreId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmationPin\":\"" + pin + "\"}"))
                .andReturn();

        // Either 409 Conflict (already confirmed) OR idempotent 200 preserving original timestamp & no duplicate audit entry
        if (secondConfirm.getResponse().getStatus() == 200) {
            String secondConfirmedAt = objectMapper.readTree(secondConfirm.getResponse().getContentAsString())
                    .get("athleteConfirmedAt").asText();
            assertThat(secondConfirmedAt)
                    .as("Re-confirming an already-confirmed score must not overwrite original athleteConfirmedAt")
                    .isEqualTo(firstConfirmedAt);

            Integer confirmAuditCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM score_audit_log WHERE score_id = ? AND action = 'ATHLETE_CONFIRMED'",
                    Integer.class, scoreId);
            assertThat(confirmAuditCount).isEqualTo(1);
        } else {
            assertThat(secondConfirm.getResponse().getStatus()).isEqualTo(409);
        }
    }

    @Test
    void submitScoreRejectsMismatchedHeatLaneFromDifferentWorkoutOrParticipant() throws Exception {
        long divId = createDivision("Lane Integrity Div", null);
        long p1 = createParticipant(divId, "Lane P1").get("id").asLong();
        long p2 = createParticipant(divId, "Lane P2").get("id").asLong();
        long arenaId = postJson("/api/v1/arenas", ADMIN_KEY, "{\"name\":\"Lane Arena\",\"laneCount\":2}").get("id").asLong();

        JsonNode w1 = createSingleBlockWorkout(divId, "WOD 1", 1, "AMRAP", "REPS", BigDecimal.ONE, true);
        long w1Id = w1.get("id").asLong();
        JsonNode w2 = createSingleBlockWorkout(divId, "WOD 2", 2, "AMRAP", "REPS", BigDecimal.ONE, true);
        long b2 = w2.get("blocks").get(0).get("id").asLong();

        JsonNode heat = postJson("/api/v1/heats", ADMIN_KEY,
                "{\"workoutId\":" + w1Id + ",\"arenaId\":" + arenaId + ",\"heatNumber\":1}");
        long heatId = heat.get("id").asLong();
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p1 + "}"))
                .andExpect(status().isOk());

        long w1Lane1Id = heat.get("lanes").get(0).get("id").asLong();

        // Submitting score for p2 on WOD 2 while attaching p1's WOD 1 heatLaneId must be rejected (400)
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"participantId":%d,"workoutBlockId":%d,"heatLaneId":%d,"outcome":"COMPLETED","reps":100}
                                """.formatted(p2, b2, w1Lane1Id)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void judgeCannotOverwriteScoreWhileUnderAppeal() throws Exception {
        long divId = createDivision("Under Appeal Lock Div", null);
        JsonNode p1 = createParticipant(divId, "Appealing Athlete");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Missed 10 reps","participantPin":"%s"}
                """.formatted(scoreId, pin));

        // While score is UNDER_APPEAL, regular JUDGE must NOT overwrite it and wipe UNDER_APPEAL status!
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":90}"))
                .andExpect(status().isConflict());
    }

    // =========================================================================
    // SECTION G: APPEALS, SECURITY, CONCURRENCY & STATE MACHINE
    // =========================================================================

    @Test
    void appealLifecycleAtomicAdjustmentAuditLogLockedScoreAndResolvedGuard() throws Exception {
        long divId = createDivision("Appeals Flow Div", null);
        JsonNode p1 = createParticipant(divId, "P1");
        JsonNode p2 = createParticipant(divId, "P2");
        long p1Id = p1.get("id").asLong();
        long p2Id = p2.get("id").asLong();
        String p1Pin = p1.get("confirmationPin").asText();
        String p2Pin = p2.get("confirmationPin").asText();

        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        long s1Id = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}").get("id").asLong();
        long s2Id = submitScore(JUDGE_KEY, p2Id, b1, "{\"participantId\":" + p2Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":110}").get("id").asLong();

        // Wrong PIN / another participant's PIN -> 403
        String wrongPin = p1Pin.equals("1111") ? "2222" : "1111";
        mockMvc.perform(post("/api/v1/appeals")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scoreId\":" + s1Id + ",\"reason\":\"Bad pin\",\"participantPin\":\"" + wrongPin + "\"}"))
                .andExpect(status().isForbidden());

        if (!p2Pin.equals(p1Pin)) {
            mockMvc.perform(post("/api/v1/appeals")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"scoreId\":" + s1Id + ",\"reason\":\"Other athlete pin\",\"participantPin\":\"" + p2Pin + "\"}"))
                    .andExpect(status().isForbidden());
        }

        // Valid appeal -> score moves to UNDER_APPEAL
        long appealId = postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Counted 120 reps on video","requestedAdjustment":"120 reps","participantPin":"%s"}
                """.formatted(s1Id, p1Pin)).get("id").asLong();

        // Decision=OPEN is rejected (400)
        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"OPEN\"}"))
                .andExpect(status().isBadRequest());

        // Approve with atomic adjustment -> updates score, audit log, and leaderboard!
        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"decision":"APPROVED","resolutionNotes":"Video verified","scoreAdjustment":{"reps":120}}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].participantId").value(p1Id))
                .andExpect(jsonPath("$.standings[0].placements[0].formattedScore").value("120 reps"));

        // Re-resolving already APPROVED appeal -> 409 Conflict
        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"REJECTED\",\"resolutionNotes\":\"Changed mind\"}"))
                .andExpect(status().isConflict());

        // Locking s2 blocks new appeals on s2 -> 409 Conflict
        mockMvc.perform(post("/api/v1/scores/{id}/lock", s2Id).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/appeals")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"scoreId\":" + s2Id + ",\"reason\":\"Too late\",\"participantPin\":\"" + p2Pin + "\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    void unauthenticatedUserCannotAppealAnotherParticipantsScoreUsingPublicCheckInCode() throws Exception {
        long divId = createDivision("CheckIn Hijack Div", null);
        long victimId = createParticipant(divId, "Victim Leader").get("id").asLong();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long victimScoreId = submitScore(JUDGE_KEY, victimId, b1,
                "{\"participantId\":" + victimId + ",\"workoutBlockId\":" + b1 + ",\"reps\":200}").get("id").asLong();

        // Attacker (unauthenticated PUBLIC) queries public participant endpoint
        MvcResult publicGet = mockMvc.perform(get("/api/v1/participants/{id}", victimId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode publicParticipant = objectMapper.readTree(publicGet.getResponse().getContentAsString());
        assertThat(publicParticipant.get("confirmationPin").isNull()).isTrue();
        String leakedCheckInCode = publicParticipant.get("checkInCode").isNull()
                ? null : publicParticipant.get("checkInCode").asText();

        if (leakedCheckInCode != null) {
            // Attacker attempts to open an appeal on Victim's score using publicly visible checkInCode!
            mockMvc.perform(post("/api/v1/appeals")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"scoreId":%d,"reason":"Sabotage appeal","participantPin":"%s"}
                                    """.formatted(victimScoreId, leakedCheckInCode)))
                    .andExpect(status().isForbidden());
        }
    }

    @Test
    void duplicateOpenAppealOnSameScoreIsRejected() throws Exception {
        long divId = createDivision("Duplicate Appeal Div", null);
        JsonNode p1 = createParticipant(divId, "Double Protest");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        // First appeal succeeds
        postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"First protest","participantPin":"%s"}
                """.formatted(scoreId, pin));

        // Second open appeal on the SAME score must be rejected (409 Conflict)
        mockMvc.perform(post("/api/v1/appeals")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"scoreId":%d,"reason":"Duplicate protest","participantPin":"%s"}
                                """.formatted(scoreId, pin)))
                .andExpect(status().isConflict());
    }

    @Test
    void withdrawnAppealCannotBeReResolvedToApproved() throws Exception {
        long divId = createDivision("Withdrawn ReResolve Div", null);
        JsonNode p1 = createParticipant(divId, "Withdrawing Athlete");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        long appealId = postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Wait never mind","participantPin":"%s"}
                """.formatted(scoreId, pin)).get("id").asLong();

        // Withdraw appeal (terminal state with resolvedAt set)
        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"WITHDRAWN\",\"resolutionNotes\":\"Athlete withdrew protest\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("WITHDRAWN"));

        // Re-reviewing an already WITHDRAWN appeal with APPROVED must fail with 409 Conflict!
        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"APPROVED\",\"scoreAdjustment\":{\"reps\":999}}"))
                .andExpect(status().isConflict());
    }

    @Test
    void withdrawnAppealAuditLogMustNotFalselyRecordAppealRejected() throws Exception {
        long divId = createDivision("Withdrawn Audit Div", null);
        JsonNode p1 = createParticipant(divId, "Audit Withdrawer");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        long appealId = postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Withdrawn protest","participantPin":"%s"}
                """.formatted(scoreId, pin)).get("id").asLong();

        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"WITHDRAWN\",\"resolutionNotes\":\"Athlete withdrew\"}"))
                .andExpect(status().isOk());

        List<String> actions = jdbcTemplate.queryForList(
                "SELECT action FROM score_audit_log WHERE score_id = ? ORDER BY id ASC", String.class, scoreId);
        assertThat(actions)
                .as("Withdrawing an appeal must not falsely record APPEAL_REJECTED in immutable audit log")
                .doesNotContain("APPEAL_REJECTED");
    }

    @Test
    void concurrentApproveAndRejectOnSameAppealAllowsOnlyOneResolution() throws Exception {
        long divId = createDivision("Concurrent Appeal Div", null);
        JsonNode p1 = createParticipant(divId, "Race Protest");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        long appealId = postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Concurrent review test","participantPin":"%s"}
                """.formatted(scoreId, pin)).get("id").asLong();

        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        List<Future<Integer>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            final boolean approve = (i % 2 == 0);
            final int adjustedReps = 200 + i;
            futures.add(pool.submit(() -> {
                barrier.await(10, TimeUnit.SECONDS);
                String body = approve
                        ? "{\"decision\":\"APPROVED\",\"resolutionNotes\":\"Approve\",\"scoreAdjustment\":{\"reps\":" + adjustedReps + "}}"
                        : "{\"decision\":\"REJECTED\",\"resolutionNotes\":\"Reject\"}";
                MvcResult res = mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                                .header("X-API-Key", HEAD_JUDGE_KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body))
                        .andReturn();
                return res.getResponse().getStatus();
            }));
        }

        List<Integer> statuses = new ArrayList<>();
        for (Future<Integer> f : futures) {
            statuses.add(f.get(30, TimeUnit.SECONDS));
        }
        pool.shutdownNow();

        long okCount = statuses.stream().filter(s -> s == 200).count();
        assertThat(okCount)
                .as("Exactly ONE concurrent appeal review must succeed; all others must be rejected with 409 (got statuses: %s)", statuses)
                .isEqualTo(1L);

        Integer resolutionAudits = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM score_audit_log WHERE score_id = ? AND action IN ('APPEAL_APPROVED', 'APPEAL_REJECTED', 'APPEAL_WITHDRAWN')",
                Integer.class, scoreId);
        assertThat(resolutionAudits)
                .as("Score audit log must record exactly ONE resolution entry for the single appeal")
                .isEqualTo(1);
    }

    @Test
    void appealResolutionCannotModifyOrUnlockLockedScore() throws Exception {
        long divId = createDivision("Lock vs Appeal Div", null);
        JsonNode p1 = createParticipant(divId, "Locked Protest");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        // Open appeal
        long appealId = postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Protest before lock","participantPin":"%s"}
                """.formatted(scoreId, pin)).get("id").asLong();

        // Attempt to lock while appeal is open
        MvcResult lockRes = mockMvc.perform(post("/api/v1/scores/{id}/lock", scoreId)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andReturn();

        // If locking an UNDER_APPEAL score was allowed, reviewing the appeal MUST NOT unlock or mutate the LOCKED score!
        if (lockRes.getResponse().getStatus() == 200) {
            mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"decision\":\"APPROVED\",\"scoreAdjustment\":{\"reps\":999}}"))
                    .andExpect(status().isConflict());

            mockMvc.perform(get("/api/v1/scores/{id}", scoreId).header("X-API-Key", ADMIN_KEY))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("LOCKED"))
                    .andExpect(jsonPath("$.reps").value(100));
        } else {
            assertThat(lockRes.getResponse().getStatus()).isEqualTo(409);
        }
    }

    @Test
    void openingAppealOnUnvalidatedScoreMustNotPublishItOnPublicLeaderboard() throws Exception {
        updateEventConfig("""
                {
                  "name": "Manual Validation Event",
                  "scoringSystem": "LOW_POINT",
                  "autoValidateScores": false,
                  "requireAthleteConfirmation": false
                }
                """);
        long divId = createDivision("Manual Val Leak Div", null);
        JsonNode p1 = createParticipant(divId, "Unvalidated Athlete");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        // Before appeal: SUBMITTED score is NOT shown on public leaderboard
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].placements[0].scoreId").value(nullValue()));

        // Open appeal on unvalidated score
        postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Testing unvalidated appeal","participantPin":"%s"}
                """.formatted(scoreId, pin));

        // Opening an appeal MUST NOT prematurely publish an unvalidated score on the public leaderboard!
        mockMvc.perform(get("/api/v1/leaderboard/division/{id}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].placements[0].scoreId").value(nullValue()));
    }

    @Test
    void withdrawingAppealOnUnvalidatedScoreMustNotAutoPromoteItToValidated() throws Exception {
        updateEventConfig("""
                {
                  "name": "Manual Validation Withdraw Event",
                  "scoringSystem": "LOW_POINT",
                  "autoValidateScores": false,
                  "requireAthleteConfirmation": false
                }
                """);
        long divId = createDivision("Manual Val Withdraw Div", null);
        JsonNode p1 = createParticipant(divId, "Unvalidated Withdrawer");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();

        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        long appealId = postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Never mind","participantPin":"%s"}
                """.formatted(scoreId, pin)).get("id").asLong();

        // Withdrawing the appeal MUST NOT auto-promote an unvalidated score to VALIDATED!
        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"decision\":\"WITHDRAWN\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/scores/{id}", scoreId).header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value(not("VALIDATED")));
    }

    @Test
    void appealScoreAdjustmentRejectsNegativeValuesAndNegativePenalties() throws Exception {
        long divId = createDivision("Neg Appeal Adj Div", null);
        JsonNode p1 = createParticipant(divId, "Adj Athlete");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        long appealId = postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Adjust penalty","participantPin":"%s"}
                """.formatted(scoreId, pin)).get("id").asLong();

        // Negative penaltyReps (-50) would make effectiveReps = 100 - (-50) = 150! Must be rejected with 400!
        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"decision":"APPROVED","scoreAdjustment":{"reps":-10,"penaltyReps":-50,"penaltySeconds":-30}}
                                """))
                .andExpect(status().isBadRequest());
    }

    @Test
    void publicUserCannotReadAppealsByIdWithoutAuthentication() throws Exception {
        long divId = createDivision("Appeal Auth Div", null);
        JsonNode p1 = createParticipant(divId, "Private Protest");
        long p1Id = p1.get("id").asLong();
        String pin = p1.get("confirmationPin").asText();
        long b1 = createSingleBlockWorkout(divId, "E1", 1, "AMRAP", "REPS", BigDecimal.ONE, true).get("blocks").get(0).get("id").asLong();
        long scoreId = submitScore(JUDGE_KEY, p1Id, b1, "{\"participantId\":" + p1Id + ",\"workoutBlockId\":" + b1 + ",\"reps\":100}")
                .get("id").asLong();

        long appealId = postJson("/api/v1/appeals", null, """
                {"scoreId":%d,"reason":"Confidential medical protest","participantPin":"%s"}
                """.formatted(scoreId, pin)).get("id").asLong();

        // GET /api/v1/appeals requires JUDGE -> returns 401 for unauthenticated
        mockMvc.perform(get("/api/v1/appeals"))
                .andExpect(status().isUnauthorized());

        // GET /api/v1/appeals/{id} must also require authentication instead of exposing private appeals publicly!
        mockMvc.perform(get("/api/v1/appeals/{id}", appealId))
                .andExpect(status().isUnauthorized());
    }

    // =========================================================================
    // HELPER METHODS
    // =========================================================================

    private void updateEventConfig(String json) throws Exception {
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isOk());
    }

    private long createDivision(String name, String scoringSystemOverride) throws Exception {
        String overrideField = scoringSystemOverride != null
                ? ",\"scoringSystemOverride\":\"" + scoringSystemOverride + "\""
                : "";
        return postJson("/api/v1/divisions", ADMIN_KEY, """
                {"name":"%s","teamSize":1,"genderRule":"ANY"%s}
                """.formatted(name, overrideField)).get("id").asLong();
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

    private JsonNode submitScore(String apiKey, long participantId, long blockId, String jsonBody) throws Exception {
        return postJson("/api/v1/scores", apiKey, jsonBody);
    }

    private int postScoreStatus(String apiKey, String jsonBody) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBody))
                .andReturn();
        return res.getResponse().getStatus();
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
