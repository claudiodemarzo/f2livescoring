package org.demarzo.f2livescoring;

import jakarta.websocket.ContainerProvider;
import jakarta.websocket.WebSocketContainer;
import org.demarzo.f2livescoring.dto.AnnouncementDtos.AnnouncementResponse;
import org.demarzo.f2livescoring.dto.BroadcastDtos.BroadcastOverlayPayload;
import org.demarzo.f2livescoring.dto.HeatDtos.*;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteRequest;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteResponse;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.security.ApiKeyService;
import org.demarzo.f2livescoring.service.HeatService;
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
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Comprehensive stress, concurrency, state-machine, WebSocket STOMP, and broadcast audit test suite
 * for F2LiveScoring Round 1 (Heats, Live Judging, STOMP, Broadcast, Speaker, Announcements,
 * Judge Notes, Arenas, Judges).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class LiveJudgingAndHeatStressTest {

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
    // 1. AUTOMATED HEAT GENERATION & HEAT MANAGEMENT
    // =========================================================================

    @Test
    void generateHeats_centerLaneOrder_oddAndEvenLanes_1_2_3_5_10() throws Exception {
        assertThat(HeatService.computeCenterLaneOrder(1)).containsExactly(1);
        assertThat(HeatService.computeCenterLaneOrder(2)).containsExactly(1, 2);
        assertThat(HeatService.computeCenterLaneOrder(3)).containsExactly(2, 3, 1);
        assertThat(HeatService.computeCenterLaneOrder(5)).containsExactly(3, 4, 2, 5, 1);
        assertThat(HeatService.computeCenterLaneOrder(10)).containsExactly(5, 6, 4, 7, 3, 8, 2, 9, 1, 10);

        int[] laneCounts = {1, 2, 3, 5, 10};
        for (int laneCount : laneCounts) {
            long divId = createDivision("CenterDiv-" + laneCount, 1);
            long arenaId = createArena("CenterArena-" + laneCount, laneCount);
            long workoutId = createSimpleWorkout(divId, "WOD-" + laneCount, 1, WorkoutBlockType.AMRAP, ScoreType.REPS);

            List<Long> pIds = new ArrayList<>();
            for (int i = 0; i < laneCount; i++) {
                // Alphabetical order A, B, C, ...
                String name = String.format("Ath-%02d", i + 1);
                pIds.add(createParticipant(divId, name));
            }

            JsonNode heats = generateHeats(workoutId, arenaId, "2026-12-01T09:00:00",
                    15, 5, laneCount, "ALPHABETICAL", true, false, false, false);
            assertThat(heats).hasSize(1);

            List<Integer> expectedOrder = HeatService.computeCenterLaneOrder(laneCount);
            Map<Integer, Long> laneToParticipant = extractLaneParticipants(heats.get(0));
            assertThat(laneToParticipant).hasSize(laneCount);
            for (int i = 0; i < laneCount; i++) {
                assertThat(laneToParticipant.get(expectedOrder.get(i)))
                        .as("Lane count %d, seed index %d should land in lane %d", laneCount, i, expectedOrder.get(i))
                        .isEqualTo(pIds.get(i));
            }
        }
    }

    @Test
    void generateHeats_55Participants_alphabeticalAndRandom_allAssignedExactlyOnce() throws Exception {
        long divId = createDivision("LargeDiv", 1);
        long arenaId = createArena("BigArena", 10);
        long workoutId = createSimpleWorkout(divId, "Qualifier 1", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);

        Set<Long> allParticipantIds = new HashSet<>();
        for (int i = 1; i <= 55; i++) {
            allParticipantIds.add(createParticipant(divId, String.format("Competitor %03d", i)));
        }

        // ALPHABETICAL -> 6 heats (10, 10, 10, 10, 10, 5)
        JsonNode alphaHeats = generateHeats(workoutId, arenaId, "2026-12-01T08:00:00",
                12, 3, 10, "ALPHABETICAL", false, false, false, false);
        assertThat(alphaHeats).hasSize(6);
        assertThat(alphaHeats.get(0).get("scheduledStartTime").asText()).isEqualTo("2026-12-01T08:00:00");
        assertThat(alphaHeats.get(1).get("scheduledStartTime").asText()).isEqualTo("2026-12-01T08:15:00");
        assertThat(alphaHeats.get(5).get("scheduledStartTime").asText()).isEqualTo("2026-12-01T09:15:00");

        List<Long> seenAlpha = new ArrayList<>();
        for (JsonNode h : alphaHeats) {
            seenAlpha.addAll(extractLaneParticipants(h).values());
        }
        assertThat(seenAlpha).hasSize(55).containsExactlyInAnyOrderElementsOf(allParticipantIds);

        // Replace with RANDOM -> still 6 heats, all 55 uniquely placed
        JsonNode randomHeats = generateHeats(workoutId, arenaId, "2026-12-01T10:00:00",
                10, 5, 10, "RANDOM", true, false, false, true);
        assertThat(randomHeats).hasSize(6);
        List<Long> seenRandom = new ArrayList<>();
        for (JsonNode h : randomHeats) {
            seenRandom.addAll(extractLaneParticipants(h).values());
        }
        assertThat(seenRandom).hasSize(55).containsExactlyInAnyOrderElementsOf(allParticipantIds);
    }

    @Test
    void generateHeats_zeroEligibleParticipants_returns400() throws Exception {
        long divId = createDivision("EmptyDiv", 1);
        long arenaId = createArena("ArenaEmpty", 4);
        long workoutId = createSimpleWorkout(divId, "Empty WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);

        mockMvc.perform(post("/api/v1/heats/generate")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "firstHeatStartTime": "2026-12-01T09:00:00",
                                  "seedingStrategy": "RANDOM"
                                }
                                """.formatted(workoutId, arenaId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void generateHeats_excludesCutWithdrawnWaitlistedPendingDisqualifiedAndUncheckedIn() throws Exception {
        long divId = createDivision("FilterDiv", 1);
        long arenaId = createArena("FilterArena", 10);
        long w1Id = createSimpleWorkout(divId, "Event 1", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long w2Id = createSimpleWorkout(divId, "Event 2", 2, WorkoutBlockType.AMRAP, ScoreType.REPS);

        long approvedCheckedIn = createParticipant(divId, "Approved CheckedIn");
        long approvedNotCheckedIn = createParticipant(divId, "Approved NotCheckedIn");
        long cutAfterE1 = createParticipant(divId, "Cut Athlete");
        long pending = createParticipant(divId, "Pending Athlete");
        long waitlisted = createParticipant(divId, "Waitlisted Athlete");
        long withdrawn = createParticipant(divId, "Withdrawn Athlete");
        long disqualified = createParticipant(divId, "DQ Athlete");

        checkInParticipant(approvedCheckedIn);
        checkInParticipant(cutAfterE1);
        updateParticipantStatus(pending, "PENDING", null);
        updateParticipantStatus(waitlisted, "WAITLISTED", null);
        updateParticipantStatus(withdrawn, "WITHDRAWN", null);
        updateParticipantStatus(disqualified, "DISQUALIFIED", null);
        updateParticipantStatus(cutAfterE1, "APPROVED", 1);

        // Event 2 with onlyCheckedIn = false: includes approvedCheckedIn & approvedNotCheckedIn only
        JsonNode heatsAllApproved = generateHeats(w2Id, arenaId, "2026-12-01T11:00:00",
                10, 5, 10, "ALPHABETICAL", false, false, false, false);
        assertThat(extractLaneParticipants(heatsAllApproved.get(0)).values())
                .containsExactlyInAnyOrder(approvedCheckedIn, approvedNotCheckedIn);

        // Event 2 with onlyCheckedIn = true, replaceExisting = true: includes ONLY approvedCheckedIn
        JsonNode heatsCheckedInOnly = generateHeats(w2Id, arenaId, "2026-12-01T11:00:00",
                10, 5, 10, "ALPHABETICAL", false, true, false, true);
        assertThat(extractLaneParticipants(heatsCheckedInOnly.get(0)).values())
                .containsExactly(approvedCheckedIn);

        // Event 1 includes cutAfterE1 (cut happened AFTER event 1, not before)
        JsonNode heatsE1 = generateHeats(w1Id, arenaId, "2026-12-01T09:00:00",
                10, 5, 10, "ALPHABETICAL", false, false, false, false);
        assertThat(extractLaneParticipants(heatsE1.get(0)).values())
                .containsExactlyInAnyOrder(approvedCheckedIn, approvedNotCheckedIn, cutAfterE1);
    }

    /**
     * BUG REPRODUCTION: HeatService.generateHeats() with LEADERBOARD_ASC and a partial heat
     * partitions from index 0, putting ranks #2..#5 into Heat 1 and leaving the #1 seed ALONE
     * in the final championship heat (Heat 2)! For LEADERBOARD_ASC, the partial heat must be
     * Heat 1 so the final heat is full with the top `lanesPerHeat` athletes (#1..#4).
     */
    @Test
    void generateHeats_leaderboardAsc_partialHeatShouldBeFirstHeatNotFinalHeat() throws Exception {
        long divId = createDivision("SeedingDiv", 1);
        long arenaId = createArena("SeedingArena", 4);
        JsonNode w1 = createWorkoutJson(divId, "Event 1", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long b1Id = w1.get("blocks").get(0).get("id").asLong();
        long w2Id = createSimpleWorkout(divId, "Event 2 Final", 2, WorkoutBlockType.FOR_TIME, ScoreType.TIME);

        // 5 athletes ranked #1..#5 based on Event 1 reps (500, 400, 300, 200, 100)
        long r1 = createParticipant(divId, "Rank1-Leader");
        long r2 = createParticipant(divId, "Rank2-Second");
        long r3 = createParticipant(divId, "Rank3-Third");
        long r4 = createParticipant(divId, "Rank4-Fourth");
        long r5 = createParticipant(divId, "Rank5-Fifth");

        submitRepsScore(r1, b1Id, 500);
        submitRepsScore(r2, b1Id, 400);
        submitRepsScore(r3, b1Id, 300);
        submitRepsScore(r4, b1Id, 200);
        submitRepsScore(r5, b1Id, 100);

        JsonNode heats = generateHeats(w2Id, arenaId, "2026-12-01T14:00:00",
                15, 5, 4, "LEADERBOARD_ASC", true, false, false, false);
        assertThat(heats).hasSize(2);

        Map<Integer, Long> heat1 = extractLaneParticipants(heats.get(0));
        Map<Integer, Long> finalHeat = extractLaneParticipants(heats.get(1));

        // Final heat (Heat 2) MUST be full with top 4 seeds (#1..#4), center-seeded [2, 3, 1, 4]!
        assertThat(finalHeat.values())
                .as("LEADERBOARD_ASC final heat must contain the top 4 athletes, not just #1 alone")
                .containsExactlyInAnyOrder(r1, r2, r3, r4);
        assertThat(finalHeat.get(2)).isEqualTo(r1);
        assertThat(finalHeat.get(3)).isEqualTo(r2);
        assertThat(finalHeat.get(1)).isEqualTo(r3);
        assertThat(finalHeat.get(4)).isEqualTo(r4);

        // Heat 1 should hold the partial remainder (#5)
        assertThat(heat1.values()).containsExactly(r5);
    }

    /**
     * BUG REPRODUCTION: HeatService.generateHeats() line 215 uses modulo wrap-around
     * (`availableJudges.get(judgeIdx % availableJudges.size())`), double-booking the SAME judge
     * onto multiple simultaneous lanes inside the SAME heat when fewer judges than lanes exist!
     */
    @Test
    void generateHeats_autoAssignJudges_fewerJudgesThanLanes_mustNotDoubleBookJudgeInSameHeat() throws Exception {
        long divId = createDivision("JudgePairDiv", 1);
        long arenaId = createArena("JudgePairArena", 6);
        long workoutId = createSimpleWorkout(divId, "WOD Judges", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);

        for (int i = 1; i <= 6; i++) {
            createParticipant(divId, "Athlete " + i);
        }

        long activeJudge1 = createJudge("Alice", "Alpha", "JDG-A1", false, true);
        long activeJudge2 = createJudge("Bob", "Beta", "JDG-B2", false, true);
        long inactiveJudge = createJudge("Charlie", "Inactive", "JDG-OFF", false, false);

        JsonNode heats = generateHeats(workoutId, arenaId, "2026-12-01T09:00:00",
                15, 5, 6, "ALPHABETICAL", false, false, true, false);
        assertThat(heats).hasSize(1);

        List<Long> assignedJudgeIds = new ArrayList<>();
        for (JsonNode lane : heats.get(0).get("lanes")) {
            if (!lane.get("judgeId").isNull()) {
                assignedJudgeIds.add(lane.get("judgeId").asLong());
            }
        }

        // Inactive judge must never be assigned
        assertThat(assignedJudgeIds).doesNotContain(inactiveJudge);
        // No judge can simultaneously judge multiple lanes in the same heat!
        assertThat(assignedJudgeIds)
                .as("Each active judge may be assigned to at most ONE lane per heat")
                .doesNotHaveDuplicates()
                .containsExactlyInAnyOrder(activeJudge1, activeJudge2);
    }

    /**
     * BUG REPRODUCTION: HeatService.generateHeats() does not check overlapping heats across arenas
     * at the same scheduledStartTime, assigning the exact same judges simultaneously on Arena A and Arena B!
     */
    @Test
    void generateHeats_autoAssignJudges_overlappingHeatsAcrossArenas_mustNotDoubleBookJudges() throws Exception {
        long divA = createDivision("DivA", 1);
        long divB = createDivision("DivB", 1);
        long arenaA = createArena("Floor A", 2);
        long arenaB = createArena("Floor B", 2);
        long wA = createSimpleWorkout(divA, "WOD A", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long wB = createSimpleWorkout(divB, "WOD B", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);

        createParticipant(divA, "A1");
        createParticipant(divA, "A2");
        createParticipant(divB, "B1");
        createParticipant(divB, "B2");

        createJudge("J1", "One", "J1", false, true);
        createJudge("J2", "Two", "J2", false, true);
        createJudge("J3", "Three", "J3", false, true);
        createJudge("J4", "Four", "J4", false, true);

        // Both heats run concurrently at 09:00 - 09:15 on Arena A and Arena B
        JsonNode heatsA = generateHeats(wA, arenaA, "2026-12-01T09:00:00",
                15, 5, 2, "ALPHABETICAL", false, false, true, false);
        JsonNode heatsB = generateHeats(wB, arenaB, "2026-12-01T09:00:00",
                15, 5, 2, "ALPHABETICAL", false, false, true, false);

        Set<Long> judgesOnA = extractJudgeIds(heatsA.get(0));
        Set<Long> judgesOnB = extractJudgeIds(heatsB.get(0));
        assertThat(judgesOnA).hasSize(2);
        assertThat(judgesOnB).hasSize(2);
        assertThat(Collections.disjoint(judgesOnA, judgesOnB))
                .as("Judges booked on Floor A at 09:00 (%s) must not be double-booked on Floor B at 09:00 (%s)", judgesOnA, judgesOnB)
                .isTrue();
    }

    /**
     * BUG REPRODUCTION: Calling POST /api/v1/heats/generate twice for the same workout with
     * replaceExisting=false creates duplicate heats assigning the exact same participants twice
     * to the same workout!
     */
    @Test
    void generateHeats_calledTwiceWithoutReplaceExisting_mustNotDuplicateParticipantsInWorkout() throws Exception {
        long divId = createDivision("DupGenDiv", 1);
        long arenaId = createArena("DupGenArena", 4);
        long workoutId = createSimpleWorkout(divId, "Dup WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        createParticipant(divId, "Ath 1");
        createParticipant(divId, "Ath 2");

        generateHeats(workoutId, arenaId, "2026-12-01T09:00:00",
                15, 5, 4, "ALPHABETICAL", false, false, false, false);

        // Second generateHeats call with replaceExisting=false must NOT duplicate already-scheduled participants
        MvcResult secondCall = mockMvc.perform(post("/api/v1/heats/generate")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "firstHeatStartTime": "2026-12-01T10:00:00",
                                  "seedingStrategy": "ALPHABETICAL",
                                  "replaceExisting": false
                                }
                                """.formatted(workoutId, arenaId)))
                .andReturn();

        // Either rejected (400/409) OR no participant is scheduled twice in the same workout
        if (secondCall.getResponse().getStatus() < 400) {
            JsonNode allHeats = getJson("/api/v1/heats?workoutId=" + workoutId, ADMIN_KEY);
            List<Long> allAssignedParticipants = new ArrayList<>();
            for (JsonNode h : allHeats) {
                allAssignedParticipants.addAll(extractLaneParticipants(h).values());
            }
            assertThat(allAssignedParticipants)
                    .as("No participant may be assigned twice to the same workout")
                    .doesNotHaveDuplicates();
        } else {
            assertThat(secondCall.getResponse().getStatus()).isIn(400, 409);
        }
    }

    @Test
    void generateHeats_replaceExisting_rejectsWhenAnyHeatAlreadyStarted() throws Exception {
        long divId = createDivision("ReplaceActiveDiv", 1);
        long arenaId = createArena("ReplaceActiveArena", 4);
        long workoutId = createSimpleWorkout(divId, "Active WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        createParticipant(divId, "Ath 1");

        JsonNode heats = generateHeats(workoutId, arenaId, "2026-12-01T09:00:00",
                15, 5, 4, "ALPHABETICAL", false, false, false, false);
        long heatId = heats.get(0).get("id").asLong();

        // Start heat
        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());

        // Replacing must return 409 Conflict
        mockMvc.perform(post("/api/v1/heats/generate")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "firstHeatStartTime": "2026-12-01T10:00:00",
                                  "replaceExisting": true
                                }
                                """.formatted(workoutId, arenaId)))
                .andExpect(status().isConflict());
    }

    @Test
    void generateHeats_replaceExisting_whenScoreReferencesScheduledHeatLane_returnsClean409Not500() throws Exception {
        long divId = createDivision("ReplaceScoreDiv", 1);
        long arenaId = createArena("ReplaceScoreArena", 4);
        JsonNode w = createWorkoutJson(divId, "ScoreLinked WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long wId = w.get("id").asLong();
        long blockId = w.get("blocks").get(0).get("id").asLong();
        long p1 = createParticipant(divId, "Scored Ath");

        JsonNode heats = generateHeats(wId, arenaId, "2026-12-01T09:00:00",
                15, 5, 4, "ALPHABETICAL", false, false, false, false);
        long laneId = findLane(heats.get(0), 1).get("id").asLong();

        // Submit score linked to lane while heat is still SCHEDULED (or after reset)
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"participantId":%d,"workoutBlockId":%d,"heatLaneId":%d,"outcome":"COMPLETED","timeSeconds":200}
                                """.formatted(p1, blockId, laneId)))
                .andExpect(status().isCreated());

        // Regenerating with replaceExisting=true must return clean 409 Conflict (NOT 500)
        mockMvc.perform(post("/api/v1/heats/generate")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "firstHeatStartTime": "2026-12-01T10:00:00",
                                  "replaceExisting": true
                                }
                                """.formatted(wId, arenaId)))
                .andExpect(status().isConflict());
    }

    /**
     * BUG REPRODUCTION: HeatService.create() uses `existing.size() + 1` instead of `max(heatNumber) + 1`,
     * creating duplicate heatNumber=2 when Heat 1 is deleted while Heat 2 remains.
     */
    @Test
    void createHeat_afterDeletingEarlierHeat_mustNotAssignDuplicateHeatNumber() throws Exception {
        long divId = createDivision("HeatNumDiv", 1);
        long arenaId = createArena("HeatNumArena", 4);
        long workoutId = createSimpleWorkout(divId, "WOD Num", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);

        JsonNode h1 = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 10);
        createHeat(workoutId, arenaId, 2, "2026-12-01T09:20:00", 15, 10);

        mockMvc.perform(delete("/api/v1/heats/{id}", h1.get("id").asLong())
                        .header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isNoContent());

        // Auto-number new heat (heatNumber = null)
        JsonNode h3 = createHeat(workoutId, arenaId, null, "2026-12-01T09:40:00", 15, 10);
        assertThat(h3.get("heatNumber").asInt())
                .as("Auto-generated heatNumber must not collide with existing Heat 2")
                .isGreaterThan(2);
    }

    /**
     * BUG REPRODUCTION: HeatService.findAll(workoutId, arenaId, divisionId) uses if/else-if,
     * silently ignoring arenaId when workoutId is also provided.
     */
    @Test
    void findAllHeats_combinedWorkoutIdAndArenaIdFilters_mustApplyBoth() throws Exception {
        long divId = createDivision("ComboFilterDiv", 1);
        long arena1 = createArena("ComboArena 1", 4);
        long arena2 = createArena("ComboArena 2", 4);
        long workoutId = createSimpleWorkout(divId, "Combo WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);

        createHeat(workoutId, arena1, 1, "2026-12-01T09:00:00", 15, 10);
        JsonNode heatOnArena2 = createHeat(workoutId, arena2, 2, "2026-12-01T09:00:00", 15, 10);

        JsonNode filtered = getJson("/api/v1/heats?workoutId=" + workoutId + "&arenaId=" + arena2, ADMIN_KEY);
        assertThat(filtered)
                .as("Filtering by both workoutId and arenaId must return only matching heats")
                .hasSize(1);
        assertThat(filtered.get(0).get("id").asLong()).isEqualTo(heatOnArena2.get("id").asLong());
    }

    /**
     * BUG REPRODUCTION: HeatService.update() changes arenaId to a smaller arena without validating
     * or reconciling existing occupied lanes whose laneNumber exceeds the new arena's laneCount.
     */
    @Test
    void updateHeat_movingToSmallerArenaWithOccupiedHighLane_mustRejectWith4xx() throws Exception {
        long divId = createDivision("ResizeDiv", 1);
        long bigArena = createArena("Big Floor", 6);
        long smallArena = createArena("Small Floor", 3);
        long workoutId = createSimpleWorkout(divId, "Move WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Lane 6 Athlete");

        JsonNode heat = createHeat(workoutId, bigArena, 1, "2026-12-01T09:00:00", 15, 10);
        long heatId = heat.get("id").asLong();
        assignLane(heatId, 6, p1, null);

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
                                  "countdownSeconds": 10
                                }
                                """.formatted(workoutId, smallArena)))
                .andExpect(status().is4xxClientError());
    }

    // =========================================================================
    // 2. LANE ASSIGNMENTS & LANE SWAPS
    // =========================================================================

    /**
     * BUG REPRODUCTION: HeatService.assignLane() never checks `1 <= laneNumber <= arena.laneCount`,
     * happily creating rogue lanes 0, -2, and 99 on a 4-lane arena!
     */
    @Test
    void assignLane_outOfArenaBounds_zeroNegativeAndExceedingArenaLaneCount_mustReturn400() throws Exception {
        long divId = createDivision("BoundsDiv", 1);
        long arenaId = createArena("FourLaneArena", 4);
        long workoutId = createSimpleWorkout(divId, "Bounds WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Out Of Bounds Athlete");
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 10).get("id").asLong();

        for (int badLane : new int[]{0, -2, 5, 99}) {
            mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/{lane}", heatId, badLane)
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"participantId\":" + p1 + "}"))
                    .andExpect(status().isBadRequest());
        }
    }

    /**
     * BUG REPRODUCTION: HeatService.assignLane() allows assigning the SAME participant
     * to two lanes of the SAME heat AND to two different heats of the SAME workout!
     */
    @Test
    void assignLane_duplicateParticipantInSameHeatOrSameWorkout_mustRejectWith4xx() throws Exception {
        long divId = createDivision("DupPartDiv", 1);
        long arenaId = createArena("DupPartArena", 4);
        long workoutId = createSimpleWorkout(divId, "DupPart WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Cloned Athlete");

        long heat1Id = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 10).get("id").asLong();
        long heat2Id = createHeat(workoutId, arenaId, 2, "2026-12-01T09:20:00", 15, 10).get("id").asLong();

        assignLane(heat1Id, 1, p1, null);

        // Same participant in Lane 2 of the SAME heat -> must reject!
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/2", heat1Id)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p1 + "}"))
                .andExpect(status().is4xxClientError());

        // Same participant in Lane 1 of Heat 2 of the SAME workout -> must reject!
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heat2Id)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p1 + "}"))
                .andExpect(status().is4xxClientError());
    }

    /**
     * BUG REPRODUCTION: HeatService.assignLane() allows assigning the SAME judge to two lanes
     * in the SAME heat AND allows assigning an INACTIVE judge.
     */
    @Test
    void assignLane_duplicateJudgeInSameHeatOrInactiveJudge_mustRejectWith4xx() throws Exception {
        long divId = createDivision("JudgeAssignDiv", 1);
        long arenaId = createArena("JudgeAssignArena", 4);
        long workoutId = createSimpleWorkout(divId, "JudgeAssign WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "P1");
        long p2 = createParticipant(divId, "P2");
        long p3 = createParticipant(divId, "P3");
        long activeJudge = createJudge("Active", "Judge", "J-ACT", false, true);
        long inactiveJudge = createJudge("Inactive", "Judge", "J-INACT", false, false);

        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 10).get("id").asLong();
        assignLane(heatId, 1, p1, activeJudge);

        // Same judge on Lane 2 of same heat -> must reject
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/2", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p2 + ",\"judgeId\":" + activeJudge + "}"))
                .andExpect(status().is4xxClientError());

        // Inactive judge on Lane 3 -> must reject
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/3", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p3 + ",\"judgeId\":" + inactiveJudge + "}"))
                .andExpect(status().is4xxClientError());
    }

    /**
     * BUG REPRODUCTION: When adding a new valid lane via assignLane (e.g. lane 3 on a heat generated
     * with lanesPerHeat=2 on a 4-lane arena), HeatService.assignLane() calls save(heat) without flush,
     * so toResponse(saved) runs with lane.getId() == null -> returning id=null and liveRank=null!
     */
    @Test
    void assignLane_addingValidLaneWithinArenaBounds_mustReturnPersistedIdAndLiveRank() throws Exception {
        long divId = createDivision("NewLaneDiv", 1);
        long arenaId = createArena("NewLaneArena", 4);
        long workoutId = createSimpleWorkout(divId, "NewLane WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        createParticipant(divId, "Ath 1");
        createParticipant(divId, "Ath 2");
        long p3 = createParticipant(divId, "Ath 3");

        // Generate heats with only 2 lanes per heat on a 4-lane arena (Heat 1 has lanes 1 & 2)
        JsonNode heats = generateHeats(workoutId, arenaId, "2026-12-01T09:00:00",
                15, 5, 2, "ALPHABETICAL", false, false, false, false);
        long heat1Id = heats.get(0).get("id").asLong();
        // Clear p3 from Heat 2 first so p3 isn't duplicated when testing Heat 1 lane 3
        long heat2Id = heats.get(1).get("id").asLong();
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heat2Id)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        // Assign p3 to valid lane 3 on Heat 1 (within 4-lane arena!)
        MvcResult res = mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/3", heat1Id)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p3 + "}"))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode updatedHeat = objectMapper.readTree(res.getResponse().getContentAsString());
        JsonNode lane3 = findLane(updatedHeat, 3);
        assertThat(lane3.get("id").isNull())
                .as("Newly persisted HeatLane 3 must have non-null DB id in response & broadcast")
                .isFalse();
        assertThat(lane3.get("liveRank").isNull())
                .as("Occupied HeatLane 3 must have non-null liveRank in response & broadcast")
                .isFalse();
    }

    @Test
    void swapLanes_sameHeat_crossHeatSameWorkout_andEmptyLanes_validScheduledHeats() throws Exception {
        long divId = createDivision("SwapOkDiv", 1);
        long arenaId = createArena("SwapOkArena", 4);
        long workoutId = createSimpleWorkout(divId, "Swap WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Ath 1");
        long p2 = createParticipant(divId, "Ath 2");
        long p3 = createParticipant(divId, "Ath 3");

        long h1 = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 10).get("id").asLong();
        long h2 = createHeat(workoutId, arenaId, 2, "2026-12-01T09:20:00", 15, 10).get("id").asLong();
        assignLane(h1, 1, p1, null);
        assignLane(h1, 2, p2, null);
        assignLane(h2, 1, p3, null);

        // 1. Same-heat swap (occupied <-> occupied): p1 <-> p2
        MvcResult sameHeatRes = mockMvc.perform(post("/api/v1/heats/swap-lanes")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceHeatId":%d,"sourceLaneNumber":1,"targetHeatId":%d,"targetLaneNumber":2}
                                """.formatted(h1, h1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andReturn();
        JsonNode h1After = objectMapper.readTree(sameHeatRes.getResponse().getContentAsString()).get(0);
        assertThat(findLane(h1After, 1).get("participantId").asLong()).isEqualTo(p2);
        assertThat(findLane(h1After, 2).get("participantId").asLong()).isEqualTo(p1);

        // 2. Same-heat swap with empty lane: lane 2 (p1) <-> lane 4 (empty)
        mockMvc.perform(post("/api/v1/heats/swap-lanes")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceHeatId":%d,"sourceLaneNumber":2,"targetHeatId":%d,"targetLaneNumber":4}
                                """.formatted(h1, h1)))
                .andExpect(status().isOk());
        JsonNode h1Check = getJson("/api/v1/heats/" + h1, ADMIN_KEY);
        assertThat(findLane(h1Check, 2).get("participantId").isNull()).isTrue();
        assertThat(findLane(h1Check, 4).get("participantId").asLong()).isEqualTo(p1);

        // 3. Cross-heat swap within SAME workout: h1 lane 4 (p1) <-> h2 lane 1 (p3)
        MvcResult crossHeatRes = mockMvc.perform(post("/api/v1/heats/swap-lanes")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceHeatId":%d,"sourceLaneNumber":4,"targetHeatId":%d,"targetLaneNumber":1}
                                """.formatted(h1, h2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andReturn();
        JsonNode swappedArr = objectMapper.readTree(crossHeatRes.getResponse().getContentAsString());
        assertThat(findLane(swappedArr.get(0), 4).get("participantId").asLong()).isEqualTo(p3);
        assertThat(findLane(swappedArr.get(1), 1).get("participantId").asLong()).isEqualTo(p1);
    }

    /**
     * BUG REPRODUCTION: HeatService.swapLanes() NEVER verifies that source and target heats belong
     * to the same workout or even the same division — allowing swapping an Elite Men athlete directly
     * into an RX Women heat, or swapping across two different workouts!
     */
    @Test
    void swapLanes_acrossDifferentDivisionsOrDifferentWorkouts_mustRejectWith4xx() throws Exception {
        long menDiv = createDivision("Elite Men", 1);
        long womenDiv = createDivision("RX Women", 1);
        long arenaId = createArena("Main Arena", 4);
        long menW1 = createSimpleWorkout(menDiv, "Men W1", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long menW2 = createSimpleWorkout(menDiv, "Men W2", 2, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long womenW1 = createSimpleWorkout(womenDiv, "Women W1", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);

        long man1 = createParticipant(menDiv, "Marco");
        long woman1 = createParticipant(womenDiv, "Sara");

        long hMenW1 = createHeat(menW1, arenaId, 1, "2026-12-01T09:00:00", 15, 10).get("id").asLong();
        long hMenW2 = createHeat(menW2, arenaId, 1, "2026-12-01T11:00:00", 15, 10).get("id").asLong();
        long hWomenW1 = createHeat(womenW1, arenaId, 1, "2026-12-01T10:00:00", 15, 10).get("id").asLong();

        assignLane(hMenW1, 1, man1, null);
        assignLane(hWomenW1, 1, woman1, null);
        assignLane(hMenW2, 1, man1, null);

        // Cross-division swap (Elite Men <-> RX Women) MUST fail!
        mockMvc.perform(post("/api/v1/heats/swap-lanes")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceHeatId":%d,"sourceLaneNumber":1,"targetHeatId":%d,"targetLaneNumber":1}
                                """.formatted(hMenW1, hWomenW1)))
                .andExpect(status().is4xxClientError());

        // Cross-workout swap (Workout 1 <-> Workout 2) MUST fail!
        mockMvc.perform(post("/api/v1/heats/swap-lanes")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceHeatId":%d,"sourceLaneNumber":1,"targetHeatId":%d,"targetLaneNumber":2}
                                """.formatted(hMenW1, hMenW2)))
                .andExpect(status().is4xxClientError());
    }

    /**
     * BUG REPRODUCTION: HeatService.swapLanes() and assignLane() allow modifying lanes during a
     * RUNNING or COMPLETED heat — detaching live reps/status from the athlete and leaving empty
     * lanes ACTIVE with non-zero reps!
     */
    @Test
    void swapLanes_andAssignLane_duringRunningOrCompletedHeat_mustRejectWith4xx() throws Exception {
        long divId = createDivision("ActiveSwapDiv", 1);
        long arenaId = createArena("ActiveSwapArena", 4);
        long workoutId = createSimpleWorkout(divId, "ActiveSwap WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long p1 = createParticipant(divId, "Runner 1");
        long p2 = createParticipant(divId, "Runner 2");

        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);

        // Start heat and record 50 live reps on Lane 1
        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repDelta\": 50}"))
                .andExpect(status().isOk());

        // Swapping occupied Lane 1 with empty Lane 2 while heat is RUNNING must be rejected!
        mockMvc.perform(post("/api/v1/heats/swap-lanes")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"sourceHeatId":%d,"sourceLaneNumber":1,"targetHeatId":%d,"targetLaneNumber":2}
                                """.formatted(heatId, heatId)))
                .andExpect(status().is4xxClientError());

        // Stop & complete heat -> mutating lanes via assignLane on COMPLETED heat must also be rejected!
        mockMvc.perform(post("/api/v1/heats/{id}/timer/stop", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/heats/{id}/timer/complete", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());

        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + p2 + "}"))
                .andExpect(status().is4xxClientError());
    }

    // =========================================================================
    // 3. BULK SCHEDULE DELAY SHIFT
    // =========================================================================

    @Test
    void shiftSchedule_positiveNegativeZeroAndLargeMinutes_onScheduledHeats() throws Exception {
        long divId = createDivision("ShiftDiv", 1);
        long arenaId = createArena("ShiftArena", 4);
        long workoutId = createSimpleWorkout(divId, "Shift WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long h1 = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 10).get("id").asLong();

        // +30 min -> 09:30
        mockMvc.perform(post("/api/v1/heats/shift-schedule")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"heatIds\":[" + h1 + "],\"shiftMinutes\":30}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].scheduledStartTime").value("2026-12-01T09:30:00"));

        // -45 min -> 08:45
        mockMvc.perform(post("/api/v1/heats/shift-schedule")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"heatIds\":[" + h1 + "],\"shiftMinutes\":-45}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].scheduledStartTime").value("2026-12-01T08:45:00"));

        // 0 min -> unchanged
        mockMvc.perform(post("/api/v1/heats/shift-schedule")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"heatIds\":[" + h1 + "],\"shiftMinutes\":0}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].scheduledStartTime").value("2026-12-01T08:45:00"));

        // Large shift (+1440 min = +1 day) -> 2026-12-02T08:45:00
        mockMvc.perform(post("/api/v1/heats/shift-schedule")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"heatIds\":[" + h1 + "],\"shiftMinutes\":1440}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].scheduledStartTime").value("2026-12-02T08:45:00"));
    }

    /**
     * BUG REPRODUCTION: HeatService.shiftSchedule() shifts ALL heats including already COMPLETED,
     * FINISHED, and currently RUNNING heats — corrupting historical & active competition schedules!
     */
    @Test
    void shiftSchedule_mustSkipCompletedFinishedAndRunningHeats() throws Exception {
        long divId = createDivision("ShiftStatusDiv", 1);
        long arenaId = createArena("ShiftStatusArena", 4);
        long workoutId = createSimpleWorkout(divId, "ShiftStatus WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);

        long completedHeat = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        long runningHeat = createHeat(workoutId, arenaId, 2, "2026-12-01T09:20:00", 15, 0).get("id").asLong();
        long scheduledHeat = createHeat(workoutId, arenaId, 3, "2026-12-01T09:40:00", 15, 0).get("id").asLong();

        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", completedHeat).header("X-API-Key", HEAD_JUDGE_KEY)).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/heats/{id}/timer/stop", completedHeat).header("X-API-Key", HEAD_JUDGE_KEY)).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/heats/{id}/timer/complete", completedHeat).header("X-API-Key", HEAD_JUDGE_KEY)).andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", runningHeat).header("X-API-Key", HEAD_JUDGE_KEY)).andExpect(status().isOk());

        // Shift arena by +15 minutes due to delay
        mockMvc.perform(post("/api/v1/heats/shift-schedule")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"arenaId\":" + arenaId + ",\"shiftMinutes\":15}"))
                .andExpect(status().isOk());

        assertThat(getJson("/api/v1/heats/" + completedHeat, ADMIN_KEY).get("scheduledStartTime").asText())
                .as("COMPLETED heat start time must NOT be shifted by future schedule delays")
                .isEqualTo("2026-12-01T09:00:00");
        assertThat(getJson("/api/v1/heats/" + runningHeat, ADMIN_KEY).get("scheduledStartTime").asText())
                .as("RUNNING heat start time must NOT be shifted")
                .isEqualTo("2026-12-01T09:20:00");
        assertThat(getJson("/api/v1/heats/" + scheduledHeat, ADMIN_KEY).get("scheduledStartTime").asText())
                .as("Upcoming SCHEDULED heat must be shifted by +15 minutes")
                .isEqualTo("2026-12-01T09:55:00");
    }

    /**
     * BUG REPRODUCTION: HeatService.shiftSchedule() uses if/else-if so passing BOTH workoutId and
     * arenaId ignores arenaId and shifts heats on OTHER arenas too!
     */
    @Test
    void shiftSchedule_combinedWorkoutIdAndArenaId_mustShiftOnlyMatchingArena() throws Exception {
        long divId = createDivision("ShiftComboDiv", 1);
        long arena1 = createArena("ShiftArena 1", 4);
        long arena2 = createArena("ShiftArena 2", 4);
        long workoutId = createSimpleWorkout(divId, "ShiftCombo WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);

        long hArena1 = createHeat(workoutId, arena1, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        long hArena2 = createHeat(workoutId, arena2, 2, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        mockMvc.perform(post("/api/v1/heats/shift-schedule")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"workoutId":%d,"arenaId":%d,"shiftMinutes":20}
                                """.formatted(workoutId, arena1)))
                .andExpect(status().isOk());

        assertThat(getJson("/api/v1/heats/" + hArena1, ADMIN_KEY).get("scheduledStartTime").asText())
                .isEqualTo("2026-12-01T09:20:00");
        assertThat(getJson("/api/v1/heats/" + hArena2, ADMIN_KEY).get("scheduledStartTime").asText())
                .as("Heat on Arena 2 must NOT be shifted when arenaId=arena1 was specified alongside workoutId")
                .isEqualTo("2026-12-01T09:00:00");
    }

    // =========================================================================
    // 4. HEAT TIMER STATE MACHINE & CONCURRENCY
    // =========================================================================

    @Test
    void timer_validLifecycle_pauseResumeAccuracy_andBasicInvalidActions() throws Exception {
        long divId = createDivision("TimerOkDiv", 1);
        long arenaId = createArena("TimerOkArena", 4);
        long workoutId = createSimpleWorkout(divId, "Timer WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Timer Athlete");
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 2).get("id").asLong();
        assignLane(heatId, 1, p1, null);

        // Resume when not paused -> 400
        mockMvc.perform(post("/api/v1/heats/{id}/timer/resume", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isBadRequest());
        // Pause when SCHEDULED -> 400
        mockMvc.perform(post("/api/v1/heats/{id}/timer/pause", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isBadRequest());
        // Unknown action -> 400
        mockMvc.perform(post("/api/v1/heats/{id}/timer/explode", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isBadRequest());

        // Warmup -> Start with 0 countdown
        mockMvc.perform(post("/api/v1/heats/{id}/timer/warmup", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timer.status").value("WARMUP"));

        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timer.status").value("RUNNING"))
                .andExpect(jsonPath("$.lanes[0].liveStatus").value("ACTIVE"));

        Thread.sleep(200);

        // Pause -> double pause must fail (400)
        JsonNode paused = postTimer(heatId, "pause");
        long elapsedAtPause = paused.get("timer").get("elapsedMillis").asLong();
        assertThat(elapsedAtPause).isGreaterThanOrEqualTo(150L);

        mockMvc.perform(post("/api/v1/heats/{id}/timer/pause", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isBadRequest());

        // Wait 350ms while paused -> elapsed must remain frozen
        Thread.sleep(350);
        JsonNode stillPaused = getJson("/api/v1/heats/" + heatId + "/live", ADMIN_KEY);
        assertThat(stillPaused.get("timer").get("elapsedMillis").asLong()).isEqualTo(elapsedAtPause);

        // Resume -> run 150ms -> stop -> elapsed must exclude the 350ms pause!
        JsonNode resumed = postTimer(heatId, "resume");
        assertThat(resumed.get("timer").get("status").asText()).isEqualTo("RUNNING");
        assertThat(resumed.get("timer").get("accumulatedPausedMillis").asLong()).isGreaterThanOrEqualTo(300L);

        Thread.sleep(150);
        JsonNode stopped = postTimer(heatId, "stop");
        long finalElapsed = stopped.get("timer").get("elapsedMillis").asLong();
        // Active runtime ~350ms (200 + 150); wall-clock was ~700ms+ (with 350ms pause)
        assertThat(finalElapsed).isBetween(elapsedAtPause + 100L, elapsedAtPause + 320L);

        // Complete -> elapsed stays frozen at stop time
        Thread.sleep(150);
        JsonNode completed = postTimer(heatId, "complete");
        assertThat(completed.get("timer").get("status").asText()).isEqualTo("COMPLETED");
        assertThat(completed.get("timer").get("elapsedMillis").asLong()).isEqualTo(finalElapsed);
    }

    @Test
    void timer_countdownNegativeElapsedAndResetClearsAllLaneProgress() throws Exception {
        long divId = createDivision("CountdownResetDiv", 1);
        long arenaId = createArena("CountdownResetArena", 2);
        // 2-block workout so currentBlockIndex=1 in the reset-clearing fixture below is within bounds (0..1)
        long wId = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "CD WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [
                    {"name": "Part A", "blockType": "FOR_TIME", "timeCapSeconds": 300, "scored": true, "scoreLabel": "E1A", "scoreType": "TIME", "pointsMultiplier": 1.0},
                    {"name": "Part B", "blockType": "FOR_TIME", "timeCapSeconds": 300, "scored": true, "scoreLabel": "E1B", "scoreType": "TIME", "pointsMultiplier": 1.0}
                  ]
                }
                """.formatted(divId)).get("id").asLong();
        long p1 = createParticipant(divId, "CD Athlete");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 5).get("id").asLong();
        assignLane(heatId, 1, p1, null);

        // Start with 1s countdown -> status COUNTDOWN and negative elapsedMillis
        JsonNode countdown = postTimer(heatId, "start?countdownSeconds=1");
        assertThat(countdown.get("timer").get("status").asText()).isEqualTo("COUNTDOWN");
        assertThat(countdown.get("timer").get("elapsedMillis").asLong()).isLessThan(0L);

        // Wait past 1s countdown -> effective status auto-transitions to RUNNING with elapsed >= 0
        Thread.sleep(1150);
        JsonNode autoRunning = getJson("/api/v1/heats/" + heatId + "/live", ADMIN_KEY);
        assertThat(autoRunning.get("timer").get("status").asText()).isEqualTo("RUNNING");
        assertThat(autoRunning.get("timer").get("elapsedMillis").asLong()).isGreaterThanOrEqualTo(0L);

        // Record live progress on Lane 1
        pushLiveUpdate(heatId, 1, """
                {"liveStatus":"FINISHED","currentBlockIndex":1,"currentRound":4,"currentMovementIndex":2,"currentReps":120,"noRepCount":3,"currentWeight":100,"tiebreakSeconds":180,"finishTimeSeconds":250}
                """);

        // Reset clears timer AND all lane live fields back to WAITING / defaults
        JsonNode reset = postTimer(heatId, "reset");
        assertThat(reset.get("timer").get("status").asText()).isEqualTo("SCHEDULED");
        assertThat(reset.get("timer").get("elapsedMillis").asLong()).isEqualTo(0L);
        JsonNode lane1 = findLane(reset, 1);
        assertThat(lane1.get("liveStatus").asText()).isEqualTo("WAITING");
        assertThat(lane1.get("currentReps").asInt()).isEqualTo(0);
        assertThat(lane1.get("noRepCount").asInt()).isEqualTo(0);
        assertThat(lane1.get("currentRound").asInt()).isEqualTo(1);
        assertThat(lane1.get("currentWeight").isNull()).isTrue();
        assertThat(lane1.get("lastTiebreakSeconds").isNull()).isTrue();
        assertThat(lane1.get("finishTimeSeconds").isNull()).isTrue();
    }

    /**
     * BUG REPRODUCTION: HeatService.controlTimer() fails to enforce valid state transitions:
     * allows COMPLETED->start, COMPLETED->warmup, COMPLETED->stop (overwriting timerStoppedAt!),
     * FINISHED->stop (mutating elapsed time), RUNNING->start (wiping timer mid-workout),
     * RUNNING->warmup (timer keeps ticking in WARMUP), and SCHEDULED->stop!
     */
    @Test
    void timer_invalidStateTransitions_mustBeRejected() throws Exception {
        long divId = createDivision("TimerSmDiv", 1);
        long arenaId = createArena("TimerSmArena", 4);
        long workoutId = createSimpleWorkout(divId, "TimerSm WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        // 1. SCHEDULED -> stop (cannot stop a heat that never started!)
        mockMvc.perform(post("/api/v1/heats/{id}/timer/stop", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().is4xxClientError());

        // Start heat properly
        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());

        // 2. RUNNING -> start (double start must NOT wipe timerStartedAt mid-workout!)
        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().is4xxClientError());

        // 3. RUNNING -> warmup (cannot revert running heat to warmup!)
        mockMvc.perform(post("/api/v1/heats/{id}/timer/warmup", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().is4xxClientError());

        // Stop properly -> FINISHED
        mockMvc.perform(post("/api/v1/heats/{id}/timer/stop", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());

        // 4. FINISHED -> stop (double stop must NOT overwrite timerStoppedAt!)
        mockMvc.perform(post("/api/v1/heats/{id}/timer/stop", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().is4xxClientError());

        // Complete properly -> COMPLETED
        mockMvc.perform(post("/api/v1/heats/{id}/timer/complete", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk());

        // 5. COMPLETED -> start (must be rejected!)
        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().is4xxClientError());

        // 6. COMPLETED -> warmup (must be rejected!)
        mockMvc.perform(post("/api/v1/heats/{id}/timer/warmup", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().is4xxClientError());

        // 7. COMPLETED -> stop (must be rejected!)
        mockMvc.perform(post("/api/v1/heats/{id}/timer/stop", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().is4xxClientError());
    }

    /**
     * BUG REPRODUCTION: HeatService.controlTimer("complete") while PAUSED sets timerStoppedAt=now
     * instead of timerPausedAt and never clears timerPausedAt — erroneously adding the entire paused
     * duration to the final elapsed workout time!
     */
    @Test
    void timer_pausedThenComplete_mustPreservePausedElapsedAndClearPausedAt() throws Exception {
        long divId = createDivision("PauseCompleteDiv", 1);
        long arenaId = createArena("PauseCompleteArena", 4);
        long workoutId = createSimpleWorkout(divId, "PC WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        postTimer(heatId, "start?countdownSeconds=0");
        Thread.sleep(150);
        JsonNode paused = postTimer(heatId, "pause");
        long elapsedAtPause = paused.get("timer").get("elapsedMillis").asLong();

        // Remain paused for 450ms, then complete directly
        Thread.sleep(450);
        MvcResult completeRes = mockMvc.perform(post("/api/v1/heats/{id}/timer/complete", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andReturn();

        // Either PAUSED -> complete is rejected (requiring stop first) OR elapsed stays equal to elapsedAtPause
        if (completeRes.getResponse().getStatus() == 200) {
            JsonNode completed = objectMapper.readTree(completeRes.getResponse().getContentAsString());
            assertThat(completed.get("timer").get("elapsedMillis").asLong())
                    .as("Completing a PAUSED heat must NOT count the 450ms paused time as workout time")
                    .isEqualTo(elapsedAtPause);
            assertThat(completed.get("timer").get("timerPausedAt").isNull())
                    .as("timerPausedAt must be cleared on COMPLETED heat")
                    .isTrue();
        } else {
            assertThat(completeRes.getResponse().getStatus()).isIn(400, 409);
        }
    }

    /**
     * BUG REPRODUCTION: HeatService.controlTimer("running") while PAUSED switches status to RUNNING
     * without adding paused time to accumulatedPausedMillis and leaves timerPausedAt non-null!
     */
    @Test
    void timer_pausedThenRunning_mustRejectOrAccountForPausedDuration() throws Exception {
        long divId = createDivision("PauseRunDiv", 1);
        long arenaId = createArena("PauseRunArena", 4);
        long workoutId = createSimpleWorkout(divId, "PR WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        postTimer(heatId, "start?countdownSeconds=0");
        Thread.sleep(150);
        JsonNode paused = postTimer(heatId, "pause");
        long elapsedAtPause = paused.get("timer").get("elapsedMillis").asLong();

        Thread.sleep(450);
        MvcResult runningRes = mockMvc.perform(post("/api/v1/heats/{id}/timer/running", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andReturn();

        if (runningRes.getResponse().getStatus() == 200) {
            JsonNode running = objectMapper.readTree(runningRes.getResponse().getContentAsString());
            assertThat(running.get("timer").get("timerPausedAt").isNull())
                    .as("timerPausedAt must be null once running")
                    .isTrue();
            assertThat(running.get("timer").get("elapsedMillis").asLong())
                    .as("Calling 'running' from PAUSED must NOT add the 450ms pause to elapsed time")
                    .isLessThan(elapsedAtPause + 150L);
        } else {
            assertThat(runningRes.getResponse().getStatus()).isIn(400, 409);
        }
    }

    /**
     * BUG REPRODUCTION: Starting a SCHEDULED heat via `/timer/running` never transitions occupied
     * WAITING lanes to ACTIVE (unlike `/timer/start`), and calling `/timer/running` during COUNTDOWN
     * produces RUNNING status with negative elapsedMillis!
     */
    @Test
    void timer_runningAction_activatesLanesFromScheduledAndCannotSkipIntoNegativeElapsed() throws Exception {
        long divId = createDivision("RunningActionDiv", 1);
        long arenaId = createArena("RunningActionArena", 4);
        long workoutId = createSimpleWorkout(divId, "RA WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Ath 1");

        long h1 = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 10).get("id").asLong();
        assignLane(h1, 1, p1, null);

        JsonNode startedViaRunning = postTimer(h1, "running");
        assertThat(startedViaRunning.get("timer").get("status").asText()).isEqualTo("RUNNING");
        assertThat(findLane(startedViaRunning, 1).get("liveStatus").asText())
                .as("Starting heat via 'running' must activate occupied WAITING lanes")
                .isEqualTo("ACTIVE");

        // Second heat: start with 30s countdown, then call 'running' immediately -> elapsed must NOT be negative while RUNNING!
        long h2 = createHeat(workoutId, arenaId, 2, "2026-12-01T09:30:00", 15, 30).get("id").asLong();
        postTimer(h2, "start?countdownSeconds=30");
        MvcResult skipCountdown = mockMvc.perform(post("/api/v1/heats/{id}/timer/running", h2)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andReturn();
        if (skipCountdown.getResponse().getStatus() == 200) {
            JsonNode h2Running = objectMapper.readTree(skipCountdown.getResponse().getContentAsString());
            assertThat(h2Running.get("timer").get("elapsedMillis").asLong())
                    .as("Heat in RUNNING status must not have negative elapsedMillis")
                    .isGreaterThanOrEqualTo(0L);
        } else {
            assertThat(skipCountdown.getResponse().getStatus()).isIn(400, 409);
        }
    }

    /**
     * BUG REPRODUCTION: Heat has no @Version or pessimistic lock, so concurrent `resume` requests
     * from multiple threads can BOTH succeed and double-count `accumulatedPausedMillis`!
     */
    @Test
    void timer_concurrentResumeFromMultipleThreads_mustSucceedExactlyOnceWithoutDoubleCountingPause() throws Exception {
        long divId = createDivision("ConcTimerDiv", 1);
        long arenaId = createArena("ConcTimerArena", 4);
        long workoutId = createSimpleWorkout(divId, "ConcTimer WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            // Repeat 3 rounds to guarantee hitting the race window deterministically
            for (int round = 0; round < 3; round++) {
                postTimer(heatId, "reset");
                postTimer(heatId, "start?countdownSeconds=0");
                Thread.sleep(50);
                postTimer(heatId, "pause");
                Thread.sleep(300);

                int threads = 8;
                CyclicBarrier barrier = new CyclicBarrier(threads);
                List<Future<Integer>> futures = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    futures.add(pool.submit(() -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        HttpRequest req = HttpRequest.newBuilder()
                                .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/timer/resume"))
                                .header("X-API-Key", HEAD_JUDGE_KEY)
                                .POST(HttpRequest.BodyPublishers.noBody())
                                .build();
                        return http.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
                    }));
                }

                int successCount = 0;
                int serverErrorCount = 0;
                for (Future<Integer> f : futures) {
                    int code = f.get(10, TimeUnit.SECONDS);
                    if (code == 200) successCount++;
                    if (code >= 500) serverErrorCount++;
                }

                JsonNode after = getJson("/api/v1/heats/" + heatId, ADMIN_KEY);
                long accumulated = after.get("timer").get("accumulatedPausedMillis").asLong();

                assertThat(serverErrorCount)
                        .as("Round %d: concurrent resume must not cause HTTP 500", round)
                        .isZero();
                assertThat(successCount)
                        .as("Round %d: exactly ONE concurrent resume must succeed (got %d, accumulatedPausedMillis=%d)",
                                round, successCount, accumulated)
                        .isEqualTo(1);
                assertThat(accumulated)
                        .as("Round %d: accumulatedPausedMillis must not be double-counted (~300ms expected)", round)
                        .isLessThan(580L);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // =========================================================================
    // 5. LIVE JUDGING, LIVE RANKINGS & STOMP WEBSOCKET STRESS
    // =========================================================================

    @Test
    void liveJudging_12ConcurrentJudgesDifferentLanes_stompAndRest_noErrorsNoLostUpdates() throws Exception {
        int laneCount = 12;
        int updatesPerLane = 15;
        long divId = createDivision("Stress12Div", 1);
        long arenaId = createArena("Stress12Arena", laneCount);
        long workoutId = createSimpleWorkout(divId, "Stress12 AMRAP", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);

        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        for (int lane = 1; lane <= laneCount; lane++) {
            long pId = createParticipant(divId, "Athlete-" + lane);
            long jId = createJudge("Judge", "L" + lane, "J-S" + lane, false, true);
            assignLane(heatId, lane, pId, jId);
        }
        postTimer(heatId, "start?countdownSeconds=0");

        // Subscribe a spectator STOMP client to observe live heat broadcasts
        BlockingQueue<HeatResponse> spectatorQueue = new LinkedBlockingQueue<>();
        StompSession spectator = connectStomp(null, null);
        spectator.subscribe("/topic/heats/" + heatId, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return HeatResponse.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                spectatorQueue.offer((HeatResponse) payload);
            }
        });
        Thread.sleep(200);

        List<StompSession> judgeSessions = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(laneCount);
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        AtomicInteger failures = new AtomicInteger(0);
        try {
            // Connect 6 STOMP judge sessions for lanes 1..6
            for (int lane = 1; lane <= 6; lane++) {
                judgeSessions.add(connectStomp(JUDGE_KEY, "J-S" + lane));
            }

            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<?>> tasks = new ArrayList<>();

            // Lanes 1..6 via STOMP
            for (int i = 0; i < 6; i++) {
                final int laneNum = i + 1;
                final StompSession sess = judgeSessions.get(i);
                tasks.add(pool.submit(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        for (int u = 0; u < updatesPerLane; u++) {
                            sess.send("/app/heats/" + heatId + "/lanes/" + laneNum + "/update",
                                    new LiveLaneUpdateRequest(LaneLiveStatus.ACTIVE, 0, 1, 0,
                                            null, 1, null, null, null, null, null, "J-S" + laneNum));
                            Thread.sleep(15);
                        }
                    } catch (Exception e) {
                        failures.incrementAndGet();
                    }
                }));
            }

            // Lanes 7..12 via real HTTP REST
            for (int lane = 7; lane <= laneCount; lane++) {
                final int laneNum = lane;
                tasks.add(pool.submit(() -> {
                    try {
                        startGate.await(5, TimeUnit.SECONDS);
                        for (int u = 0; u < updatesPerLane; u++) {
                            HttpRequest req = HttpRequest.newBuilder()
                                    .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/lanes/" + laneNum + "/live-update"))
                                    .header("X-API-Key", JUDGE_KEY)
                                    .header("X-Judge-Code", "J-S" + laneNum)
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString("{\"repDelta\":1}"))
                                    .build();
                            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                            if (resp.statusCode() != 200) {
                                failures.incrementAndGet();
                            }
                        }
                    } catch (Exception e) {
                        failures.incrementAndGet();
                    }
                }));
            }

            startGate.countDown();
            for (Future<?> f : tasks) {
                f.get(30, TimeUnit.SECONDS);
            }

            // Wait for asynchronous STOMP frames to finish processing
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                JsonNode state = getJson("/api/v1/heats/" + heatId + "/live", ADMIN_KEY);
                boolean allDone = true;
                for (int l = 1; l <= laneCount; l++) {
                    if (findLane(state, l).get("currentReps").asInt() < updatesPerLane) {
                        allDone = false;
                        break;
                    }
                }
                if (allDone) break;
                Thread.sleep(100);
            }

            assertThat(failures.get()).as("No HTTP/STOMP errors across 12 concurrent judges").isZero();
            assertThat(spectatorQueue.size()).as("Spectator STOMP client must receive live broadcasts").isGreaterThan(0);

            JsonNode finalHeat = getJson("/api/v1/heats/" + heatId + "/live", ADMIN_KEY);
            for (int lane = 1; lane <= laneCount; lane++) {
                assertThat(findLane(finalHeat, lane).get("currentReps").asInt())
                        .as("Lane %d must have exact %d reps after concurrent judging", lane, updatesPerLane)
                        .isEqualTo(updatesPerLane);
            }
        } finally {
            pool.shutdownNow();
            spectator.disconnect();
            for (StompSession s : judgeSessions) {
                if (s.isConnected()) s.disconnect();
            }
        }
    }

    /**
     * BUG REPRODUCTION (CRITICAL CONCURRENCY): LiveJudgingService.updateLaneLive() performs a
     * non-atomic read-modify-write on HeatLane without @Version, PESSIMISTIC_WRITE, or atomic SQL
     * increment. When concurrent requests send repDelta=+1 and noRepDelta=+1 to the SAME lane,
     * updates are silently lost!
     */
    @Test
    void liveJudging_concurrentUpdatesOnSameLane_mustNotLoseRepOrNoRepDeltas() throws Exception {
        long divId = createDivision("SameLaneDiv", 1);
        long arenaId = createArena("SameLaneArena", 2);
        long workoutId = createSimpleWorkout(divId, "SameLane AMRAP", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long p1 = createParticipant(divId, "Contested Athlete");
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        postTimer(heatId, "start?countdownSeconds=0");

        int threads = 10;
        int incrementsPerThread = 10;
        int expectedTotal = threads * incrementsPerThread;

        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicInteger serverErrors = new AtomicInteger(0);
        AtomicInteger acceptedCount = new AtomicInteger(0);

        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                        for (int i = 0; i < incrementsPerThread; i++) {
                            HttpRequest req = HttpRequest.newBuilder()
                                    .uri(URI.create("http://localhost:" + port + "/api/v1/heats/" + heatId + "/lanes/1/live-update"))
                                    .header("X-API-Key", JUDGE_KEY)
                                    .header("Content-Type", "application/json")
                                    .POST(HttpRequest.BodyPublishers.ofString("{\"repDelta\":1,\"noRepDelta\":1}"))
                                    .build();
                            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                            if (resp.statusCode() == 200) {
                                acceptedCount.incrementAndGet();
                            } else if (resp.statusCode() >= 500) {
                                serverErrors.incrementAndGet();
                            }
                        }
                    } catch (Exception e) {
                        serverErrors.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(30, TimeUnit.SECONDS);
            }

            JsonNode heatAfter = getJson("/api/v1/heats/" + heatId + "/live", ADMIN_KEY);
            JsonNode lane1 = findLane(heatAfter, 1);

            assertThat(serverErrors.get()).as("Concurrent same-lane updates must not fail with 500").isZero();
            assertThat(acceptedCount.get()).isEqualTo(expectedTotal);
            assertThat(lane1.get("currentReps").asInt())
                    .as("All %d concurrent +1 repDeltas must be preserved (no lost updates!)", expectedTotal)
                    .isEqualTo(expectedTotal);
            assertThat(lane1.get("noRepCount").asInt())
                    .as("All %d concurrent +1 noRepDeltas must be preserved (no lost updates!)", expectedTotal)
                    .isEqualTo(expectedTotal);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * BUG REPRODUCTION (SINGLE-JUDGE STOMP DATA LOSS): Even a SINGLE judge sending rapid
     * sequential `+1` rep taps over ONE STOMP session loses ~30% of reps because Spring's
     * clientInboundChannel processes consecutive frames concurrently across threads while
     * LiveJudgingService.updateLaneLive() performs a non-atomic read-modify-write!
     */
    @Test
    void liveJudging_singleJudgeRapidStompRepTaps_mustNotLoseReps() throws Exception {
        long divId = createDivision("SingleStompDiv", 1);
        long arenaId = createArena("SingleStompArena", 2);
        long workoutId = createSimpleWorkout(divId, "SingleStomp AMRAP", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long p1 = createParticipant(divId, "Fast Burpee Athlete");
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        postTimer(heatId, "start?countdownSeconds=0");

        int taps = 25;
        StompSession judgeSession = connectStomp(JUDGE_KEY, null);
        try {
            for (int i = 0; i < taps; i++) {
                judgeSession.send("/app/heats/" + heatId + "/lanes/1/update",
                        new LiveLaneUpdateRequest(LaneLiveStatus.ACTIVE, 0, 1, 0,
                                null, 1, null, null, null, null, null, null));
            }

            // Wait until processing settles (no rep change for 400ms)
            int lastReps = -1;
            long stableSince = System.currentTimeMillis();
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                int current = findLane(getJson("/api/v1/heats/" + heatId + "/live", ADMIN_KEY), 1).get("currentReps").asInt();
                if (current == taps) {
                    lastReps = current;
                    break;
                }
                if (current != lastReps) {
                    lastReps = current;
                    stableSince = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - stableSince >= 400) {
                    break;
                }
                Thread.sleep(50);
            }

            assertThat(lastReps)
                    .as("Single judge sending %d sequential +1 STOMP rep taps must preserve all %d reps", taps, taps)
                    .isEqualTo(taps);
        } finally {
            if (judgeSession.isConnected()) judgeSession.disconnect();
        }
    }

    @Test
    void liveJudging_negativeRepDeltaUndo_decrementsCleanlyWithZeroFloor() throws Exception {
        long divId = createDivision("UndoDiv", 1);
        long arenaId = createArena("UndoArena", 2);
        long workoutId = createSimpleWorkout(divId, "Undo AMRAP", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long p1 = createParticipant(divId, "Undo Athlete");
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        postTimer(heatId, "start?countdownSeconds=0");

        pushLiveUpdate(heatId, 1, "{\"repDelta\": 5}");
        JsonNode afterUndo = pushLiveUpdate(heatId, 1, "{\"repDelta\": -2}");
        assertThat(findLane(afterUndo, 1).get("currentReps").asInt()).isEqualTo(3);

        JsonNode afterOverUndo = pushLiveUpdate(heatId, 1, "{\"repDelta\": -10}");
        assertThat(findLane(afterOverUndo, 1).get("currentReps").asInt()).isEqualTo(0);
    }

    /**
     * BUG REPRODUCTION: LiveJudgingService.updateLaneLive() accepts negative currentWeight,
     * negative tiebreakSeconds, negative finishTimeSeconds (allowing -5s to rank #1!), and
     * silently resets existing reps to 0 when negative currentReps is passed instead of 400!
     */
    @Test
    void liveJudging_negativeValues_weightTiebreakFinishTimeAndCurrentReps_mustBeRejectedWith400() throws Exception {
        long divId = createDivision("NegLiveDiv", 1);
        long arenaId = createArena("NegLiveArena", 4);
        long workoutId = createSimpleWorkout(divId, "NegLive WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Ath 1");
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        postTimer(heatId, "start?countdownSeconds=0");

        // Record valid 40 reps first
        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentReps\": 40}"))
                .andExpect(status().isOk());

        // Negative absolute values MUST be rejected with 400 Bad Request
        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentReps\": -10}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"currentWeight\": -100.5}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tiebreakSeconds\": -15.0}"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"liveStatus\":\"FINISHED\",\"finishTimeSeconds\": -5.0}"))
                .andExpect(status().isBadRequest());
    }

    /**
     * BUG REPRODUCTION: LiveJudgingService.updateLaneLive() never checks heat.getStatus(),
     * allowing judges to record reps and finish times on a SCHEDULED (not started) or COMPLETED heat!
     */
    @Test
    void liveJudging_onScheduledOrCompletedHeat_mustBeRejectedWith4xx() throws Exception {
        long divId = createDivision("HeatGuardDiv", 1);
        long arenaId = createArena("HeatGuardArena", 2);
        long workoutId = createSimpleWorkout(divId, "Guard WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long p1 = createParticipant(divId, "Ath 1");
        long heatId = createHeat(workoutId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);

        // Heat is still SCHEDULED -> live rep update must be rejected!
        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repDelta\": 10}"))
                .andExpect(status().is4xxClientError());

        // Start, stop, complete -> COMPLETED heat must also reject live updates!
        postTimer(heatId, "start?countdownSeconds=0");
        postTimer(heatId, "stop");
        postTimer(heatId, "complete");

        mockMvc.perform(post("/api/v1/heats/{id}/lanes/1/live-update", heatId)
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repDelta\": 5}"))
                .andExpect(status().is4xxClientError());
    }

    /**
     * BUG REPRODUCTION (WRONG RANKS): HeatService.compareLiveLaneProgress() lines 580-583 return 0
     * whenever EITHER lane's lastTiebreakSeconds is null, violating transitivity so [180s, null, 120s]
     * all receive liveRank=1!
     */
    @Test
    void liveRanking_mixedNullAndNonNullTiebreak_3Lanes_mustRankTransitively() throws Exception {
        long divSmall = createDivision("TiebreakSmallDiv", 1);
        long arenaSmall = createArena("TiebreakSmallArena", 3);
        long wSmall = createSimpleWorkout(divSmall, "TB Small", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long hSmall = createHeat(wSmall, arenaSmall, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        for (int i = 1; i <= 3; i++) {
            assignLane(hSmall, i, createParticipant(divSmall, "TB-S-" + i), null);
        }
        postTimer(hSmall, "start?countdownSeconds=0");

        // Deliberate order: Lane 1 = 180s, Lane 2 = null, Lane 3 = 120s
        pushLiveUpdate(hSmall, 1, "{\"currentReps\":100,\"tiebreakSeconds\":180}");
        pushLiveUpdate(hSmall, 2, "{\"currentReps\":100}");
        pushLiveUpdate(hSmall, 3, "{\"currentReps\":100,\"tiebreakSeconds\":120}");

        JsonNode smallLive = getJson("/api/v1/heats/" + hSmall + "/live", ADMIN_KEY);
        assertThat(findLane(smallLive, 3).get("liveRank").asInt())
                .as("Lane 3 (100 reps, 120s tiebreak) must be rank #1")
                .isEqualTo(1);
        assertThat(findLane(smallLive, 1).get("liveRank").asInt())
                .as("Lane 1 (100 reps, 180s tiebreak) must be rank #2")
                .isEqualTo(2);
        assertThat(findLane(smallLive, 2).get("liveRank").asInt())
                .as("Lane 2 (100 reps, no tiebreak) must be rank #3, NOT tied #1")
                .isEqualTo(3);
    }

    /**
     * BUG REPRODUCTION (CRITICAL TIMSORT CRASH): HeatService.compareLiveLaneProgress() lines 580-583
     * violate Comparator transitivity on mixed null/non-null lastTiebreakSeconds, causing Java TimSort
     * to throw `IllegalArgumentException: Comparison method violates its general contract!` (mapped to
     * HTTP 400 by GlobalExceptionHandler), completely breaking GET /heats/{id}/live on 32+ lanes!
     */
    @Test
    void liveRanking_mixedNullAndNonNullTiebreak_32Lanes_mustNotCrashTimSort() throws Exception {
        // Two sorted runs of 16 lanes (total 32) that trigger TimSort mergeLo contract violation
        // because compare(null, x) == 0 violates transitivity:
        // Run 1 (lanes 1..16): [100 x 15, 200]
        // Run 2 (lanes 17..32): [50 x 14, null, 150]
        int bigLaneCount = 32;
        long divBig = createDivision("TiebreakBigDiv", 1);
        long arenaBig = createArena("TiebreakBigArena", bigLaneCount);
        long wBig = createSimpleWorkout(divBig, "TB Big", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long hBig = createHeat(wBig, arenaBig, 1, "2026-12-01T10:00:00", 15, 0).get("id").asLong();
        for (int i = 1; i <= bigLaneCount; i++) {
            assignLane(hBig, i, createParticipant(divBig, "TB-B-" + i), null);
        }
        postTimer(hBig, "start?countdownSeconds=0");

        for (int lane = 1; lane <= bigLaneCount; lane++) {
            BigDecimal tb;
            if (lane <= 15) {
                tb = BigDecimal.valueOf(100);
            } else if (lane == 16) {
                tb = BigDecimal.valueOf(200);
            } else if (lane <= 30) {
                tb = BigDecimal.valueOf(50);
            } else if (lane == 31) {
                tb = null;
            } else {
                tb = BigDecimal.valueOf(150);
            }
            jdbcTemplate.update(
                    "UPDATE heat_lane SET live_status = 'ACTIVE', current_reps = 100, last_tiebreak_seconds = ? WHERE heat_id = ? AND lane_number = ?",
                    tb, hBig, lane);
        }

        mockMvc.perform(get("/api/v1/heats/{id}/live", hBig))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes", hasSize(bigLaneCount)));
    }

    /**
     * BUG REPRODUCTION: HeatService.compareLiveLaneProgress() ranks ALL FINISHED lanes solely by
     * lowest finishTimeSeconds, ignoring WorkoutBlock ScoreType!
     * In AMRAP (REPS): 120 reps finishing at 600.1s wrongly beats 200 reps finishing at 600.5s!
     */
    @Test
    void liveRanking_amrap_finishedLanesMustRankByRepsNotFinishTime() throws Exception {
        long divId = createDivision("LiveRankAmrapDiv", 1);
        long arenaId = createArena("LiveRankAmrapArena", 4);
        long p1 = createParticipant(divId, "Ath 1");
        long p2 = createParticipant(divId, "Ath 2");

        long amrapWod = createSimpleWorkout(divId, "AMRAP 10", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long amrapHeat = createHeat(amrapWod, arenaId, 1, "2026-12-01T09:00:00", 10, 0).get("id").asLong();
        assignLane(amrapHeat, 1, p1, null);
        assignLane(amrapHeat, 2, p2, null);
        postTimer(amrapHeat, "start?countdownSeconds=0");

        pushLiveUpdate(amrapHeat, 1, "{\"liveStatus\":\"FINISHED\",\"currentReps\":200,\"finishTimeSeconds\":600.5}");
        pushLiveUpdate(amrapHeat, 2, "{\"liveStatus\":\"FINISHED\",\"currentReps\":120,\"finishTimeSeconds\":600.1}");

        JsonNode amrapLive = getJson("/api/v1/heats/" + amrapHeat + "/live", ADMIN_KEY);
        assertThat(findLane(amrapLive, 1).get("liveRank").asInt())
                .as("AMRAP: 200 reps must rank #1 ahead of 120 reps regardless of finishTimeSeconds")
                .isEqualTo(1);
        assertThat(findLane(amrapLive, 2).get("liveRank").asInt())
                .as("AMRAP: 120 reps must rank #2")
                .isEqualTo(2);
    }

    /**
     * BUG REPRODUCTION: HeatService.compareLiveLaneProgress() ranks FINISHED lanes ahead of ACTIVE
     * lanes by finishTimeSeconds, even on FOR_WEIGHT workouts!
     * Result: 100kg FINISHED at 200s wrongly ranks #1 ahead of 140kg FINISHED at 290s and 150kg ACTIVE!
     */
    @Test
    void liveRanking_forWeight_mustRankByWeightNotFinishTime() throws Exception {
        long divId = createDivision("LiveRankWeightDiv", 1);
        long arenaId = createArena("LiveRankWeightArena", 4);
        long p1 = createParticipant(divId, "Ath 1");
        long p2 = createParticipant(divId, "Ath 2");
        long p3 = createParticipant(divId, "Ath 3");

        long weightWod = createSimpleWorkout(divId, "1RM Clean", 1, WorkoutBlockType.FOR_WEIGHT, ScoreType.WEIGHT);
        long weightHeat = createHeat(weightWod, arenaId, 1, "2026-12-01T10:00:00", 10, 0).get("id").asLong();
        assignLane(weightHeat, 1, p1, null);
        assignLane(weightHeat, 2, p2, null);
        assignLane(weightHeat, 3, p3, null);
        postTimer(weightHeat, "start?countdownSeconds=0");

        pushLiveUpdate(weightHeat, 1, "{\"liveStatus\":\"ACTIVE\",\"currentWeight\":150}");
        pushLiveUpdate(weightHeat, 2, "{\"liveStatus\":\"FINISHED\",\"currentWeight\":100,\"finishTimeSeconds\":200}");
        pushLiveUpdate(weightHeat, 3, "{\"liveStatus\":\"FINISHED\",\"currentWeight\":140,\"finishTimeSeconds\":290}");

        JsonNode weightLive = getJson("/api/v1/heats/" + weightHeat + "/live", ADMIN_KEY);
        assertThat(findLane(weightLive, 1).get("liveRank").asInt())
                .as("FOR_WEIGHT: 150kg (ACTIVE) must rank #1 ahead of lighter FINISHED lifts")
                .isEqualTo(1);
        assertThat(findLane(weightLive, 3).get("liveRank").asInt())
                .as("FOR_WEIGHT: 140kg must rank #2")
                .isEqualTo(2);
        assertThat(findLane(weightLive, 2).get("liveRank").asInt())
                .as("FOR_WEIGHT: 100kg must rank #3 even though it finished earliest")
                .isEqualTo(3);
    }

    @Test
    void liveRanking_forTime_orderingAndTiedFinishes() throws Exception {
        long divId = createDivision("ForTimeDiv", 1);
        long arenaId = createArena("ForTimeArena", 6);
        long wod = createSimpleWorkout(divId, "Fran", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long heatId = createHeat(wod, arenaId, 1, "2026-12-01T09:00:00", 10, 0).get("id").asLong();

        for (int i = 1; i <= 6; i++) {
            assignLane(heatId, i, createParticipant(divId, "FT-" + i), null);
        }
        postTimer(heatId, "start?countdownSeconds=0");

        // Lane 1 & Lane 2 tie at 180s FINISHED (rank 1, 1); Lane 3 FINISHED 200s (rank 3);
        // Lane 4 ACTIVE 80 reps (rank 4); Lane 5 DNF (rank 5); Lane 6 DNS (rank 6)
        pushLiveUpdate(heatId, 1, "{\"liveStatus\":\"FINISHED\",\"finishTimeSeconds\":180}");
        pushLiveUpdate(heatId, 2, "{\"liveStatus\":\"FINISHED\",\"finishTimeSeconds\":180}");
        pushLiveUpdate(heatId, 3, "{\"liveStatus\":\"FINISHED\",\"finishTimeSeconds\":200}");
        pushLiveUpdate(heatId, 4, "{\"liveStatus\":\"ACTIVE\",\"currentReps\":80}");
        pushLiveUpdate(heatId, 5, "{\"liveStatus\":\"DNF\",\"currentReps\":30}");
        pushLiveUpdate(heatId, 6, "{\"liveStatus\":\"DNS\"}");

        JsonNode live = getJson("/api/v1/heats/" + heatId + "/live", ADMIN_KEY);
        assertThat(findLane(live, 1).get("liveRank").asInt()).isEqualTo(1);
        assertThat(findLane(live, 2).get("liveRank").asInt()).isEqualTo(1);
        assertThat(findLane(live, 3).get("liveRank").asInt()).isEqualTo(3);
        assertThat(findLane(live, 4).get("liveRank").asInt()).isEqualTo(4);
        assertThat(findLane(live, 5).get("liveRank").asInt()).isEqualTo(5);
        assertThat(findLane(live, 6).get("liveRank").asInt()).isEqualTo(6);
    }

    /**
     * BUG REPRODUCTION: Finalize-lane-to-Score flow (`ScoreService.submitOrUpdate` lines 104-108)
     * never validates that `heatLaneId` belongs to the submitted `participant` or `workout`!
     */
    @Test
    void finalizeLaneToScore_mustRejectHeatLaneBelongingToWrongParticipantOrWrongWorkout() throws Exception {
        long divId = createDivision("FinalizeDiv", 1);
        long arenaId = createArena("FinalizeArena", 4);
        JsonNode w1 = createWorkoutJson(divId, "W1", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        JsonNode w2 = createWorkoutJson(divId, "W2", 2, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long w1Id = w1.get("id").asLong();
        long b1Id = w1.get("blocks").get(0).get("id").asLong();
        long b2Id = w2.get("blocks").get(0).get("id").asLong();

        long p1 = createParticipant(divId, "Ath 1");
        long p2 = createParticipant(divId, "Ath 2");
        long heat1Id = createHeat(w1Id, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heat1Id, 1, p1, null);
        assignLane(heat1Id, 2, p2, null);
        postTimer(heat1Id, "start?countdownSeconds=0");

        JsonNode heat1Live = pushLiveUpdate(heat1Id, 1, "{\"liveStatus\":\"FINISHED\",\"finishTimeSeconds\":245.5,\"noRepDelta\":2}");
        long p1LaneId = findLane(heat1Live, 1).get("id").asLong();

        // Valid finalize: p1's score on b1 referencing p1's lane on w1
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "participantId": %d,
                                  "workoutBlockId": %d,
                                  "heatLaneId": %d,
                                  "outcome": "COMPLETED",
                                  "timeSeconds": 245.5,
                                  "noRepCount": 2
                                }
                                """.formatted(p1, b1Id, p1LaneId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.heatLaneId").value(p1LaneId));

        // Invalid: p2's score referencing p1's heatLaneId -> MUST return 400!
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "participantId": %d,
                                  "workoutBlockId": %d,
                                  "heatLaneId": %d,
                                  "outcome": "COMPLETED",
                                  "timeSeconds": 260
                                }
                                """.formatted(p2, b1Id, p1LaneId)))
                .andExpect(status().isBadRequest());

        // Invalid: p1's score on Workout 2 referencing Workout 1's heatLaneId -> MUST return 400!
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "participantId": %d,
                                  "workoutBlockId": %d,
                                  "heatLaneId": %d,
                                  "outcome": "COMPLETED",
                                  "reps": 180
                                }
                                """.formatted(p1, b2Id, p1LaneId)))
                .andExpect(status().isBadRequest());
    }

    /**
     * BUG REPRODUCTION: LiveScoringWsController.handleJudgeNote lacks `@Valid` on `@Payload`,
     * so sending a blank JudgeNoteRequest over STOMP `/app/judge-notes` persists an empty note
     * to the DB and broadcasts it to all judges!
     */
    @Test
    void stomp_blankJudgeNotePayload_mustBeRejectedNotPersistedAndBroadcast() throws Exception {
        BlockingQueue<JudgeNoteResponse> received = new LinkedBlockingQueue<>();
        StompSession judgeSession = connectStomp(JUDGE_KEY, null);
        try {
            judgeSession.subscribe("/topic/judge-notes", new StompFrameHandler() {
                @Override
                public Type getPayloadType(StompHeaders headers) {
                    return JudgeNoteResponse.class;
                }

                @Override
                public void handleFrame(StompHeaders headers, Object payload) {
                    received.offer((JudgeNoteResponse) payload);
                }
            });
            Thread.sleep(200);

            judgeSession.send("/app/judge-notes", new JudgeNoteRequest(null, null, "   ", false, "Judge", null));

            JudgeNoteResponse note = received.poll(1, TimeUnit.SECONDS);
            assertThat(note)
                    .as("Blank judge note sent over STOMP must be rejected, not broadcast")
                    .isNull();

            JsonNode storedNotes = getJson("/api/v1/judge-notes", JUDGE_KEY);
            assertThat(storedNotes)
                    .as("Blank judge note sent over STOMP must NOT be persisted in DB")
                    .isEmpty();
        } finally {
            if (judgeSession.isConnected()) judgeSession.disconnect();
        }
    }

    /**
     * BUG REPRODUCTION (SECURITY / INTEGRITY): StompAuthChannelInterceptor only guards `/app/...`
     * on STOMP SEND frames, allowing an UNAUTHENTICATED PUBLIC client to SEND spoofed frames
     * directly to `/topic/broadcast` or `/topic/heats/{id}` and broadcast them to all overlays!
     */
    @Test
    void stomp_unauthenticatedPublicClient_mustNotSendDirectlyToTopics() throws Exception {
        BlockingQueue<Map<?, ?>> victimReceived = new LinkedBlockingQueue<>();
        StompSession victimOverlay = connectStomp(null, null);
        StompSession publicAttacker = connectStomp(null, null);
        try {
            victimOverlay.subscribe("/topic/broadcast", new StompFrameHandler() {
                @Override
                public Type getPayloadType(StompHeaders headers) {
                    return Map.class;
                }

                @Override
                public void handleFrame(StompHeaders headers, Object payload) {
                    victimReceived.offer((Map<?, ?>) payload);
                }
            });
            Thread.sleep(200);

            // Public unauthenticated client sends a forged payload directly to /topic/broadcast
            publicAttacker.send("/topic/broadcast", Map.of("spoofed", true, "tickerText", "HACKED OVERLAY"));

            Map<?, ?> received = victimReceived.poll(1, TimeUnit.SECONDS);
            assertThat(received)
                    .as("Unauthenticated STOMP clients must NEVER be able to publish directly to /topic/**")
                    .isNull();
        } finally {
            if (victimOverlay.isConnected()) victimOverlay.disconnect();
            if (publicAttacker.isConnected()) publicAttacker.disconnect();
        }
    }

    // =========================================================================
    // 6. BROADCAST, SPEAKER BRIEFING, ANNOUNCEMENTS, JUDGE NOTES & FK DELETIONS
    // =========================================================================

    @Test
    void broadcast_allScenes_overlayPayloadTop10CapAndWebsocketPush() throws Exception {
        long divId = createDivision("BroadcastDiv", 1);
        long arenaId = createArena("BroadcastArena", 6);
        JsonNode w1 = createWorkoutJson(divId, "Broadcast WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long w1Id = w1.get("id").asLong();
        long b1Id = w1.get("blocks").get(0).get("id").asLong();

        // Create 15 participants & scores to verify top10Leaderboard caps at 10
        for (int i = 1; i <= 15; i++) {
            long pId = createParticipant(divId, String.format("BcastAth-%02d", i));
            submitRepsScore(pId, b1Id, 100 + i * 5);
        }

        // Create 6 upcoming heats (overlay caps at 5), 1 running heat, 4 finished heats (overlay caps at 3)
        long runningHeat = createHeat(w1Id, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        postTimer(runningHeat, "start?countdownSeconds=0");

        for (int i = 2; i <= 7; i++) {
            createHeat(w1Id, arenaId, i, "2026-12-01T10:" + String.format("%02d", i) + ":00", 15, 0);
        }
        for (int i = 8; i <= 11; i++) {
            long fh = createHeat(w1Id, arenaId, i, "2026-12-01T08:" + String.format("%02d", i) + ":00", 15, 0).get("id").asLong();
            postTimer(fh, "start?countdownSeconds=0");
            Thread.sleep(20);
            postTimer(fh, "stop");
        }

        long sponsorSlide = createSlide("Rogue Sponsor", "SPONSOR", true, 1);
        long customSlide = createSlide("Lunch Break", "CUSTOM_MESSAGE", true, 2);

        BlockingQueue<BroadcastOverlayPayload> wsUpdates = new LinkedBlockingQueue<>();
        StompSession overlaySub = connectStomp(null, null);
        try {
            overlaySub.subscribe("/topic/broadcast", new StompFrameHandler() {
                @Override
                public Type getPayloadType(StompHeaders headers) {
                    return BroadcastOverlayPayload.class;
                }

                @Override
                public void handleFrame(StompHeaders headers, Object payload) {
                    wsUpdates.offer((BroadcastOverlayPayload) payload);
                }
            });
            Thread.sleep(200);

            BroadcastScene[] scenes = BroadcastScene.values();
            for (BroadcastScene scene : scenes) {
                Long slideId = (scene == BroadcastScene.CUSTOM_SLIDE) ? customSlide : sponsorSlide;
                mockMvc.perform(put("/api/v1/broadcast/state")
                                .header("X-API-Key", HEAD_JUDGE_KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("""
                                        {
                                          "activeScene": "%s",
                                          "activeHeatId": %d,
                                          "activeDivisionId": %d,
                                          "activeSlideId": %d,
                                          "tickerText": "Scene %s"
                                        }
                                        """.formatted(scene.name(), runningHeat, divId, slideId, scene.name())))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.activeScene").value(scene.name()));

                BroadcastOverlayPayload pushed = wsUpdates.poll(5, TimeUnit.SECONDS);
                assertThat(pushed).as("WebSocket /topic/broadcast must emit payload for scene " + scene).isNotNull();
                assertThat(pushed.state().activeScene()).isEqualTo(scene);
            }

            // Verify overlay caps and fields
            mockMvc.perform(get("/api/v1/broadcast/overlay"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.activeHeat.id").value(runningHeat))
                    .andExpect(jsonPath("$.upcomingHeats", hasSize(5)))
                    .andExpect(jsonPath("$.finishedHeats", hasSize(3)))
                    .andExpect(jsonPath("$.top10Leaderboard.standings", hasSize(10)))
                    .andExpect(jsonPath("$.divisionLeaders", hasSize(1)))
                    .andExpect(jsonPath("$.activeSlides", hasSize(2)));
        } finally {
            if (overlaySub.isConnected()) overlaySub.disconnect();
        }
    }

    /**
     * BUG REPRODUCTION: BroadcastService.updateState() does NOT validate activeHeatId/activeSlideId
     * before persisting, failing with a generic 409 DB FK violation instead of clean 404 Not Found!
     */
    @Test
    void broadcast_updateState_withNonExistentHeatOrSlide_mustReturn404Not409() throws Exception {
        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"activeScene":"LIVE_HEAT","activeHeatId":999999,"tickerText":"BAD-HEAT"}
                                """))
                .andExpect(status().isNotFound());

        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"activeScene":"SPONSOR_SLIDE","activeSlideId":999999,"tickerText":"BAD-SLIDE"}
                                """))
                .andExpect(status().isNotFound());
    }

    /**
     * BUG REPRODUCTION (PHANTOM STOMP BROADCAST ON ROLLBACK): BroadcastService.updateState() calls
     * messagingTemplate.convertAndSend("/topic/broadcast", payload) INSIDE @Transactional BEFORE
     * DB commit! When commit rolls back (e.g. invalid activeHeatId FK violation), OBS overlays on
     * /topic/broadcast STILL receive the phantom uncommitted state!
     */
    @Test
    void broadcast_updateState_rollbackOnInvalidHeatId_mustNotBroadcastPhantomStompPayload() throws Exception {
        BlockingQueue<BroadcastOverlayPayload> wsUpdates = new LinkedBlockingQueue<>();
        StompSession overlaySub = connectStomp(null, null);
        try {
            overlaySub.subscribe("/topic/broadcast", new StompFrameHandler() {
                @Override
                public Type getPayloadType(StompHeaders headers) {
                    return BroadcastOverlayPayload.class;
                }

                @Override
                public void handleFrame(StompHeaders headers, Object payload) {
                    wsUpdates.offer((BroadcastOverlayPayload) payload);
                }
            });
            Thread.sleep(200);

            // Request fails and rolls back the DB transaction
            MvcResult res = mockMvc.perform(put("/api/v1/broadcast/state")
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"activeScene":"LIVE_HEAT","activeHeatId":999999,"tickerText":"PHANTOM-HEAT"}
                                    """))
                    .andReturn();
            assertThat(res.getResponse().getStatus()).isGreaterThanOrEqualTo(400);

            // No phantom STOMP message may be broadcast for the rolled-back state update!
            BroadcastOverlayPayload phantom = wsUpdates.poll(1, TimeUnit.SECONDS);
            assertThat(phantom)
                    .as("Rolled-back broadcast state update MUST NOT emit phantom /topic/broadcast frame")
                    .isNull();
        } finally {
            if (overlaySub.isConnected()) overlaySub.disconnect();
        }
    }

    @Test
    void broadcast_afterDeletingReferencedHeatSlideAndEmptyDivision_overlayStillReturns200() throws Exception {
        long divId = createDivision("HeatDiv", 1);
        long emptyDivId = createDivision("EmptyBroadcastDiv", 1);
        long arenaId = createArena("DelBcastArena", 4);
        long wId = createSimpleWorkout(divId, "DelBcast WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        long slideId = createSlide("Temp Sponsor", "SPONSOR", true, 0);

        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"activeScene":"LIVE_HEAT","activeHeatId":%d,"activeDivisionId":%d,"activeSlideId":%d}
                                """.formatted(heatId, emptyDivId, slideId)))
                .andExpect(status().isOk());

        // Delete referenced heat, slide, and empty division (ON DELETE SET NULL in V1)
        mockMvc.perform(delete("/api/v1/heats/{id}", heatId).header("X-API-Key", ADMIN_KEY)).andExpect(status().isNoContent());
        mockMvc.perform(delete("/api/v1/broadcast/slides/{id}", slideId).header("X-API-Key", ADMIN_KEY)).andExpect(status().isNoContent());
        mockMvc.perform(delete("/api/v1/divisions/{id}", emptyDivId).header("X-API-Key", ADMIN_KEY)).andExpect(status().isNoContent());

        // State and overlay must still load cleanly with 200 OK and null references
        mockMvc.perform(get("/api/v1/broadcast/state"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeHeatId").value(nullValue()))
                .andExpect(jsonPath("$.activeDivisionId").value(nullValue()))
                .andExpect(jsonPath("$.activeSlideId").value(nullValue()));

        mockMvc.perform(get("/api/v1/broadcast/overlay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.activeHeat").value(nullValue()))
                .andExpect(jsonPath("$.activeSlide").value(nullValue()));
    }

    /**
     * BUG REPRODUCTION (HIGH DATA LEAK): GET /api/v1/speaker/heat/{heatId} is a PUBLIC endpoint
     * (no @RequireRole), yet BroadcastService.getSpeakerHeatBriefing() line 79 hardcodes
     * `leaderboardService.getDivisionLeaderboard(divisionId, true)` (`includeUnpublished = true`)!
     * This leaks frozen leaderboard standings, unrevealed scores (`scoresRevealed = false`),
     * and unvalidated scores to UNAUTHENTICATED PUBLIC callers!
     */
    @Test
    void speakerBriefing_publicCaller_mustRespectLeaderboardFreezeAndUnrevealedScores() throws Exception {
        long divId = createDivision("SecretDiv", 1);
        long arenaId = createArena("SecretArena", 4);
        JsonNode w1 = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Secret Final",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "scoresRevealed": false,
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreLabel":"FINAL","scoreType":"REPS"}]
                }
                """.formatted(divId));
        long w1Id = w1.get("id").asLong();
        long b1Id = w1.get("blocks").get(0).get("id").asLong();

        long p1 = createParticipant(divId, "Hidden Winner");
        long p2 = createParticipant(divId, "Hidden Second");
        submitRepsScore(p1, b1Id, 300);
        submitRepsScore(p2, b1Id, 200);

        // Also freeze leaderboard after event 0
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\": true, \"frozenAfterEventNumber\": 0}"))
                .andExpect(status().isOk());

        long heatId = createHeat(w1Id, arenaId, 1, "2026-12-01T16:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        assignLane(heatId, 2, p2, null);

        // Public leaderboard hides unrevealed/frozen placements
        mockMvc.perform(get("/api/v1/leaderboard/division/{divId}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(0)));

        // Public speaker briefing MUST ALSO hide unrevealed/frozen placements (or require staff role)!
        MvcResult publicBriefingRes = mockMvc.perform(get("/api/v1/speaker/heat/{heatId}", heatId))
                .andReturn();
        if (publicBriefingRes.getResponse().getStatus() == 200) {
            JsonNode briefing = objectMapper.readTree(publicBriefingRes.getResponse().getContentAsString());
            JsonNode lane1Card = briefing.get("lanes").get(0);
            assertThat(lane1Card.get("priorPlacements"))
                    .as("Public speaker briefing must NOT leak frozen/unrevealed workout placements")
                    .isEmpty();
            assertThat(lane1Card.get("currentTotalPoints").decimalValue())
                    .as("Public speaker briefing must NOT leak frozen/unrevealed points")
                    .isEqualByComparingTo(BigDecimal.ZERO);
        } else {
            assertThat(publicBriefingRes.getResponse().getStatus()).isIn(401, 403);
        }
    }

    /**
     * BUG REPRODUCTION: When 0 scores have been submitted in a division, LeaderboardService ties
     * all participants at overallRank=1, so BroadcastService.getSpeakerHeatBriefing() line 119
     * (`lbRow.overallRank() == 1`) falsely flags EVERY athlete in the heat as `divisionLeader = true`!
     */
    @Test
    void speakerBriefing_withZeroScores_mustNotFlagEveryAthleteAsDivisionLeader() throws Exception {
        long divId = createDivision("ZeroScoreSpeakerDiv", 1);
        long arenaId = createArena("ZeroScoreArena", 4);
        long wId = createSimpleWorkout(divId, "Opening WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Ath 1");
        long p2 = createParticipant(divId, "Ath 2");
        long p3 = createParticipant(divId, "Ath 3");

        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, p1, null);
        assignLane(heatId, 2, p2, null);
        assignLane(heatId, 3, p3, null);

        JsonNode briefing = getJson("/api/v1/speaker/heat/" + heatId, HEAD_JUDGE_KEY);
        for (JsonNode card : briefing.get("lanes")) {
            assertThat(card.get("divisionLeader").asBoolean())
                    .as("Before any scores exist, athlete '%s' must NOT be flagged as divisionLeader", card.get("displayName").asText())
                    .isFalse();
        }
    }

    @Test
    void speakerBriefing_teamMembersAndMalformedHighlightsJson_handledGracefully() throws Exception {
        long teamDiv = createDivision("Pairs Speaker", 2);
        long arenaId = createArena("Team Arena", 4);
        long wId = createSimpleWorkout(teamDiv, "Team WOD", 1, WorkoutBlockType.AMRAP, ScoreType.REPS);

        // Team with 2 members
        JsonNode team1 = postJson("/api/v1/participants", ADMIN_KEY, """
                {
                  "divisionId": %d,
                  "displayName": "Team Iron",
                  "waiverAccepted": true,
                  "members": [
                    {"newAthlete": {"name": "Cap", "surname": "One", "bio": "Veteran", "highlights": {"Snatch": "120kg"}}, "captain": true},
                    {"newAthlete": {"name": "Mate", "surname": "Two", "bio": "Rookie"}, "captain": false}
                  ]
                }
                """.formatted(teamDiv));
        long team1Id = team1.get("id").asLong();
        long mateAthleteId = team1.get("members").get(1).get("athleteId").asLong();

        // Inject malformed highlights JSON directly into DB for second athlete
        jdbcTemplate.update("UPDATE athlete SET highlights_json = '{malformed json!!!' WHERE id = ?", mateAthleteId);

        // Team with 0 member records (displayName only)
        long teamNoMembers = createParticipant(teamDiv, "Team Solo Display");

        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 1, team1Id, null);
        assignLane(heatId, 2, teamNoMembers, null);

        mockMvc.perform(get("/api/v1/speaker/heat/{heatId}", heatId).header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes", hasSize(2)))
                .andExpect(jsonPath("$.lanes[0].athletes", hasSize(2)))
                .andExpect(jsonPath("$.lanes[0].athletes[0].captain").value(true))
                .andExpect(jsonPath("$.lanes[0].athletes[0].highlights.Snatch").value("120kg"))
                .andExpect(jsonPath("$.lanes[0].athletes[1].captain").value(false))
                .andExpect(jsonPath("$.lanes[0].athletes[1].highlights").isEmpty())
                .andExpect(jsonPath("$.lanes[1].athletes", hasSize(0)));
    }

    @Test
    void announcements_crudDivisionFilteringPinnedOrderAndWebsocketBroadcast() throws Exception {
        long divA = createDivision("AnnDiv A", 1);
        long divB = createDivision("AnnDiv B", 1);

        BlockingQueue<AnnouncementResponse> wsQueue = new LinkedBlockingQueue<>();
        StompSession sub = connectStomp(null, null);
        try {
            sub.subscribe("/topic/announcements", new StompFrameHandler() {
                @Override
                public Type getPayloadType(StompHeaders headers) {
                    return AnnouncementResponse.class;
                }

                @Override
                public void handleFrame(StompHeaders headers, Object payload) {
                    wsQueue.offer((AnnouncementResponse) payload);
                }
            });
            Thread.sleep(200);

            // Global unpinned
            JsonNode globalAnn = postJson("/api/v1/announcements", HEAD_JUDGE_KEY, """
                    {"title":"Global Notice","message":"Doors open at 08:00","priority":"INFO","pinned":false}
                    """);
            assertThat(wsQueue.poll(5, TimeUnit.SECONDS)).isNotNull();

            // Div A pinned
            JsonNode divAAnn = postJson("/api/v1/announcements", HEAD_JUDGE_KEY, """
                    {"title":"Div A Urgent","message":"Briefing now","priority":"URGENT","targetDivisionId":%d,"pinned":true}
                    """.formatted(divA));
            assertThat(wsQueue.poll(5, TimeUnit.SECONDS)).isNotNull();

            // Div B only
            postJson("/api/v1/announcements", HEAD_JUDGE_KEY, """
                    {"title":"Div B Only","message":"Lane change","priority":"IMPORTANT","targetDivisionId":%d,"pinned":false}
                    """.formatted(divB));
            assertThat(wsQueue.poll(5, TimeUnit.SECONDS)).isNotNull();

            // Division A sees Div A pinned first, then Global; does NOT see Div B
            mockMvc.perform(get("/api/v1/announcements?divisionId=" + divA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$", hasSize(2)))
                    .andExpect(jsonPath("$[0].id").value(divAAnn.get("id").asLong()))
                    .andExpect(jsonPath("$[1].id").value(globalAnn.get("id").asLong()));

            // Update and delete
            mockMvc.perform(put("/api/v1/announcements/{id}", globalAnn.get("id").asLong())
                            .header("X-API-Key", HEAD_JUDGE_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"title\":\"Global Updated\",\"message\":\"Doors open at 07:30\",\"priority\":\"IMPORTANT\",\"pinned\":true}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.title").value("Global Updated"));
            assertThat(wsQueue.poll(5, TimeUnit.SECONDS)).isNotNull();

            mockMvc.perform(delete("/api/v1/announcements/{id}", globalAnn.get("id").asLong())
                            .header("X-API-Key", ADMIN_KEY))
                    .andExpect(status().isNoContent());
        } finally {
            if (sub.isConnected()) sub.disconnect();
        }
    }

    /**
     * BUG REPRODUCTION:
     * 1) JudgeNoteService.create() with heatId only (workoutId=null) leaves note.workout = null,
     *    so GET /api/v1/judge-notes?workoutId={w1} misses all heat-level notes for that workout!
     * 2) JudgeNoteService.create() allows mismatched workoutId + heatId (heat belongs to Workout 2!).
     * 3) JudgeNoteService.findAll(workoutId, heatId) ignores workoutId whenever heatId is provided.
     */
    @Test
    void judgeNotes_heatNoteVisibleUnderWorkoutFilter_andRejectsMismatchedWorkoutHeat() throws Exception {
        long divId = createDivision("NoteDiv", 1);
        long arenaId = createArena("NoteArena", 4);
        long w1 = createSimpleWorkout(divId, "Note W1", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long w2 = createSimpleWorkout(divId, "Note W2", 2, WorkoutBlockType.AMRAP, ScoreType.REPS);
        long h1 = createHeat(w1, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        long h2 = createHeat(w2, arenaId, 1, "2026-12-01T10:00:00", 15, 0).get("id").asLong();

        // Create note with heatId=h1 only (no explicit workoutId)
        JsonNode heatNote = postJson("/api/v1/judge-notes", JUDGE_KEY, """
                {"heatId": %d, "message": "Check chest-to-bar standard"}
                """.formatted(h1));

        // Filtering judge-notes by workoutId=w1 MUST include notes attached to heats of w1!
        JsonNode byWorkout = getJson("/api/v1/judge-notes?workoutId=" + w1, JUDGE_KEY);
        assertThat(byWorkout)
                .as("Heat-level judge notes for Heat 1 (Workout 1) must appear when querying by workoutId=" + w1)
                .hasSize(1);
        assertThat(byWorkout.get(0).get("id").asLong()).isEqualTo(heatNote.get("id").asLong());

        // Creating a judge note with workoutId=w1 and heatId=h2 (belongs to w2!) MUST be rejected with 400!
        mockMvc.perform(post("/api/v1/judge-notes")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"workoutId": %d, "heatId": %d, "message": "Mismatched workout/heat"}
                                """.formatted(w1, h2)))
                .andExpect(status().isBadRequest());
    }

    /**
     * BUG REPRODUCTION: HeatService.delete() deletes currently RUNNING and COMPLETED heats with
     * 204 No Content instead of rejecting with 409 Conflict!
     */
    @Test
    void deleteHeat_whileRunningOrCompleted_mustBeRejectedWith409() throws Exception {
        long divId = createDivision("DelActiveHeatDiv", 1);
        long arenaId = createArena("DelActiveHeatArena", 4);
        long wId = createSimpleWorkout(divId, "DelActive WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);

        long runningHeat = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        postTimer(runningHeat, "start?countdownSeconds=0");

        mockMvc.perform(delete("/api/v1/heats/{id}", runningHeat).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());

        long completedHeat = createHeat(wId, arenaId, 2, "2026-12-01T09:30:00", 15, 0).get("id").asLong();
        postTimer(completedHeat, "start?countdownSeconds=0");
        postTimer(completedHeat, "stop");
        postTimer(completedHeat, "complete");

        mockMvc.perform(delete("/api/v1/heats/{id}", completedHeat).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());
    }

    @Test
    void deleteWithActiveFkReferences_arenaJudgeHeat_returnsClean409Not500() throws Exception {
        long divId = createDivision("FkDelDiv", 1);
        long arenaId = createArena("FkDelArena", 4);
        JsonNode w = createWorkoutJson(divId, "FkDel WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long wId = w.get("id").asLong();
        long blockId = w.get("blocks").get(0).get("id").asLong();
        long p1 = createParticipant(divId, "FK Athlete");
        long judgeOnLane = createJudge("Lane", "Judge", "J-FK1", false, true);
        long judgeOnNoteOnly = createJudge("Note", "Judge", "J-FK2", false, true);

        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        JsonNode assigned = assignLane(heatId, 1, p1, judgeOnLane);
        long heatLaneId = findLane(assigned, 1).get("id").asLong();

        // Attach a Score referencing both heatLaneId and judgeOnLane
        mockMvc.perform(post("/api/v1/scores")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "participantId": %d,
                                  "workoutBlockId": %d,
                                  "heatLaneId": %d,
                                  "judgeId": %d,
                                  "outcome": "COMPLETED",
                                  "timeSeconds": 300
                                }
                                """.formatted(p1, blockId, heatLaneId, judgeOnLane)))
                .andExpect(status().isCreated());

        // Attach a JudgeNote referencing judgeOnNoteOnly (ON DELETE SET NULL)
        JsonNode note = postJson("/api/v1/judge-notes", JUDGE_KEY, """
                {"judgeCode": "J-FK2", "message": "Standalone note"}
                """);

        // 1. Delete Arena referenced by Heat -> clean 409 Conflict (NOT 500!)
        mockMvc.perform(delete("/api/v1/arenas/{id}", arenaId).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());

        // 2. Delete Judge referenced by HeatLane & Score -> clean 409 Conflict (NOT 500!)
        mockMvc.perform(delete("/api/v1/judges/{id}", judgeOnLane).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());

        // 3. Delete Heat whose HeatLane is referenced by Score -> clean 409 Conflict (NOT 500!)
        mockMvc.perform(delete("/api/v1/heats/{id}", heatId).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isConflict());

        // 4. Delete Judge referenced ONLY by JudgeNote (ON DELETE SET NULL) -> clean 204 & note preserved with judgeId=null
        mockMvc.perform(delete("/api/v1/judges/{id}", judgeOnNoteOnly).header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isNoContent());

        JsonNode notesAfter = getJson("/api/v1/judge-notes", JUDGE_KEY);
        assertThat(notesAfter).hasSize(1);
        assertThat(notesAfter.get(0).get("id").asLong()).isEqualTo(note.get("id").asLong());
        assertThat(notesAfter.get(0).get("judgeId").isNull()).isTrue();
    }

    /**
     * BUG REPRODUCTION: ArenaService.update() allows shrinking arena.laneCount below occupied
     * heat lane numbers on existing heats of that arena!
     */
    @Test
    void updateArena_reducingLaneCountBelowExistingOccupiedHeatLanes_mustRejectWith4xx() throws Exception {
        long divId = createDivision("ShrinkArenaDiv", 1);
        long arenaId = createArena("Shrinkable Arena", 8);
        long wId = createSimpleWorkout(divId, "Shrink WOD", 1, WorkoutBlockType.FOR_TIME, ScoreType.TIME);
        long p1 = createParticipant(divId, "Lane 8 Athlete");
        long heatId = createHeat(wId, arenaId, 1, "2026-12-01T09:00:00", 15, 0).get("id").asLong();
        assignLane(heatId, 8, p1, null);

        mockMvc.perform(put("/api/v1/arenas/{id}", arenaId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Shrinkable Arena\",\"laneCount\":4,\"active\":true}"))
                .andExpect(status().is4xxClientError());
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

    private void checkInParticipant(long participantId) throws Exception {
        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + participantId + "}"))
                .andExpect(status().isOk());
    }

    private void updateParticipantStatus(long participantId, String status, Integer cutAfterEvent) throws Exception {
        String body = cutAfterEvent == null
                ? "{\"status\":\"" + status + "\"}"
                : "{\"status\":\"" + status + "\",\"cutAfterEventNumber\":" + cutAfterEvent + "}";
        mockMvc.perform(patch("/api/v1/participants/{id}", participantId)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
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

    private JsonNode generateHeats(long workoutId, long arenaId, String startTimeIso,
                                   int durationMin, int changeoverMin, int lanesPerHeat,
                                   String seedingStrategy, boolean centerLane, boolean onlyCheckedIn,
                                   boolean autoJudges, boolean replaceExisting) throws Exception {
        return postJson("/api/v1/heats/generate", ADMIN_KEY, """
                {
                  "workoutId": %d,
                  "arenaId": %d,
                  "firstHeatStartTime": "%s",
                  "durationMinutes": %d,
                  "changeoverMinutes": %d,
                  "lanesPerHeat": %d,
                  "seedingStrategy": "%s",
                  "centerLaneSeeding": %s,
                  "onlyCheckedIn": %s,
                  "autoAssignJudges": %s,
                  "replaceExisting": %s
                }
                """.formatted(workoutId, arenaId, startTimeIso, durationMin, changeoverMin, lanesPerHeat,
                seedingStrategy, centerLane, onlyCheckedIn, autoJudges, replaceExisting));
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
                new StompSessionHandlerAdapter() {
                    @Override
                    public void handleException(StompSession session, StompCommand command, StompHeaders headers, byte[] payload, Throwable exception) {
                        System.err.println("[STOMP-TEST-EXCEPTION] cmd=" + command + " err=" + exception);
                        exception.printStackTrace(System.err);
                    }

                    @Override
                    public void handleTransportError(StompSession session, Throwable exception) {
                        System.err.println("[STOMP-TEST-TRANSPORT-ERROR] err=" + exception);
                    }
                }
        ).get(5, TimeUnit.SECONDS);
    }
}
