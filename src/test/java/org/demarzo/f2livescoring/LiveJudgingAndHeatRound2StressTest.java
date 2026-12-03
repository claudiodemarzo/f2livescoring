package org.demarzo.f2livescoring;

import jakarta.websocket.ContainerProvider;
import jakarta.websocket.WebSocketContainer;
import org.demarzo.f2livescoring.dto.BroadcastDtos.BroadcastOverlayPayload;
import org.demarzo.f2livescoring.dto.HeatDtos.HeatResponse;
import org.demarzo.f2livescoring.dto.HeatDtos.LiveLaneUpdateRequest;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.security.ApiKeyService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Round 2 iterative stress, concurrency, privacy, state-machine, and cross-module test suite
 * targeting Round 1 fix regressions and untested edge cases on integrated HEAD b8c025b.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LiveJudgingAndHeatRound2StressTest {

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

    @BeforeEach
    void resetDatabaseBefore() {
        cleanDatabase();
    }

    @AfterEach
    void resetDatabaseAfter() {
        cleanDatabase();
    }

    private void cleanDatabase() {
        jdbcTemplate.execute("DELETE FROM appeal");
        jdbcTemplate.execute("DELETE FROM score_audit_log");
        jdbcTemplate.execute("DELETE FROM score");
        jdbcTemplate.execute("DELETE FROM judge_note");
        jdbcTemplate.execute("DELETE FROM announcement");
        jdbcTemplate.execute("""
                UPDATE broadcast_state
                SET active_scene = 'IDLE', active_heat_id = NULL, active_division_id = NULL,
                    active_slide_id = NULL, ticker_text = NULL
                WHERE id = 1
                """);
        jdbcTemplate.execute("DELETE FROM broadcast_slide");
        jdbcTemplate.execute("DELETE FROM heat_lane");
        jdbcTemplate.execute("DELETE FROM heat");
        jdbcTemplate.execute("DELETE FROM arena");
        jdbcTemplate.execute("DELETE FROM judge");
        jdbcTemplate.execute("DELETE FROM workout_block_movement");
        jdbcTemplate.execute("DELETE FROM workout_block");
        jdbcTemplate.execute("DELETE FROM workout");
        jdbcTemplate.execute("DELETE FROM participant_member");
        jdbcTemplate.execute("DELETE FROM participant");
        jdbcTemplate.execute("DELETE FROM athlete");
        jdbcTemplate.execute("DELETE FROM division");
        jdbcTemplate.execute("DELETE FROM custom_registration_field");
        jdbcTemplate.execute("""
                UPDATE event_config
                SET name = 'F2 Live Competition',
                    description = 'Open-source self-hosted Functional Fitness competition',
                    location = NULL, start_date = NULL, end_date = NULL,
                    registration_open = TRUE, registration_start_date = NULL, registration_end_date = NULL,
                    waiver_text = NULL, scoring_system = 'LOW_POINT', high_point_table_json = NULL,
                    high_point_max = 100, high_point_step = 5,
                    tiebreak_strategy = 'COUNTBACK_THEN_LAST_WORKOUT',
                    auto_validate_scores = TRUE, require_athlete_confirmation = FALSE,
                    leaderboard_frozen = FALSE, frozen_after_event_number = NULL,
                    brand_primary_color = '#FF5722', brand_secondary_color = '#111827', logo_url = NULL
                WHERE id = 1
                """);
    }

    // =========================================================================
    // 1. HIGH-CONTENTION MIXED CONCURRENCY ON LIVE HEAT
    // =========================================================================

    /**
     * Stress test: 16 concurrent threads hammering updateLaneLive (4 STOMP + 4 REST),
     * timer pause/resume (2 threads), live GET reads (4 threads), and illegal assignLane/swapLanes
     * attempts (2 threads) simultaneously on the SAME running heat.
     * Verifies zero HTTP 500s, zero LazyInitializationExceptions, zero deadlocks, and zero lost reps.
     */
    @Test
    void mixedConcurrency_16ThreadsHammeringSameLiveHeat_no500NoDeadlockNoLostReps() throws Exception {
        long divId = createDivision("MixConcDiv", 1);
        long arenaId = createArena("MixConcArena", 8);
        long wId = createSimpleWorkout(divId, "MixConc AMRAP", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        for (int lane = 1; lane <= 8; lane++) {
            assignLane(heatId, lane, createParticipant(divId, "MixAth-" + lane), null);
        }
        postTimer(heatId, "start?countdownSeconds=0");

        int restRepsPerLane = 15;
        int stompRepsPerLane = 15;
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<StompSession> stompSessions = new ArrayList<>();
        AtomicInteger serverErrors = new AtomicInteger(0);
        AtomicInteger illegalMutationSucceeded = new AtomicInteger(0);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch writersDone = new CountDownLatch(8);

        try {
            for (int lane = 1; lane <= 4; lane++) {
                stompSessions.add(connectStomp(JUDGE_KEY, null));
            }

            List<Future<?>> tasks = new ArrayList<>();

            // 4 STOMP judge threads -> lanes 1..4
            for (int i = 0; i < 4; i++) {
                final int lane = i + 1;
                final StompSession sess = stompSessions.get(i);
                tasks.add(pool.submit(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        for (int r = 0; r < stompRepsPerLane; r++) {
                            sess.send("/app/heats/" + heatId + "/lanes/" + lane + "/update",
                                    new LiveLaneUpdateRequest(LaneLiveStatus.ACTIVE, 0, 1, 0,
                                            null, 1, null, null, null, null, null, null));
                            Thread.sleep(5);
                        }
                    } catch (Exception e) {
                        serverErrors.incrementAndGet();
                    } finally {
                        writersDone.countDown();
                    }
                }));
            }

            // 4 REST judge threads -> lanes 5..8
            for (int lane = 5; lane <= 8; lane++) {
                final int l = lane;
                tasks.add(pool.submit(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        for (int r = 0; r < restRepsPerLane; r++) {
                            HttpRequest req = HttpRequest.newBuilder()
                                    .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/lanes/" + l + "/live-update"))
                                    .header("X-API-Key", JUDGE_KEY)
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString("{\"repDelta\":1}"))
                                    .build();
                            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                            if (resp.statusCode() != 200) {
                                serverErrors.incrementAndGet();
                            }
                        }
                    } catch (Exception e) {
                        serverErrors.incrementAndGet();
                    } finally {
                        writersDone.countDown();
                    }
                }));
            }

            // 2 timer threads alternating pause/resume while live judging runs
            for (int t = 0; t < 2; t++) {
                final String action = (t == 0) ? "pause" : "resume";
                tasks.add(pool.submit(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        while (writersDone.getCount() > 0) {
                            HttpRequest req = HttpRequest.newBuilder()
                                    .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/timer/" + action))
                                    .header("X-API-Key", HEAD_JUDGE_KEY)
                                    .POST(HttpRequest.BodyPublishers.noBody())
                                    .build();
                            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                            if (resp.statusCode() >= 500) {
                                serverErrors.incrementAndGet();
                            }
                            Thread.sleep(15);
                        }
                    } catch (Exception e) {
                        serverErrors.incrementAndGet();
                    }
                }));
            }

            // 4 reader threads hammering GET /heats/{id}/live
            for (int r = 0; r < 4; r++) {
                tasks.add(pool.submit(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        while (writersDone.getCount() > 0) {
                            HttpRequest req = HttpRequest.newBuilder()
                                    .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/live"))
                                    .GET()
                                    .build();
                            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                            if (resp.statusCode() != 200) {
                                serverErrors.incrementAndGet();
                            }
                        }
                    } catch (Exception e) {
                        serverErrors.incrementAndGet();
                    }
                }));
            }

            // 2 threads attempting forbidden assignLane & swapLanes on the running heat
            tasks.add(pool.submit(() -> {
                try {
                    startGate.await(5, TimeUnit.SECONDS);
                    while (writersDone.getCount() > 0) {
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/api/v1/heats/swap-lanes"))
                                .header("X-API-Key", HEAD_JUDGE_KEY)
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"sourceHeatId\":" + heatId + ",\"sourceLaneNumber\":1,\"targetHeatId\":" + heatId + ",\"targetLaneNumber\":2}"))
                                .build();
                        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                        if (resp.statusCode() >= 500) serverErrors.incrementAndGet();
                        if (resp.statusCode() == 200) illegalMutationSucceeded.incrementAndGet();
                        Thread.sleep(15);
                    }
                } catch (Exception e) {
                    serverErrors.incrementAndGet();
                }
            }));
            tasks.add(pool.submit(() -> {
                try {
                    startGate.await(5, TimeUnit.SECONDS);
                    while (writersDone.getCount() > 0) {
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/lanes/1"))
                                .header("X-API-Key", HEAD_JUDGE_KEY)
                                .header("Content-Type", "application/json")
                                .PUT(HttpRequest.BodyPublishers.ofString("{}"))
                                .build();
                        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                        if (resp.statusCode() >= 500) serverErrors.incrementAndGet();
                        if (resp.statusCode() == 200) illegalMutationSucceeded.incrementAndGet();
                        Thread.sleep(15);
                    }
                } catch (Exception e) {
                    serverErrors.incrementAndGet();
                }
            }));

            startGate.countDown();
            for (Future<?> f : tasks) {
                f.get(30, TimeUnit.SECONDS);
            }

            // Wait for async STOMP frames to finish processing
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                JsonNode live = getJson("/api/v1/heats/" + heatId + "/live", ADMIN_KEY);
                boolean allReached = true;
                for (int lane = 1; lane <= 8; lane++) {
                    if (findLane(live, lane).get("currentReps").asInt() < stompRepsPerLane) {
                        allReached = false;
                        break;
                    }
                }
                if (allReached) break;
                Thread.sleep(80);
            }

            assertThat(serverErrors.get()).as("Zero HTTP 500s / deadlocks under 16-thread live heat contention").isZero();
            assertThat(illegalMutationSucceeded.get()).as("Zero assignLane/swapLanes may succeed on active heat").isZero();

            JsonNode finalHeat = getJson("/api/v1/heats/" + heatId + "/live", ADMIN_KEY);
            for (int lane = 1; lane <= 8; lane++) {
                assertThat(findLane(finalHeat, lane).get("currentReps").asInt())
                        .as("Lane %d must retain all %d reps", lane, restRepsPerLane)
                        .isEqualTo(restRepsPerLane);
            }
        } finally {
            pool.shutdownNow();
            for (StompSession s : stompSessions) {
                if (s.isConnected()) s.disconnect();
            }
        }
    }

    /**
     * BUG REPRODUCTION (CRITICAL DATA CORRUPTION): HeatService.swapLanes() does NOT lock the heat
     * or lanes (`findByHeatIdAndLaneNumber` without FOR UPDATE / stripe lock). Two concurrent
     * overlapping swaps `(1 <-> 2)` and `(2 <-> 3)` read the same initial state and overwrite each
     * other — silently ERASING one participant from the heat and DUPLICATING another into two lanes!
     */
    @Test
    void swapLanes_concurrentOverlappingSwaps_mustNotDropOrDuplicateParticipants() throws Exception {
        long divId = createDivision("SwapRaceDiv", 1);
        long arenaId = createArena("SwapRaceArena", 4);
        long wId = createSimpleWorkout(divId, "SwapRace WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Swap-P1");
        long p2 = createParticipant(divId, "Swap-P2");
        long p3 = createParticipant(divId, "Swap-P3");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 10; round++) {
                // Reset lanes 1=p1, 2=p2, 3=p3 via SQL for fast deterministic rounds
                jdbcTemplate.update("UPDATE heat_lane SET participant_id = ? WHERE heat_id = ? AND lane_number = 1", p1, heatId);
                jdbcTemplate.update("UPDATE heat_lane SET participant_id = ? WHERE heat_id = ? AND lane_number = 2", p2, heatId);
                jdbcTemplate.update("UPDATE heat_lane SET participant_id = ? WHERE heat_id = ? AND lane_number = 3", p3, heatId);

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Integer> f1 = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/heats/swap-lanes"))
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"sourceHeatId\":" + heatId + ",\"sourceLaneNumber\":1,\"targetHeatId\":" + heatId + ",\"targetLaneNumber\":2}"))
                            .build();
                    return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                });
                Future<Integer> f2 = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/heats/swap-lanes"))
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(
                                    "{\"sourceHeatId\":" + heatId + ",\"sourceLaneNumber\":2,\"targetHeatId\":" + heatId + ",\"targetLaneNumber\":3}"))
                            .build();
                    return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                });

                int c1 = f1.get(10, TimeUnit.SECONDS);
                int c2 = f2.get(10, TimeUnit.SECONDS);
                assertThat(c1).isLessThan(500);
                assertThat(c2).isLessThan(500);

                JsonNode after = getJson("/api/v1/heats/" + heatId, ADMIN_KEY);
                List<Long> assigned = new ArrayList<>();
                for (int lane = 1; lane <= 3; lane++) {
                    JsonNode pid = findLane(after, lane).get("participantId");
                    if (!pid.isNull()) assigned.add(pid.asLong());
                }
                assertThat(assigned)
                        .as("Round %d: concurrent overlapping swaps must preserve exact permutation of [p1, p2, p3] without dropping or duplicating participants", round)
                        .containsExactlyInAnyOrder(p1, p2, p3);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * BUG REPRODUCTION (CRITICAL CONCURRENCY): HeatService.assignLane() holds no lock and heat_lane
     * has no DB unique constraint on (heat_id, participant_id) or (heat_id, judge_id).
     * Concurrent assignLane calls placing the SAME participant or SAME judge on different lanes
     * bypass the service check and assign duplicates simultaneously!
     */
    @Test
    void assignLane_concurrentSameParticipantAndSameJudgeAcrossLanes_mustAllowAtMostOne() throws Exception {
        long divId = createDivision("AssignRaceDiv", 1);
        long arenaId = createArena("AssignRaceArena", 6);
        long wId = createSimpleWorkout(divId, "AssignRace WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Contested Athlete");
        long judge1 = createJudge("Contested", "Judge", "J-RACE", false, true);
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            // Race 6 threads assigning the SAME participant + SAME judge to lanes 1..6 simultaneously
            for (int round = 0; round < 5; round++) {
                jdbcTemplate.update("UPDATE heat_lane SET participant_id = NULL, judge_id = NULL WHERE heat_id = ?", heatId);

                CyclicBarrier barrier = new CyclicBarrier(6);
                List<Future<Integer>> futures = new ArrayList<>();
                for (int lane = 1; lane <= 6; lane++) {
                    final int l = lane;
                    futures.add(pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/lanes/" + l))
                                .header("X-API-Key", HEAD_JUDGE_KEY)
                                .header("Content-Type", "application/json")
                                .PUT(HttpRequest.BodyPublishers.ofString("{\"participantId\":" + p1 + ",\"judgeId\":" + judge1 + "}"))
                                .build();
                        return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                    }));
                }

                for (Future<Integer> f : futures) {
                    assertThat(f.get(10, TimeUnit.SECONDS)).isLessThan(500);
                }

                JsonNode after = getJson("/api/v1/heats/" + heatId, ADMIN_KEY);
                long participantCount = 0;
                long judgeCount = 0;
                for (JsonNode lane : after.get("lanes")) {
                    if (!lane.get("participantId").isNull() && lane.get("participantId").asLong() == p1) participantCount++;
                    if (!lane.get("judgeId").isNull() && lane.get("judgeId").asLong() == judge1) judgeCount++;
                }
                assertThat(participantCount)
                        .as("Round %d: participant %d must appear in at most 1 lane (found %d)", round, p1, participantCount)
                        .isEqualTo(1);
                assertThat(judgeCount)
                        .as("Round %d: judge %d must appear in at most 1 lane (found %d)", round, judge1, judgeCount)
                        .isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * BUG REPRODUCTION (CRITICAL RACE): HeatService.assignLane() does NOT acquire heatLocks or
     * Heat FOR UPDATE, yet calls heatRepository.saveAndFlush(heat). Racing assignLane against
     * controlTimer("start") clobbers the RUNNING heat back to SCHEDULED (wiping timerStartedAt)
     * or leaves an assigned participant in WAITING status on a RUNNING heat!
     */
    @Test
    void assignLane_racingWithTimerStart_mustNotClobberRunningTimerOrLeaveAssignedLaneWaiting() throws Exception {
        long divId = createDivision("AssignTimerRaceDiv", 1);
        long arenaId = createArena("AssignTimerRaceArena", 4);
        long wId = createSimpleWorkout(divId, "AT Race WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Race Ath 1");
        long p2 = createParticipant(divId, "Race Ath 2");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 15; round++) {
                jdbcTemplate.update("""
                        UPDATE heat SET status = 'SCHEDULED', timer_started_at = NULL, timer_paused_at = NULL,
                                        accumulated_paused_millis = 0, timer_stopped_at = NULL
                        WHERE id = ?
                        """, heatId);
                jdbcTemplate.update("UPDATE heat_lane SET participant_id = NULL, live_status = 'WAITING' WHERE heat_id = ?", heatId);
                jdbcTemplate.update("UPDATE heat_lane SET participant_id = ? WHERE heat_id = ? AND lane_number = 1", p1, heatId);

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Integer> startFuture = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/timer/start?countdownSeconds=0"))
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build();
                    return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                });
                Future<Integer> assignFuture = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/lanes/2"))
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString("{\"participantId\":" + p2 + "}"))
                            .build();
                    return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                });

                int startCode = startFuture.get(10, TimeUnit.SECONDS);
                int assignCode = assignFuture.get(10, TimeUnit.SECONDS);
                assertThat(startCode).isEqualTo(200);
                assertThat(assignCode).isLessThan(500);

                JsonNode after = getJson("/api/v1/heats/" + heatId, ADMIN_KEY);
                assertThat(after.get("timer").get("status").asText())
                        .as("Round %d: timer/start returned 200 so heat MUST be RUNNING, not clobbered back to SCHEDULED by concurrent assignLane!", round)
                        .isEqualTo("RUNNING");
                assertThat(after.get("timer").get("timerStartedAt").isNull())
                        .as("Round %d: timerStartedAt must not be wiped to null", round)
                        .isFalse();
                // If p2 succeeded in getting assigned before start, p2 MUST be ACTIVE on the RUNNING heat!
                if (!findLane(after, 2).get("participantId").isNull()) {
                    assertThat(findLane(after, 2).get("liveStatus").asText())
                            .as("Round %d: if lane 2 has participant on a RUNNING heat, it must be ACTIVE (not WAITING from post-start stale assignLane)", round)
                            .isEqualTo("ACTIVE");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * BUG REPRODUCTION (CRITICAL LOCK MISMATCH): LiveJudgingService uses laneLocks + HeatLane FOR UPDATE,
     * while HeatService.controlTimer("reset") uses heatLocks + Heat FOR UPDATE (modifying HeatLanes
     * without laneLocks). Racing updateLaneLive against controlTimer("reset") allows live reps to
     * survive AFTER reset onto a SCHEDULED heat (or causes DB deadlock / 500)!
     */
    @Test
    void liveJudging_racingWithTimerReset_mustLeaveZeroRepsAndWaitingOnScheduledHeatWithout500() throws Exception {
        long divId = createDivision("ResetRaceDiv", 1);
        long arenaId = createArena("ResetRaceArena", 2);
        long wId = createSimpleWorkout(divId, "ResetRace AMRAP", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long p1 = createParticipant(divId, "Reset Race Ath");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            for (int round = 0; round < 15; round++) {
                postTimer(heatId, "reset");
                postTimer(heatId, "start?countdownSeconds=0");

                CyclicBarrier barrier = new CyclicBarrier(5);
                AtomicInteger serverErrors = new AtomicInteger(0);
                List<Future<Integer>> liveFutures = new ArrayList<>();
                for (int t = 0; t < 4; t++) {
                    liveFutures.add(pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/lanes/1/live-update"))
                                .header("X-API-Key", JUDGE_KEY)
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString("{\"repDelta\":10}"))
                                .build();
                        int code = http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                        if (code >= 500) serverErrors.incrementAndGet();
                        return code;
                    }));
                }
                Future<Integer> resetFuture = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/timer/reset"))
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build();
                    int code = http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                    if (code >= 500) serverErrors.incrementAndGet();
                    return code;
                });

                assertThat(resetFuture.get(10, TimeUnit.SECONDS)).isEqualTo(200);
                for (Future<Integer> f : liveFutures) {
                    f.get(10, TimeUnit.SECONDS);
                }
                assertThat(serverErrors.get())
                        .as("Round %d: racing updateLaneLive with timer/reset must NOT cause HTTP 500 or DB deadlock", round)
                        .isZero();

                JsonNode after = getJson("/api/v1/heats/" + heatId, ADMIN_KEY);
                assertThat(after.get("timer").get("status").asText()).isEqualTo("SCHEDULED");
                JsonNode lane1 = findLane(after, 1);
                assertThat(lane1.get("currentReps").asInt())
                        .as("Round %d: SCHEDULED heat after reset must have 0 reps (stale updateLaneLive leaked %d reps!)",
                                round, lane1.get("currentReps").asInt())
                        .isEqualTo(0);
                assertThat(lane1.get("liveStatus").asText())
                        .as("Round %d: SCHEDULED heat after reset must have WAITING status", round)
                        .isEqualTo("WAITING");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // 2. BROADCAST OVERLAY PRIVACY, SCENES & EDGE CASES
    // =========================================================================

    /**
     * BUG REPRODUCTION (HIGH PRIVACY LEAK): Public GET /api/v1/broadcast/overlay leaks DRAFT and
     * future-releaseAt (unannounced) workouts in upcomingHeats / activeHeat / finishedHeats!
     */
    @Test
    void broadcastOverlay_mustNotLeakDraftOrFutureReleaseWorkouts() throws Exception {
        long divId = createDivision("SecretOverlayDiv", 1);
        long arenaId = createArena("SecretOverlayArena", 4);
        long p1 = createParticipant(divId, "Secret Athlete");

        long draftWodId = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "SECRET DRAFT FINAL",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "description": "Top secret pegboard + heavy thruster ladder",
                  "status": "DRAFT",
                  "blocks": [{"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"S1","scoreType":"TIME"}]
                }
                """.formatted(divId)).get("id").asLong();

        String futureRelease = Instant.now().plus(2, ChronoUnit.HOURS).toString();
        long futureWodId = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "UNRELEASED SURPRISE WOD",
                  "eventNumber": 2,
                  "divisionId": %d,
                  "description": "Embargoed until 18:00",
                  "status": "PUBLISHED",
                  "releaseAt": "%s",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreLabel":"S2","scoreType":"REPS"}]
                }
                """.formatted(divId, futureRelease)).get("id").asLong();

        long draftHeatId = createHeat(draftWodId, arenaId, 1, "2026-12-01T15:00:00", 15, 0).get("id").asLong();
        long futureHeatId = createHeat(futureWodId, arenaId, 1, "2026-12-01T16:00:00", 15, 0).get("id").asLong();
        assignLane(draftHeatId, 1, p1, null);
        assignLane(futureHeatId, 1, p1, null);

        JsonNode overlay = getJson("/api/v1/broadcast/overlay", null);
        assertThat(overlay.get("upcomingHeats"))
                .as("Public broadcast overlay upcomingHeats must NOT leak DRAFT or future-releaseAt workouts")
                .isEmpty();
        assertThat(overlay.get("activeHeat").isNull())
                .as("Public broadcast overlay activeHeat must NOT leak DRAFT or future-releaseAt workouts")
                .isTrue();
    }

    /**
     * BUG REPRODUCTION (HIGH PRIVACY LEAK): Public GET /api/v1/heats, GET /api/v1/heats/{id},
     * GET /api/v1/speaker/heat/{id}, and GET /api/v1/heats/export-csv ALL leak DRAFT and
     * future-releaseAt (unannounced) workouts and descriptions to unauthenticated callers!
     */
    @Test
    void publicHeatsSpeakerAndCsv_mustNotLeakDraftOrFutureReleaseWorkouts() throws Exception {
        long divId = createDivision("SecretWodDiv", 1);
        long arenaId = createArena("SecretWodArena", 4);
        long p1 = createParticipant(divId, "Secret Athlete");

        long draftWodId = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "SECRET DRAFT FINAL",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "description": "Top secret pegboard + heavy thruster ladder",
                  "status": "DRAFT",
                  "blocks": [{"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"S1","scoreType":"TIME"}]
                }
                """.formatted(divId)).get("id").asLong();

        String futureRelease = Instant.now().plus(2, ChronoUnit.HOURS).toString();
        long futureWodId = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "UNRELEASED SURPRISE WOD",
                  "eventNumber": 2,
                  "divisionId": %d,
                  "description": "Embargoed until 18:00",
                  "status": "PUBLISHED",
                  "releaseAt": "%s",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreLabel":"S2","scoreType":"REPS"}]
                }
                """.formatted(divId, futureRelease)).get("id").asLong();

        long draftHeatId = createHeat(draftWodId, arenaId, 1, "2026-12-01T15:00:00", 15, 0).get("id").asLong();
        long futureHeatId = createHeat(futureWodId, arenaId, 1, "2026-12-01T16:00:00", 15, 0).get("id").asLong();
        assignLane(draftHeatId, 1, p1, null);
        assignLane(futureHeatId, 1, p1, null);

        // Public GET /api/v1/heats must NOT expose DRAFT or future-releaseAt heats!
        JsonNode publicHeats = getJson("/api/v1/heats", null);
        assertThat(publicHeats)
                .as("Public GET /api/v1/heats must NOT leak DRAFT or future-releaseAt workout heats")
                .isEmpty();

        // Public GET /api/v1/heats/{draftHeatId} must return 4xx, NOT 200 with DRAFT workout name!
        mockMvc.perform(get("/api/v1/heats/{id}", draftHeatId))
                .andExpect(status().is4xxClientError());

        // Public GET /api/v1/speaker/heat/{draftHeatId} must NOT leak DRAFT workout description!
        mockMvc.perform(get("/api/v1/speaker/heat/{id}", draftHeatId))
                .andExpect(status().is4xxClientError());

        // Public GET /api/v1/heats/export-csv must NOT contain SECRET DRAFT FINAL or UNRELEASED SURPRISE WOD!
        String heatSheetCsv = mockMvc.perform(get("/api/v1/heats/export-csv"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(heatSheetCsv)
                .as("Public heat-sheet CSV export must NOT leak DRAFT or future-releaseAt workouts")
                .doesNotContain("SECRET DRAFT FINAL")
                .doesNotContain("UNRELEASED SURPRISE WOD");
    }

    /**
     * BUG REPRODUCTION: BroadcastService.buildOverlayPayload() returns an INACTIVE slide
     * (`active = false`) as `activeSlide` if activeSlideId points to it (either set directly
     * via updateState or deactivated later)!
     */
    @Test
    void broadcastOverlay_deactivatedSlide_mustNotBeReturnedAsActiveSlide() throws Exception {
        long activeSlideId = createSlide("Active Sponsor", "SPONSOR", true, 1);
        long deactivatedSlideId = createSlide("Expired Sponsor", "SPONSOR", true, 2);

        // Select slide 2 as activeSlideId
        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"activeScene\":\"SPONSOR_SLIDE\",\"activeSlideId\":" + deactivatedSlideId + "}"))
                .andExpect(status().isOk());

        // Deactivate slide 2
        mockMvc.perform(put("/api/v1/broadcast/slides/{id}", deactivatedSlideId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Expired Sponsor\",\"slideType\":\"SPONSOR\",\"active\":false,\"displayOrder\":2}"))
                .andExpect(status().isOk());

        JsonNode overlay = getJson("/api/v1/broadcast/overlay", null);
        assertThat(overlay.get("activeSlides")).hasSize(1);
        JsonNode activeSlide = overlay.get("activeSlide");
        if (!activeSlide.isNull()) {
            assertThat(activeSlide.get("active").asBoolean())
                    .as("Broadcast overlay activeSlide must NEVER display a deactivated (active=false) slide")
                    .isTrue();
            assertThat(activeSlide.get("id").asLong()).isEqualTo(activeSlideId);
        }
    }

    /**
     * BUG REPRODUCTION: LeaderboardService.getDivisionLeaders() (used by BroadcastOverlayPayload
     * `divisionLeaders` in the DIVISION_LEADERS scene) picks an arbitrary alphabetical athlete as
     * the Division Leader when 0 scores exist (or all workouts are frozen), AND even names a
     * DISQUALIFIED participant as the Division Leader when no active athletes exist!
     */
    @Test
    void broadcastOverlay_divisionLeaders_mustNotNameFalseLeaderWhenZeroScoresOrOnlyDisqualified() throws Exception {
        long zeroScoreDiv = createDivision("ZeroScoreBcastDiv", 1);
        createParticipant(zeroScoreDiv, "Aaron Alphabetical");
        createParticipant(zeroScoreDiv, "Zoe Last");

        long dqOnlyDiv = createDivision("DqOnlyDiv", 1);
        long dqWod = createSimpleWorkout(dqOnlyDiv, "DQ WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long dqAthlete = createParticipant(dqOnlyDiv, "Disqualified Cheater");
        mockMvc.perform(patch("/api/v1/participants/{id}", dqAthlete)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"DISQUALIFIED\"}"))
                .andExpect(status().isOk());

        JsonNode overlay = getJson("/api/v1/broadcast/overlay", null);
        JsonNode leaders = overlay.get("divisionLeaders");
        assertThat(leaders).hasSize(2);

        for (JsonNode summary : leaders) {
            if (summary.get("divisionId").asLong() == zeroScoreDiv) {
                assertThat(summary.get("leaderParticipantId").isNull())
                        .as("Division with 0 scored workouts must NOT display an arbitrary alphabetical athlete as Division Leader")
                        .isTrue();
            }
            if (summary.get("divisionId").asLong() == dqOnlyDiv) {
                assertThat(summary.get("leaderParticipantId").isNull())
                        .as("DISQUALIFIED participant must NEVER be displayed as Division Leader on broadcast")
                        .isTrue();
            }
        }
    }

    /**
     * Positive privacy & scene verification: Broadcast overlay respects scoresRevealed=false,
     * leaderboardFrozen=true, masks judgeCode, never exposes confirmationPin/checkInCode,
     * and handles ties/cuts/DQ cleanly in TOP_10_LEADERBOARD.
     */
    @Test
    void broadcastOverlay_publicPrivacyAndLeaderboardFrozenTop10Integrity() throws Exception {
        long divId = createDivision("PrivDiv", 1);
        long arenaId = createArena("PrivArena", 4);
        long judgeId = createJudge("Secret", "Judge", "J-SECRET-99", false, true);

        JsonNode w1 = createWorkoutJson(divId, "Public WOD 1", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long w1Id = w1.get("id").asLong();
        long b1Id = w1.get("blocks").get(0).get("id").asLong();

        JsonNode w2 = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Hidden Scores WOD 2",
                  "eventNumber": 2,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "scoresRevealed": false,
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreLabel":"E2","scoreType":"REPS"}]
                }
                """.formatted(divId));
        long b2Id = w2.get("blocks").get(0).get("id").asLong();

        long p1 = createParticipant(divId, "Ath Alpha");
        long p2 = createParticipant(divId, "Ath Beta");
        long p3 = createParticipant(divId, "Ath Gamma");
        submitRepsScore(p1, b1Id, 200);
        submitRepsScore(p2, b1Id, 200); // tied #1 with p1
        submitRepsScore(p3, b1Id, 100);
        submitRepsScore(p3, b2Id, 999); // unrevealed WOD 2 score must stay hidden!

        long heatId = createHeat(w1Id, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, judgeId);

        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"activeScene\":\"TOP_10_LEADERBOARD\",\"activeHeatId\":" + heatId + ",\"activeDivisionId\":" + divId + "}"))
                .andExpect(status().isOk());

        String rawJson = mockMvc.perform(get("/api/v1/broadcast/overlay"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // Must NEVER contain judgeCode, confirmationPin, checkInCode, or unrevealed WOD 2
        assertThat(rawJson).doesNotContain("J-SECRET-99");
        assertThat(rawJson).doesNotContain("confirmationPin");
        assertThat(rawJson).doesNotContain("checkInCode");
        assertThat(rawJson).doesNotContain("Hidden Scores WOD 2");

        JsonNode overlay = objectMapper.readTree(rawJson);
        assertThat(overlay.get("activeHeat").get("lanes").get(0).get("judgeCode").isNull()).isTrue();
        assertThat(overlay.get("top10Leaderboard").get("columns")).hasSize(1);
        assertThat(overlay.get("top10Leaderboard").get("standings").get(0).get("tied").asBoolean()).isTrue();
        assertThat(overlay.get("top10Leaderboard").get("standings").get(1).get("overallRank").asInt()).isEqualTo(1);

        // Now freeze leaderboard after event 0 -> top10Leaderboard columns become empty & frozen=true
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\":true,\"frozenAfterEventNumber\":0}"))
                .andExpect(status().isOk());

        JsonNode frozenOverlay = getJson("/api/v1/broadcast/overlay", null);
        assertThat(frozenOverlay.get("top10Leaderboard").get("frozen").asBoolean()).isTrue();
        assertThat(frozenOverlay.get("top10Leaderboard").get("columns")).isEmpty();
    }

    @Test
    void broadcast_concurrentUpdateStateFrom12Threads_no500AndCleanFinalState() throws Exception {
        long divId = createDivision("ConcBcastDiv", 1);
        long arenaId = createArena("ConcBcastArena", 4);
        long wId = createSimpleWorkout(divId, "ConcBcast WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        long slideId = createSlide("Conc Sponsor", "SPONSOR", true, 1);

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(12);
        BroadcastScene[] scenes = BroadcastScene.values();
        AtomicInteger serverErrors = new AtomicInteger(0);
        try {
            CyclicBarrier barrier = new CyclicBarrier(12);
            List<Future<Integer>> futures = new ArrayList<>();
            for (int t = 0; t < 12; t++) {
                final BroadcastScene scene = scenes[t % scenes.length];
                final int idx = t;
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    String body = """
                            {"activeScene":"%s","activeHeatId":%d,"activeDivisionId":%d,"activeSlideId":%d,"tickerText":"T-%d"}
                            """.formatted(scene.name(), heatId, divId, slideId, idx);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/broadcast/state"))
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    int code = http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                    if (code >= 500) serverErrors.incrementAndGet();
                    return code;
                }));
            }
            for (Future<Integer> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
            assertThat(serverErrors.get()).as("Concurrent PUT /broadcast/state must never fail with 500").isZero();
            mockMvc.perform(get("/api/v1/broadcast/overlay")).andExpect(status().isOk());
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // 3. HEAT GENERATION & SCHEDULING CORNER CASES
    // =========================================================================

    /**
     * BUG REPRODUCTION (CRITICAL CONCURRENCY): HeatService.generateHeats() holds NO lock on Workout,
     * and reads `alreadyScheduledIds` (line 208) BEFORE `orderParticipants()` and `baseHeatNumber`
     * (line 230) AFTER `orderParticipants()` under READ_COMMITTED! Two concurrent `generateHeats`
     * requests for the same workout BOTH return 201 Created — creating Heat 1-2 AND Heat 3-4
     * (bypassing V5 uq_heat_workout_number) and DUPLICATING every participant in the same workout!
     */
    @Test
    void generateHeats_concurrentRaceForSameWorkout_no500AndNoDuplicateParticipants() throws Exception {
        long divId = createDivision("GenRaceDiv", 1);
        long arenaId = createArena("GenRaceArena", 4);
        long wId = createSimpleWorkout(divId, "GenRace WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        List<Long> pIds = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            pIds.add(createParticipant(divId, "GenAth-" + i));
        }

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            for (int round = 0; round < 5; round++) {
                jdbcTemplate.execute("DELETE FROM heat_lane");
                jdbcTemplate.execute("DELETE FROM heat");

                CyclicBarrier barrier = new CyclicBarrier(6);
                List<Future<Integer>> futures = new ArrayList<>();
                for (int t = 0; t < 6; t++) {
                    futures.add(pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        String body = """
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "firstHeatStartTime": "2026-12-01T09:00:00",
                                  "seedingStrategy": "LEADERBOARD_ASC",
                                  "replaceExisting": false
                                }
                                """.formatted(wId, arenaId);
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/api/v1/heats/generate"))
                                .header("X-API-Key", ADMIN_KEY)
                                .header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build();
                        return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                    }));
                }

                int createdCount = 0;
                int serverErrorCount = 0;
                for (Future<Integer> f : futures) {
                    int code = f.get(15, TimeUnit.SECONDS);
                    if (code == 201) createdCount++;
                    if (code >= 500) serverErrorCount++;
                }
                assertThat(serverErrorCount).as("Round %d: concurrent generateHeats must not return HTTP 500", round).isZero();
                assertThat(createdCount)
                        .as("Round %d: at most ONE concurrent generateHeats may succeed for the same workout", round)
                        .isEqualTo(1);

                JsonNode heats = getJson("/api/v1/heats?workoutId=" + wId, ADMIN_KEY);
                List<Long> allAssigned = new ArrayList<>();
                for (JsonNode h : heats) {
                    allAssigned.addAll(extractLaneParticipants(h).values());
                }
                assertThat(allAssigned)
                        .as("Round %d: every participant must appear exactly once (no duplicates across heats)", round)
                        .containsExactlyInAnyOrderElementsOf(pIds);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * BUG REPRODUCTION (HIGH CONCURRENCY): Concurrent generateHeats(autoAssignJudges=true) for two
     * DIFFERENT workouts running at the exact same scheduled time on Arena A and Arena B reads
     * findAllWithScheduledTimeAndLanes() without synchronization, double-booking the EXACT SAME
     * judges on both arenas simultaneously!
     */
    @Test
    void generateHeats_concurrentAutoAssignJudgesAcrossTwoArenasAtSameTime_mustNotDoubleBookJudges() throws Exception {
        long divA = createDivision("ConcJudgeDivA", 1);
        long divB = createDivision("ConcJudgeDivB", 1);
        long arenaA = createArena("ConcJudgeFloorA", 2);
        long arenaB = createArena("ConcJudgeFloorB", 2);
        long wA = createSimpleWorkout(divA, "CJ WOD A", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long wB = createSimpleWorkout(divB, "CJ WOD B", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);

        createParticipant(divA, "A1");
        createParticipant(divA, "A2");
        createParticipant(divB, "B1");
        createParticipant(divB, "B2");

        createJudge("J1", "Alpha", "CJ-1", false, true);
        createJudge("J2", "Beta", "CJ-2", false, true);
        createJudge("J3", "Gamma", "CJ-3", false, true);
        createJudge("J4", "Delta", "CJ-4", false, true);

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 5; round++) {
                jdbcTemplate.execute("DELETE FROM heat_lane");
                jdbcTemplate.execute("DELETE FROM heat");

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Integer> fA = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    String body = """
                            {"workoutId":%d,"arenaId":%d,"firstHeatStartTime":"2026-12-01T09:00:00","durationMinutes":15,"autoAssignJudges":true}
                            """.formatted(wA, arenaA);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/heats/generate"))
                            .header("X-API-Key", ADMIN_KEY)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                });
                Future<Integer> fB = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    String body = """
                            {"workoutId":%d,"arenaId":%d,"firstHeatStartTime":"2026-12-01T09:00:00","durationMinutes":15,"autoAssignJudges":true}
                            """.formatted(wB, arenaB);
                    HttpRequest req = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/api/v1/heats/generate"))
                            .header("X-API-Key", ADMIN_KEY)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                });

                assertThat(fA.get(10, TimeUnit.SECONDS)).isEqualTo(201);
                assertThat(fB.get(10, TimeUnit.SECONDS)).isEqualTo(201);

                Set<Long> judgesA = extractJudgeIds(getJson("/api/v1/heats?workoutId=" + wA, ADMIN_KEY).get(0));
                Set<Long> judgesB = extractJudgeIds(getJson("/api/v1/heats?workoutId=" + wB, ADMIN_KEY).get(0));
                assertThat(Collections.disjoint(judgesA, judgesB))
                        .as("Round %d: concurrent generateHeats on Floor A (%s) and Floor B (%s) at 09:00 must NOT double-book judges",
                                round, judgesA, judgesB)
                        .isTrue();
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void generateHeats_singleLaneArena_frozenLeaderboardAscSeeding_andNullStartTimeShift() throws Exception {
        long divId = createDivision("EdgeSeedDiv", 1);
        long singleLaneArena = createArena("OneLaneArena", 1);
        JsonNode w1 = createWorkoutJson(divId, "W1", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long w1Id = w1.get("id").asLong();
        long b1Id = w1.get("blocks").get(0).get("id").asLong();
        long w2Id = createSimpleWorkout(divId, "W2", 2, WorkoutBlockType.FOR_TIME, ScoreType.TIME);

        long p1 = createParticipant(divId, "Leader");
        long p2 = createParticipant(divId, "Second");
        long p3 = createParticipant(divId, "CutThird");
        submitRepsScore(p1, b1Id, 300);
        submitRepsScore(p2, b1Id, 200);
        submitRepsScore(p3, b1Id, 100);

        // Apply cut top 2, then freeze public leaderboard after event 0
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\": 2}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\": true, \"frozenAfterEventNumber\": 0}"))
                .andExpect(status().isOk());

        // Generate heats on 1-lane arena with LEADERBOARD_ASC -> uses live staff standings despite public freeze
        JsonNode heats = postJson("/api/v1/heats/generate", ADMIN_KEY, """
                {
                  "workoutId": %d,
                  "arenaId": %d,
                  "firstHeatStartTime": "2026-12-01T14:00:00",
                  "seedingStrategy": "LEADERBOARD_ASC",
                  "centerLaneSeeding": true
                }
                """.formatted(w2Id, singleLaneArena));
        assertThat(heats).hasSize(2);
        // Heat 1 = #2 (p2), Heat 2 (Final) = #1 (p1), p3 excluded
        assertThat(extractLaneParticipants(heats.get(0)).get(1)).isEqualTo(p2);
        assertThat(extractLaneParticipants(heats.get(1)).get(1)).isEqualTo(p1);

        // Also test shiftSchedule on a heat with NULL scheduledStartTime -> must succeed cleanly without NPE
        long unscheduledHeat = postJson("/api/v1/heats", ADMIN_KEY, """
                {"workoutId":%d,"arenaId":%d,"heatNumber":99,"durationMinutes":10,"countdownSeconds":5}
                """.formatted(w1Id, singleLaneArena)).get("id").asLong();

        mockMvc.perform(post("/api/v1/heats/shift-schedule")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"heatIds\":[" + unscheduledHeat + "],\"shiftMinutes\":15}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].scheduledStartTime").value(nullValue()));
    }

    /**
     * BUG REPRODUCTION (HIGH): HeatService.update(id, req) silently ignores req.workoutId(),
     * accepting nonexistent workoutId=999999 and cross-division workoutId with 200 OK!
     */
    @Test
    void updateHeat_changingToCrossDivisionOrNonExistentWorkout_mustRejectWith4xx() throws Exception {
        long divA = createDivision("UpdHeatDivA", 1);
        long divB = createDivision("UpdHeatDivB", 1);
        long arenaId = createArena("UpdHeatArena", 4);
        long wA = createSimpleWorkout(divA, "WOD A", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long wB = createSimpleWorkout(divB, "WOD B", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long pA = createParticipant(divA, "Ath A");

        long heatId = createHeat(wA, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, pA, null);

        // Updating heat to a workout from a DIFFERENT division while participant from divA is assigned -> MUST reject!
        mockMvc.perform(put("/api/v1/heats/{id}", heatId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "heatNumber": 1,
                                  "scheduledStartTime": "2026-12-01T09:00:00",
                                  "durationMinutes": 15,
                                  "countdownSeconds": 0
                                }
                                """.formatted(wB, arenaId)))
                .andExpect(status().is4xxClientError());

        // Nonexistent workoutId -> MUST reject!
        mockMvc.perform(put("/api/v1/heats/{id}", heatId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": 999999,
                                  "arenaId": %d,
                                  "heatNumber": 1,
                                  "scheduledStartTime": "2026-12-01T09:00:00",
                                  "durationMinutes": 15,
                                  "countdownSeconds": 0
                                }
                                """.formatted(arenaId)))
                .andExpect(status().is4xxClientError());
    }

    /**
     * BUG REPRODUCTION (HIGH): HeatService.update(id, req) permits mutating countdownSeconds on a
     * COMPLETED or RUNNING heat, directly corrupting official elapsedMillis (even making it negative!).
     */
    @Test
    void updateHeat_mutatingCountdownOnCompletedHeat_mustRejectWith4xx() throws Exception {
        long divId = createDivision("UpdCompDiv", 1);
        long arenaId = createArena("UpdCompArena", 4);
        long wId = createSimpleWorkout(divId, "UpdComp WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        postTimer(heatId, "start?countdownSeconds=0");
        Thread.sleep(100);
        postTimer(heatId, "stop");
        JsonNode completed = postTimer(heatId, "complete");
        long officialElapsed = completed.get("timer").get("elapsedMillis").asLong();
        assertThat(officialElapsed).isGreaterThan(0L);

        mockMvc.perform(put("/api/v1/heats/{id}", heatId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "heatNumber": 1,
                                  "scheduledStartTime": "2026-12-01T09:00:00",
                                  "durationMinutes": 15,
                                  "countdownSeconds": 120
                                }
                                """.formatted(wId, arenaId)))
                .andExpect(status().is4xxClientError());
    }

    /**
     * BUG REPRODUCTION: HeatService.create(), update(), and generateHeats() allow scheduling heats
     * on an INACTIVE arena (`active = false`).
     */
    @Test
    void heatCreateAndGenerate_onInactiveArena_mustRejectWith4xx() throws Exception {
        long divId = createDivision("InactiveArenaDiv", 1);
        long inactiveArena = postJson("/api/v1/arenas", ADMIN_KEY, """
                {"name":"Closed Floor","laneCount":4,"active":false}
                """).get("id").asLong();
        long wId = createSimpleWorkout(divId, "Closed WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        createParticipant(divId, "Ath 1");

        mockMvc.perform(post("/api/v1/heats")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"workoutId":%d,"arenaId":%d,"heatNumber":1,"scheduledStartTime":"2026-12-01T09:00:00"}
                                """.formatted(wId, inactiveArena)))
                .andExpect(status().is4xxClientError());

        mockMvc.perform(post("/api/v1/heats/generate")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"workoutId":%d,"arenaId":%d,"firstHeatStartTime":"2026-12-01T09:00:00"}
                                """.formatted(wId, inactiveArena)))
                .andExpect(status().is4xxClientError());
    }

    /**
     * BUG REPRODUCTION: HeatService.assignLane() allows assigning DISQUALIFIED, WITHDRAWN,
     * WAITLISTED, PENDING, and CUT participants to a heat lane (unlike generateHeats)!
     */
    @Test
    void assignLane_ineligibleParticipants_disqualifiedWithdrawnWaitlistedPendingOrCut_mustRejectWith4xx() throws Exception {
        long divId = createDivision("IneligLaneDiv", 1);
        long arenaId = createArena("IneligLaneArena", 6);
        long w2Id = createSimpleWorkout(divId, "Final Event 2", 2, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long heatId = createHeat(w2Id, arenaId, 1, "2026-12-01T15:00:00", 15, 0).get("id").asLong();

        long dq = createParticipant(divId, "DQ Ath");
        long wd = createParticipant(divId, "WD Ath");
        long wl = createParticipant(divId, "WL Ath");
        long pending = createParticipant(divId, "Pending Ath");
        long cut = createParticipant(divId, "Cut Ath");

        patchParticipant(dq, "{\"status\":\"DISQUALIFIED\"}");
        patchParticipant(wd, "{\"status\":\"WITHDRAWN\"}");
        patchParticipant(wl, "{\"status\":\"WAITLISTED\"}");
        patchParticipant(pending, "{\"status\":\"PENDING\"}");
        patchParticipant(cut, "{\"status\":\"APPROVED\",\"cutAfterEventNumber\":1}");

        long[] ineligible = {dq, wd, wl, pending, cut};
        for (int i = 0; i < ineligible.length; i++) {
            mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/{lane}", heatId, i + 1)
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"participantId\":" + ineligible[i] + "}"))
                    .andExpect(status().is4xxClientError());
        }
    }

    /**
     * BUG REPRODUCTION: HeatService.shiftSchedule() lacks bounds validation on shiftMinutes,
     * allowing Integer.MIN_VALUE to corrupt scheduledStartTime into BC year -2057 (or fail DB/ISO parsing)!
     */
    @Test
    void shiftSchedule_extremeOverflowMinutes_mustRejectWith400InsteadOfCorruptingDateToBcYear() throws Exception {
        long divId = createDivision("HugeShiftDiv", 1);
        long arenaId = createArena("HugeShiftArena", 2);
        long wId = createSimpleWorkout(divId, "HugeShift WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        mockMvc.perform(post("/api/v1/heats/shift-schedule")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"heatIds\":[" + heatId + "],\"shiftMinutes\":" + Integer.MIN_VALUE + "}"))
                .andExpect(status().isBadRequest());
    }

    /**
     * BUG REPRODUCTION: CsvService.exportHeatSheetCsv(workoutId, arenaId) still uses if/else-if,
     * ignoring arenaId whenever workoutId is also supplied!
     */
    @Test
    void exportHeatSheetCsv_combinedWorkoutIdAndArenaId_mustFilterByBoth() throws Exception {
        long divId = createDivision("CsvHeatFilterDiv", 1);
        long arena1 = createArena("CSV Arena Alpha", 2);
        long arena2 = createArena("CSV Arena Beta", 2);
        long wId = createSimpleWorkout(divId, "CSV Heat WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        createHeat(wId, arena1, 1, "2026-12-01T09:00:00", 15, 0);
        createHeat(wId, arena2, 2, "2026-12-01T09:00:00", 15, 0);

        String csv = mockMvc.perform(get("/api/v1/heats/export-csv?workoutId=" + wId + "&arenaId=" + arena2)
                        .header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(csv).contains("CSV Arena Beta");
        assertThat(csv)
                .as("exportHeatSheetCsv with both workoutId and arenaId must NOT include heats from other arenas")
                .doesNotContain("CSV Arena Alpha");
    }

    // =========================================================================
    // 4. TIMER, LIVE JUDGING, ANNOUNCEMENTS & JUDGE NOTES CORNER CASES
    // =========================================================================

    @Test
    void timer_startPauseResetStart_doesNotLeakAccumulatedPauseOrStoppedAt() throws Exception {
        long divId = createDivision("ResetCleanDiv", 1);
        long arenaId = createArena("ResetCleanArena", 2);
        long wId = createSimpleWorkout(divId, "RC WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "RC Ath");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);

        postTimer(heatId, "start?countdownSeconds=0");
        Thread.sleep(100);
        postTimer(heatId, "pause");
        Thread.sleep(250);
        postTimer(heatId, "resume");
        postTimer(heatId, "stop");

        JsonNode reset = postTimer(heatId, "reset");
        assertThat(reset.get("timer").get("accumulatedPausedMillis").asLong()).isZero();
        assertThat(reset.get("timer").get("timerStoppedAt").isNull()).isTrue();
        assertThat(reset.get("timer").get("timerPausedAt").isNull()).isTrue();
        assertThat(reset.get("timer").get("timerStartedAt").isNull()).isTrue();

        JsonNode restarted = postTimer(heatId, "start?countdownSeconds=0");
        assertThat(restarted.get("timer").get("status").asText()).isEqualTo("RUNNING");
        assertThat(restarted.get("timer").get("accumulatedPausedMillis").asLong()).isZero();
        assertThat(restarted.get("timer").get("timerStoppedAt").isNull()).isTrue();
        assertThat(restarted.get("timer").get("elapsedMillis").asLong()).isBetween(0L, 500L);
    }

    /**
     * BUG REPRODUCTION: POST /api/v1/heats/{id}/timer/start?countdownSeconds=-10 silently clamps
     * negative countdownSeconds to 0 instead of returning 400 Bad Request (inconsistent with @Min(0) in DTOs).
     */
    @Test
    void timer_negativeCountdownQueryParam_mustReturn400() throws Exception {
        long divId = createDivision("NegCdDiv", 1);
        long arenaId = createArena("NegCdArena", 2);
        long wId = createSimpleWorkout(divId, "NegCD WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long h1 = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 10).get("id").asLong();

        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=-10", h1)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isBadRequest());
    }

    /**
     * BUG REPRODUCTION (HIGH): Stopping or completing a heat during COUNTDOWN permanently freezes
     * NEGATIVE elapsedMillis (e.g., -29000ms) on a FINISHED/COMPLETED heat!
     */
    @Test
    void timer_completeDuringCountdown_mustNotFreezeNegativeElapsedMillis() throws Exception {
        long divId = createDivision("CdStopDiv", 1);
        long arenaId = createArena("CdStopArena", 2);
        long wId = createSimpleWorkout(divId, "CD Stop WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long h2 = createHeat(wId, arenaId, 1, "2026-12-01T09:20:00", 15, 30).get("id").asLong();

        postTimer(h2, "start?countdownSeconds=30");
        MvcResult completeRes = mockMvc.perform(post("/api/v1/heats/{id}/timer/complete", h2)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andReturn();
        if (completeRes.getResponse().getStatus() == 200) {
            JsonNode completed = objectMapper.readTree(completeRes.getResponse().getContentAsString());
            assertThat(completed.get("timer").get("elapsedMillis").asLong())
                    .as("COMPLETED heat must NEVER have negative elapsedMillis (got %d ms)",
                            completed.get("timer").get("elapsedMillis").asLong())
                    .isGreaterThanOrEqualTo(0L);
        } else {
            assertThat(completeRes.getResponse().getStatus()).isIn(400, 409);
        }
    }

    /**
     * BUG REPRODUCTION: HeatService.controlTimer("reset") has NO guard against COMPLETED heats
     * (even when official Scores are already linked to the heat's lanes!), allowing wiping a
     * finalized heat back to SCHEDULED with 0 reps!
     */
    @Test
    void timer_resetOnCompletedHeat_mustBeRejectedWith409() throws Exception {
        long divId = createDivision("ResetCompDiv", 1);
        long arenaId = createArena("ResetCompArena", 2);
        JsonNode w = createWorkoutJson(divId, "RC Final", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long wId = w.get("id").asLong();
        long bId = w.get("blocks").get(0).get("id").asLong();
        long p1 = createParticipant(divId, "Completed Ath");

        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        JsonNode assigned = assignLane(heatId, 1, p1, null);
        long laneId = findLane(assigned, 1).get("id").asLong();

        postTimer(heatId, "start?countdownSeconds=0");
        pushLiveUpdate(heatId, 1, "{\"liveStatus\":\"FINISHED\",\"finishTimeSeconds\":210}");
        postTimer(heatId, "stop");
        postTimer(heatId, "complete");

        // Finalize official score referencing laneId
        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId":%d,"workoutBlockId":%d,"heatLaneId":%d,"outcome":"COMPLETED","timeSeconds":210}
                """.formatted(p1, bId, laneId));

        // Resetting a COMPLETED heat must be rejected with 409 Conflict!
        mockMvc.perform(post("/api/v1/heats/{id}/timer/reset", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isConflict());
    }

    /**
     * BUG REPRODUCTION (HIGH): LiveJudgingService.doUpdateLaneLive() never clears finishTimeSeconds
     * when transitioning FINISHED -> ACTIVE / CAPPED / DNF / DNS! When a judge accidentally marks
     * FINISHED early, switches back to ACTIVE, and re-marks FINISHED later, the lane permanently
     * retains the OLD bogus finishTimeSeconds!
     */
    @Test
    void liveJudging_transitionFinishedToActiveOrDnf_mustClearStaleFinishTimeSeconds() throws Exception {
        long divId = createDivision("FinishRevertDiv", 1);
        long arenaId = createArena("FinishRevertArena", 2);
        long wId = createSimpleWorkout(divId, "Revert WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Revert Ath");
        long p2 = createParticipant(divId, "Dnf Ath");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        assignLane(heatId, 2, p2, null);
        postTimer(heatId, "start?countdownSeconds=0");

        // Accidental early finish on Lane 1 at 10.000s
        JsonNode earlyFinish = pushLiveUpdate(heatId, 1, "{\"liveStatus\":\"FINISHED\",\"finishTimeSeconds\":10.0}");
        assertThat(findLane(earlyFinish, 1).get("finishTimeSeconds").decimalValue()).isEqualByComparingTo("10.0");

        // Judge reverts Lane 1 back to ACTIVE -> finishTimeSeconds MUST be cleared!
        JsonNode revertedActive = pushLiveUpdate(heatId, 1, "{\"liveStatus\":\"ACTIVE\"}");
        assertThat(findLane(revertedActive, 1).get("finishTimeSeconds").isNull())
                .as("Reverting lane from FINISHED back to ACTIVE must clear stale finishTimeSeconds")
                .isTrue();

        // Judge marks Lane 2 FINISHED then DNF -> finishTimeSeconds MUST be cleared!
        pushLiveUpdate(heatId, 2, "{\"liveStatus\":\"FINISHED\",\"finishTimeSeconds\":50.0}");
        JsonNode revertedDnf = pushLiveUpdate(heatId, 2, "{\"liveStatus\":\"DNF\"}");
        assertThat(findLane(revertedDnf, 2).get("finishTimeSeconds").isNull())
                .as("Transitioning lane from FINISHED to DNF must clear stale finishTimeSeconds")
                .isTrue();
    }

    /**
     * BUG REPRODUCTION (HIGH): LiveJudgingService allows marking a lane FINISHED during COUNTDOWN
     * (before workout starts, elapsedMillis < 0), stamping a bogus 0.000s finish time!
     */
    @Test
    void liveJudging_markingLaneFinishedDuringCountdown_mustRejectAndNotStampZeroFinishTime() throws Exception {
        long divId = createDivision("CdFinishDiv", 1);
        long arenaId = createArena("CdFinishArena", 2);
        long wId = createSimpleWorkout(divId, "CD Finish WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Premature Finisher");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 30).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        postTimer(heatId, "start?countdownSeconds=30");

        // Still 30 seconds before workout starts — marking FINISHED must be rejected (not stamp 0.000s!)
        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"liveStatus\":\"FINISHED\"}"))
                .andExpect(status().is4xxClientError());
    }

    /**
     * BUG REPRODUCTION (HIGH): LiveJudgingService never bounds currentBlockIndex against
     * workout.getBlocks().size(), so passing currentBlockIndex=99 on a 1-block workout puts a
     * 0-rep athlete at liveRank #1 ahead of a 200-rep athlete!
     */
    @Test
    void liveJudging_outOfBoundsBlockIndex_mustReturn400() throws Exception {
        long divId = createDivision("BoundsIdxDiv", 1);
        long arenaId = createArena("BoundsIdxArena", 2);
        long wId = createSimpleWorkout(divId, "SingleBlock AMRAP", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long p1 = createParticipant(divId, "Real Leader");
        long p2 = createParticipant(divId, "OutOfBounds Ath");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        assignLane(heatId, 2, p2, null);
        postTimer(heatId, "start?countdownSeconds=0");

        pushLiveUpdate(heatId, 1, "{\"currentReps\":200}");

        mockMvc.perform(post("/api/v1/heats/{id}/lanes/2/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentBlockIndex\":99,\"currentReps\":0}"))
                .andExpect(status().isBadRequest());
    }

    /**
     * BUG REPRODUCTION (MEDIUM): Integer overflow in `lane.getCurrentReps() + req.repDelta()` when
     * repDelta=Integer.MAX_VALUE wraps to negative and silently wipes existing reps down to 0!
     */
    @Test
    void liveJudging_repDeltaIntegerOverflow_mustNotWrapNegativeAndWipeRepsToZero() throws Exception {
        long divId = createDivision("IntOverflowDiv", 1);
        long arenaId = createArena("IntOverflowArena", 2);
        long wId = createSimpleWorkout(divId, "Overflow AMRAP", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long p1 = createParticipant(divId, "Overflow Ath");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        postTimer(heatId, "start?countdownSeconds=0");

        pushLiveUpdate(heatId, 1, "{\"currentReps\":200}");

        MvcResult overflowRes = mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repDelta\":" + Integer.MAX_VALUE + "}"))
                .andReturn();
        if (overflowRes.getResponse().getStatus() == 200) {
            JsonNode afterOverflow = objectMapper.readTree(overflowRes.getResponse().getContentAsString());
            assertThat(findLane(afterOverflow, 1).get("currentReps").asInt())
                    .as("repDelta=Integer.MAX_VALUE must NOT overflow int and wipe 200 reps to 0")
                    .isGreaterThanOrEqualTo(200);
        } else {
            assertThat(overflowRes.getResponse().getStatus()).isEqualTo(400);
        }
    }

    @Test
    void liveJudging_repDeltaLargeNegativeUnderflow_andInactiveUnknownJudgeCode_handledSafely() throws Exception {
        long divId = createDivision("UnderflowDiv", 1);
        long arenaId = createArena("UnderflowArena", 2);
        long wId = createSimpleWorkout(divId, "UF AMRAP", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long p1 = createParticipant(divId, "UF Ath");
        createJudge("Inactive", "Ref", "J-INACT-LIVE", false, false);
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        postTimer(heatId, "start?countdownSeconds=0");

        pushLiveUpdate(heatId, 1, "{\"currentReps\":25}");

        // repDelta = -999 clamps cleanly to 0; inactive/unknown judge code must NOT be attached to lane
        MvcResult res = mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .header("X-Judge-Code", "J-INACT-LIVE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repDelta\":-999,\"noRepDelta\":-999}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode lane1 = findLane(objectMapper.readTree(res.getResponse().getContentAsString()), 1);
        assertThat(lane1.get("currentReps").asInt()).isEqualTo(0);
        assertThat(lane1.get("noRepCount").asInt()).isEqualTo(0);
        assertThat(lane1.get("judgeId").isNull()).isTrue();

        // Unknown judge code also does not crash or attach
        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .header("X-Judge-Code", "J-DOES-NOT-EXIST")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repDelta\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes[0].currentReps").value(5))
                .andExpect(jsonPath("$.lanes[0].judgeId").value(nullValue()));
    }

    /**
     * BUG REPRODUCTION (HIGH): In V1__init_schema.sql:330, `announcement.target_division_id` uses
     * `ON DELETE SET NULL`, while `AnnouncementRepository` treats `targetDivision IS NULL` as
     * "GLOBAL TO ALL DIVISIONS"! Deleting a division silently promotes its private division-specific
     * announcements into event-wide global announcements shown to EVERY OTHER division!
     */
    @Test
    void announcement_deletingTargetDivision_mustNotPromoteDivisionSpecificAnnouncementToGlobal() throws Exception {
        long divA = createDivision("Elite Men Ann", 1);
        long divB = createDivision("Scaled Women Ann", 1);

        // Create announcement targeted strictly to Division B
        postJson("/api/v1/announcements", HEAD_JUDGE_KEY, """
                {"title":"Scaled Women Only","message":"Report to Floor B","priority":"URGENT","targetDivisionId":%d}
                """.formatted(divB));

        // Verify Division A does NOT see Division B's announcement
        mockMvc.perform(get("/api/v1/announcements?divisionId=" + divA))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Delete empty Division B
        mockMvc.perform(delete("/api/v1/divisions/{id}", divB).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isNoContent());

        // Division A MUST STILL NOT see the deleted Division B's division-specific announcement!
        JsonNode visibleToDivA = getJson("/api/v1/announcements?divisionId=" + divA, null);
        assertThat(visibleToDivA)
                .as("Deleting Division B must NOT promote Division B's announcement to a global announcement visible to Division A")
                .isEmpty();
    }

    /**
     * BUG REPRODUCTION: JudgeNoteService.create() resolves judgeCode WITHOUT checking Judge::isActive
     * (inconsistent with LiveJudgingService), attributing new notes to deactivated judges!
     */
    @Test
    void judgeNotes_inactiveJudgeCode_mustNotBeAttributedAsAuthor() throws Exception {
        long inactiveJudgeId = createJudge("Retired", "Official", "J-RETIRED", false, false);

        MvcResult res = mockMvc.perform(post("/api/v1/judge-notes")
                        .header("X-API-Key", JUDGE_KEY)
                        .header("X-Judge-Code", "J-RETIRED")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"Test note with inactive judge code\"}"))
                .andReturn();

        if (res.getResponse().getStatus() == 201) {
            JsonNode note = objectMapper.readTree(res.getResponse().getContentAsString());
            assertThat(note.get("judgeId").isNull())
                    .as("Inactive judge %d must NOT be attributed on new judge notes", inactiveJudgeId)
                    .isTrue();
            assertThat(note.get("authorName").asText()).isNotEqualTo("Retired Official");
        } else {
            assertThat(res.getResponse().getStatus()).isIn(400, 403);
        }
    }

    @Test
    void judgeNotes_combinedWorkoutAndHeatFiltering_andMalformedPayloadRejection() throws Exception {
        long divId = createDivision("JnFilterDiv", 1);
        long arenaId = createArena("JnFilterArena", 2);
        long w1 = createSimpleWorkout(divId, "JN W1", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long w2 = createSimpleWorkout(divId, "JN W2", 2, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long h1 = createHeat(w1, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        long h2 = createHeat(w2, arenaId, 1, "2026-12-01T10:00:00", 15, 0).get("id").asLong();

        postJson("/api/v1/judge-notes", JUDGE_KEY, "{\"heatId\":" + h1 + ",\"message\":\"Heat 1 note\"}");
        postJson("/api/v1/judge-notes", JUDGE_KEY, "{\"heatId\":" + h2 + ",\"message\":\"Heat 2 note\"}");

        // Combined mismatched filter (workoutId=w1 & heatId=h2) must return empty list
        mockMvc.perform(get("/api/v1/judge-notes?workoutId=" + w1 + "&heatId=" + h2).header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        // Malformed JSON and blank message return 400 cleanly
        mockMvc.perform(post("/api/v1/judge-notes")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{bad json"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/judge-notes")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"message\":\"   \"}"))
                .andExpect(status().isBadRequest());
    }

    // =========================================================================
    // HELPER METHODS
    // =========================================================================

    private long createDivision(String name, int teamSize) throws Exception {
        return postJson("/api/v1/divisions", ADMIN_KEY, """
                {"name":"%s","teamSize":%d,"genderRule":"ANY"}
                """.formatted(name, teamSize)).get("id").asLong();
    }

    private long createArena(String name, int laneCount) throws Exception {
        return postJson("/api/v1/arenas", ADMIN_KEY, """
                {"name":"%s","laneCount":%d,"active":true}
                """.formatted(name, laneCount)).get("id").asLong();
    }

    private long createJudge(String name, String surname, String code, boolean headJudge, boolean active) throws Exception {
        return postJson("/api/v1/judges", HEAD_JUDGE_KEY, """
                {"name":"%s","surname":"%s","code":"%s","headJudge":%s,"active":%s}
                """.formatted(name, surname, code, headJudge, active)).get("id").asLong();
    }

    private long createParticipant(long divisionId, String displayName) throws Exception {
        return postJson("/api/v1/participants", ADMIN_KEY, """
                {"divisionId":%d,"displayName":"%s","waiverAccepted":true}
                """.formatted(divisionId, displayName)).get("id").asLong();
    }

    private void patchParticipant(long participantId, String jsonBody) throws Exception {
        mockMvc.perform(patch("/api/v1/participants/{id}", participantId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBody))
                .andExpect(status().isOk());
    }

    private long createSimpleWorkout(long divisionId, String name, int eventNumber,
                                     WorkoutBlockType blockType, ScoreType scoreType) throws Exception {
        return createWorkoutJson(divisionId, name, eventNumber, blockType, scoreType).get("id").asLong();
    }

    private JsonNode createWorkoutJson(long divisionId, String name, int eventNumber,
                                       WorkoutBlockType blockType, ScoreType scoreType) throws Exception {
        return postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "%s",
                  "eventNumber": %d,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [{
                    "name": "Main",
                    "blockType": "%s",
                    "timeCapSeconds": 600,
                    "scored": true,
                    "scoreLabel": "E%d",
                    "scoreType": "%s",
                    "pointsMultiplier": 1.0
                  }]
                }
                """.formatted(name, eventNumber, divisionId, blockType.name(), eventNumber, scoreType.name()));
    }

    private void submitRepsScore(long participantId, long blockId, int reps) throws Exception {
        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId":%d,"workoutBlockId":%d,"outcome":"COMPLETED","reps":%d}
                """.formatted(participantId, blockId, reps));
    }

    private JsonNode createHeat(long workoutId, long arenaId, Integer heatNumber,
                                String startTimeIso, int durationMinutes, int countdownSeconds) throws Exception {
        String numPart = heatNumber != null ? "\"heatNumber\":" + heatNumber + "," : "";
        return postJson("/api/v1/heats", ADMIN_KEY, """
                {
                  "workoutId": %d,
                  "arenaId": %d,
                  %s
                  "scheduledStartTime": "%s",
                  "durationMinutes": %d,
                  "countdownSeconds": %d
                }
                """.formatted(workoutId, arenaId, numPart, startTimeIso, durationMinutes, countdownSeconds));
    }

    private JsonNode assignLane(long heatId, int laneNumber, Long participantId, Long judgeId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        if (participantId != null) body.put("participantId", participantId);
        if (judgeId != null) body.put("judgeId", judgeId);
        MvcResult res = mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/{lane}", heatId, laneNumber)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private JsonNode postTimer(long heatId, String actionAndQuery) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/heats/" + heatId + "/timer/" + actionAndQuery)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private JsonNode pushLiveUpdate(long heatId, int laneNumber, String jsonBody) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/heats/{heatId}/lanes/{lane}/live-update", heatId, laneNumber)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBody))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString());
    }

    private long createSlide(String title, String slideType, boolean active, int displayOrder) throws Exception {
        return postJson("/api/v1/broadcast/slides", ADMIN_KEY, """
                {"title":"%s","slideType":"%s","active":%s,"displayOrder":%d}
                """.formatted(title, slideType, active, displayOrder)).get("id").asLong();
    }

    private JsonNode postJson(String url, String apiKey, String jsonBody) throws Exception {
        var req = post(url).contentType(MediaType.APPLICATION_JSON).content(jsonBody);
        if (apiKey != null) {
            req.header("X-API-Key", apiKey);
        }
        MvcResult result = mockMvc.perform(req)
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode getJson(String url, String apiKey) throws Exception {
        var req = get(url);
        if (apiKey != null) {
            req.header("X-API-Key", apiKey);
        }
        MvcResult result = mockMvc.perform(req)
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private Map<Integer, Long> extractLaneParticipants(JsonNode heatNode) {
        Map<Integer, Long> map = new LinkedHashMap<>();
        for (JsonNode lane : heatNode.get("lanes")) {
            if (!lane.get("participantId").isNull()) {
                map.put(lane.get("laneNumber").asInt(), lane.get("participantId").asLong());
            }
        }
        return map;
    }

    private Set<Long> extractJudgeIds(JsonNode heatNode) {
        Set<Long> ids = new HashSet<>();
        for (JsonNode lane : heatNode.get("lanes")) {
            if (!lane.get("judgeId").isNull()) {
                ids.add(lane.get("judgeId").asLong());
            }
        }
        return ids;
    }

    private JsonNode findLane(JsonNode heatNode, int laneNumber) {
        for (JsonNode lane : heatNode.get("lanes")) {
            if (lane.get("laneNumber").asInt() == laneNumber) {
                return lane;
            }
        }
        throw new AssertionError("Lane " + laneNumber + " not found in heat " + heatNode.get("id"));
    }

    private StompSession connectStomp(String apiKey, String judgeCode) throws Exception {
        WebSocketContainer container = ContainerProvider.getWebSocketContainer();
        container.setDefaultMaxTextMessageBufferSize(512 * 1024);
        WebSocketStompClient stompClient = new WebSocketStompClient(new StandardWebSocketClient(container));
        stompClient.setMessageConverter(new JacksonJsonMessageConverter());
        stompClient.setInboundMessageSizeLimit(512 * 1024);
        StompHeaders headers = new StompHeaders();
        if (apiKey != null) {
            headers.add(ApiKeyService.HEADER_API_KEY, apiKey);
        }
        if (judgeCode != null) {
            headers.add(ApiKeyService.HEADER_JUDGE_CODE, judgeCode);
        }
        return stompClient.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                headers,
                new StompSessionHandlerAdapter() {}
        ).get(5, TimeUnit.SECONDS);
    }
}
