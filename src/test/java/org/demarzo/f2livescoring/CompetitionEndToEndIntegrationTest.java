package org.demarzo.f2livescoring;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
class CompetitionEndToEndIntegrationTest {

    private static final String ADMIN_KEY = "test-admin-key";
    private static final String HEAD_JUDGE_KEY = "test-head-judge-key";
    private static final String JUDGE_KEY = "test-judge-key";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void fullCircle21CompetitionFlowEndToEnd() throws Exception {
        // 1. Security checks (401 without key, 401 invalid key, 403 insufficient role)
        mockMvc.perform(post("/api/v1/divisions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Unauthorized Div\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", "wrong-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Bad Key Div\"}"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/divisions")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Judge Forbidden Div\"}"))
                .andExpect(status().isForbidden());

        // 2. Configure event, branding, waiver & custom registration field
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Roma Open Throwdown 2026",
                                  "location": "Palasport Roma",
                                  "registrationOpen": true,
                                  "waiverText": "I accept all competition rules and liability waiver.",
                                  "scoringSystem": "LOW_POINT",
                                  "highPointTable": [100, 95, 90, 85],
                                  "tiebreakStrategy": "COUNTBACK_THEN_LAST_WORKOUT",
                                  "autoValidateScores": true,
                                  "requireAthleteConfirmation": false,
                                  "brandPrimaryColor": "#E11D48",
                                  "brandSecondaryColor": "#0F172A",
                                  "logoUrl": "https://example.org/logo.png"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("Roma Open Throwdown 2026"));

        mockMvc.perform(post("/api/v1/event-config/custom-fields")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "fieldKey": "tshirt_size",
                                  "label": "T-Shirt Size",
                                  "fieldType": "SELECT",
                                  "required": true,
                                  "options": ["S", "M", "L", "XL"],
                                  "displayOrder": 1
                                }
                                """))
                .andExpect(status().isCreated());

        // 3. Create Individual and Team divisions
        long eliteMenDivId = createAndGetId("/api/v1/divisions", ADMIN_KEY, """
                {
                  "name": "Elite Men",
                  "teamSize": 1,
                  "genderRule": "MALE",
                  "maxParticipants": 32
                }
                """);

        long pairsMixedDivId = createAndGetId("/api/v1/divisions", ADMIN_KEY, """
                {
                  "name": "Pairs Mixed",
                  "teamSize": 2,
                  "genderRule": "MIXED",
                  "maxParticipants": 20
                }
                """);

        // 4. Public registration validation: missing waiver / required custom field fails (400)
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "waiverAccepted": false,
                                  "members": [{"newAthlete": {"name": "Marco", "surname": "Rossi", "gender": "MALE"}}]
                                }
                                """.formatted(eliteMenDivId)))
                .andExpect(status().isBadRequest());

        // Valid public registrations for 3 Individual athletes in Elite Men
        JsonNode p1 = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "customFields": {"tshirt_size": "L"},
                  "members": [{
                    "newAthlete": {
                      "name": "Marco",
                      "surname": "Rossi",
                      "email": "marco@box.it",
                      "gender": "MALE",
                      "boxClub": "CrossFit Roma",
                      "country": "ITA",
                      "bio": "3x National Finalist",
                      "highlights": {"Snatch": "115kg", "Clean & Jerk": "142kg"}
                    }
                  }]
                }
                """.formatted(eliteMenDivId));

        JsonNode p2 = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "customFields": {"tshirt_size": "M"},
                  "members": [{
                    "newAthlete": {
                      "name": "Luca",
                      "surname": "Bianchi",
                      "gender": "MALE",
                      "boxClub": "CrossFit Milano",
                      "country": "ITA"
                    }
                  }]
                }
                """.formatted(eliteMenDivId));

        JsonNode p3 = postJson("/api/v1/participants", null, """
                {
                  "divisionId": %d,
                  "waiverAccepted": true,
                  "customFields": {"tshirt_size": "M"},
                  "members": [{
                    "newAthlete": {
                      "name": "Alex",
                      "surname": "Verdi",
                      "gender": "MALE",
                      "boxClub": "CrossFit Torino",
                      "country": "ITA"
                    }
                  }]
                }
                """.formatted(eliteMenDivId));

        long p1Id = p1.get("id").asLong();
        long p2Id = p2.get("id").asLong();
        long p3Id = p3.get("id").asLong();
        String p1Code = p1.get("checkInCode").asText();
        String p1Pin = p1.get("confirmationPin").asText();

        // Register a Mixed Pair Team (verifies teamSize=2 + MIXED gender rule)
        mockMvc.perform(post("/api/v1/participants")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "divisionId": %d,
                                  "displayName": "Team Thunder",
                                  "waiverAccepted": true,
                                  "customFields": {"tshirt_size": "M"},
                                  "members": [
                                    {"newAthlete": {"name": "Matteo", "surname": "Neri", "gender": "MALE"}, "captain": true},
                                    {"newAthlete": {"name": "Sara", "surname": "Blu", "gender": "FEMALE"}, "captain": false}
                                  ]
                                }
                                """.formatted(pairsMixedDivId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.members", hasSize(2)));

        // 5. QR PNG generation & QR Check-in
        MvcResult qrResult = mockMvc.perform(get("/api/v1/participants/{id}/qr", p1Id))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andReturn();
        byte[] pngBytes = qrResult.getResponse().getContentAsByteArray();
        assertThat(pngBytes.length).isGreaterThan(100);
        // Verify PNG magic signature
        assertThat(pngBytes[0]).isEqualTo((byte) 0x89);
        assertThat(pngBytes[1]).isEqualTo((byte) 'P');
        assertThat(pngBytes[2]).isEqualTo((byte) 'N');
        assertThat(pngBytes[3]).isEqualTo((byte) 'G');

        mockMvc.perform(post("/api/v1/participants/check-in")
                        .header("X-API-Key", JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"checkInCode\":\"" + p1Code + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.checkedIn").value(true));

        // 6. Create Multi-Score Workout 1 (1A FOR_TIME + Rest unscored + 1B FOR_WEIGHT) & Clone to Team division
        JsonNode workout1 = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "DT + Heavy Clean",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "description": "5 Rounds DT then 3 min rest then 1RM Clean",
                  "status": "PUBLISHED",
                  "blocks": [
                    {
                      "name": "DT",
                      "blockType": "FOR_TIME",
                      "rounds": 5,
                      "timeCapSeconds": 600,
                      "scored": true,
                      "scoreLabel": "1A",
                      "scoreType": "TIME",
                      "targetTotalReps": 135,
                      "tiebreakEnabled": true,
                      "pointsMultiplier": 1.0,
                      "movements": [
                        {"movementName": "Deadlift", "reps": 12, "volume": 70, "unit": "KG"},
                        {"movementName": "Hang Power Clean", "reps": 9, "volume": 70, "unit": "KG"},
                        {"movementName": "Push Jerk", "reps": 6, "volume": 70, "unit": "KG"}
                      ]
                    },
                    {
                      "name": "Rest",
                      "blockType": "REST",
                      "timeCapSeconds": 180,
                      "scored": false
                    },
                    {
                      "name": "Max Clean",
                      "blockType": "FOR_WEIGHT",
                      "timeCapSeconds": 300,
                      "scored": true,
                      "scoreLabel": "1B",
                      "scoreType": "WEIGHT",
                      "pointsMultiplier": 1.0,
                      "movements": [
                        {"movementName": "Clean", "reps": 1, "unit": "KG"}
                      ]
                    }
                  ]
                }
                """.formatted(eliteMenDivId));

        long workout1Id = workout1.get("id").asLong();
        long block1AId = workout1.get("blocks").get(0).get("id").asLong();
        long block1BId = workout1.get("blocks").get(2).get("id").asLong();

        // Clone workout to Pairs Mixed division
        mockMvc.perform(post("/api/v1/workouts/{id}/clone", workout1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetDivisionId\":" + pairsMixedDivId + "}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.divisionId").value(pairsMixedDivId))
                .andExpect(jsonPath("$.blocks", hasSize(3)));

        // 7. Create Arena & Judges, auto-generate Heats, shift schedule, run Timer & Live Judging
        long arenaId = createAndGetId("/api/v1/arenas", ADMIN_KEY, """
                {"name": "Main Floor", "laneCount": 6, "description": "Central competition arena"}
                """);
        createAndGetId("/api/v1/judges", HEAD_JUDGE_KEY, """
                {"name": "Giulia", "surname": "Galli", "code": "JDG-01", "headJudge": false}
                """);
        createAndGetId("/api/v1/judges", HEAD_JUDGE_KEY, """
                {"name": "Paolo", "surname": "Conti", "code": "JDG-02", "headJudge": true}
                """);

        MvcResult genHeatsRes = mockMvc.perform(post("/api/v1/heats/generate")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "firstHeatStartTime": "2026-12-01T09:00:00",
                                  "durationMinutes": 18,
                                  "changeoverMinutes": 5,
                                  "seedingStrategy": "ALPHABETICAL",
                                  "centerLaneSeeding": true,
                                  "autoAssignJudges": true
                                }
                                """.formatted(workout1Id, arenaId)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$", hasSize(1)))
                .andReturn();

        JsonNode heat1 = objectMapper.readTree(genHeatsRes.getResponse().getContentAsString()).get(0);
        long heat1Id = heat1.get("id").asLong();

        // Verify bulk schedule shift (+15 min -> 09:15)
        mockMvc.perform(post("/api/v1/heats/shift-schedule")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"arenaId\":" + arenaId + ", \"shiftMinutes\": 15}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].scheduledStartTime").value("2026-12-01T09:15:00"));

        // Start, pause, resume timer
        mockMvc.perform(post("/api/v1/heats/{id}/timer/start?countdownSeconds=0", heat1Id)
                        .header("X-API-Key", HEAD_JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.timer.status").value("RUNNING"));

        // Find which lane holds p1 and send live rep-by-rep updates
        int p1Lane = -1;
        for (JsonNode lane : heat1.get("lanes")) {
            if (!lane.get("participantId").isNull() && lane.get("participantId").asLong() == p1Id) {
                p1Lane = lane.get("laneNumber").asInt();
                break;
            }
        }
        assertThat(p1Lane).isPositive();

        mockMvc.perform(post("/api/v1/heats/{heatId}/lanes/{lane}/live-update", heat1Id, p1Lane)
                        .header("X-API-Key", JUDGE_KEY)
                        .header("X-Judge-Code", "JDG-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"repDelta\": 27, \"noRepDelta\": 1, \"currentRound\": 2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes[?(@.laneNumber==" + p1Lane + ")].currentReps").value(contains(27)))
                .andExpect(jsonPath("$.lanes[?(@.laneNumber==" + p1Lane + ")].noRepCount").value(contains(1)));

        // Personalized athlete schedule endpoint
        mockMvc.perform(get("/api/v1/participants/{id}/schedule", p1Id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.heats", hasSize(1)))
                .andExpect(jsonPath("$.heats[0].laneNumber").value(p1Lane));

        // 8. Submit multi-part scores (1A & 1B) and verify Leaderboard (LOW_POINT + Tiebreak Countback!)
        // Block 1A: p1 = 320s (1st = 1pt), p2 = 340s (2nd = 2pt), p3 = CAPPED 120 reps (3rd = 3pt)
        JsonNode p1Score1A = postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId":%d, "workoutBlockId":%d, "outcome":"COMPLETED", "timeSeconds":320}
                """.formatted(p1Id, block1AId));
        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId":%d, "workoutBlockId":%d, "outcome":"COMPLETED", "timeSeconds":340}
                """.formatted(p2Id, block1AId));
        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId":%d, "workoutBlockId":%d, "outcome":"CAPPED", "reps":120, "tiebreakSeconds":450}
                """.formatted(p3Id, block1AId));

        // Block 1B: p2 = 140kg (1st = 1pt), p1 = 130kg (2nd = 2pt), p3 = 120kg (3rd = 3pt)
        // Total LOW_POINT: p1 = 1+2 = 3pts (one 1st, one 2nd), p2 = 2+1 = 3pts (one 1st, one 2nd) -> tiebreak by LAST WORKOUT (1B): p2 won 1B so p2 ranks 1st!
        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId":%d, "workoutBlockId":%d, "outcome":"COMPLETED", "numericValue":130}
                """.formatted(p1Id, block1BId));
        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId":%d, "workoutBlockId":%d, "outcome":"COMPLETED", "numericValue":140}
                """.formatted(p2Id, block1BId));
        postJson("/api/v1/scores", JUDGE_KEY, """
                {"participantId":%d, "workoutBlockId":%d, "outcome":"COMPLETED", "numericValue":120}
                """.formatted(p3Id, block1BId));

        // Athlete confirms score with PIN
        long p1Score1AId = p1Score1A.get("id").asLong();
        mockMvc.perform(post("/api/v1/scores/{id}/confirm", p1Score1AId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"confirmationPin\":\"" + p1Pin + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.athleteConfirmed").value(true));

        // Verify Leaderboard: p2 is #1 (3 pts, won latest block 1B), p1 is #2 (3 pts), p3 is #3 (6 pts)
        mockMvc.perform(get("/api/v1/leaderboard/division/{divId}", eliteMenDivId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.columns", hasSize(2)))
                .andExpect(jsonPath("$.standings[0].participantId").value(p2Id))
                .andExpect(jsonPath("$.standings[0].overallRank").value(1))
                .andExpect(jsonPath("$.standings[1].participantId").value(p1Id))
                .andExpect(jsonPath("$.standings[1].overallRank").value(2))
                .andExpect(jsonPath("$.standings[2].participantId").value(p3Id))
                .andExpect(jsonPath("$.standings[2].overallRank").value(3));

        // 9. Appeal + Atomic Score Adjustment + ScoreAuditLog
        // p1 appeals their 1B score claiming 145kg instead of 130kg
        JsonNode scoresP1 = objectMapper.readTree(mockMvc.perform(get("/api/v1/scores?participantId=" + p1Id + "&workoutBlockId=" + block1BId))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        long p1Score1BId = scoresP1.get(0).get("id").asLong();

        JsonNode appeal = postJson("/api/v1/appeals", null, """
                {
                  "scoreId": %d,
                  "reason": "Barbell had 2.5kg fractional plates missed by judge",
                  "requestedAdjustment": "145 kg",
                  "participantPin": "%s"
                }
                """.formatted(p1Score1BId, p1Pin));
        long appealId = appeal.get("id").asLong();

        // Head judge approves appeal and updates numericValue to 145kg -> p1 jumps to #1 with 2 pts!
        mockMvc.perform(post("/api/v1/appeals/{id}/review", appealId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "decision": "APPROVED",
                                  "resolutionNotes": "Verified on floor sheet",
                                  "scoreAdjustment": {"numericValue": 145}
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));

        mockMvc.perform(get("/api/v1/leaderboard/division/{divId}", eliteMenDivId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.standings[0].participantId").value(p1Id))
                .andExpect(jsonPath("$.standings[0].totalPoints").value(2));

        // Verify immutable audit log captured CREATED -> APPEAL_OPENED -> APPEAL_APPROVED
        mockMvc.perform(get("/api/v1/scores/{id}/audit", p1Score1BId)
                        .header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(3)))
                .andExpect(jsonPath("$[0].action").value("APPEAL_APPROVED"));

        // 10. Leaderboard Freeze (public frozen after event 0 vs staff sees live!)
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\": true, \"frozenAfterEventNumber\": 0}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/leaderboard/division/{divId}", eliteMenDivId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.frozen").value(true))
                .andExpect(jsonPath("$.columns", hasSize(0)));

        mockMvc.perform(get("/api/v1/leaderboard/division/{divId}?includeUnpublished=true", eliteMenDivId)
                        .header("X-API-Key", ADMIN_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.frozen").value(false))
                .andExpect(jsonPath("$.columns", hasSize(2)));

        // Unfreeze
        mockMvc.perform(post("/api/v1/event-config/leaderboard-freeze")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"frozen\": false}"))
                .andExpect(status().isOk());

        // 11. Competition Cut (Top 2 advance, p3 is cut) + Final Workout 2 heat generation excludes p3
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", workout1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\": 2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.advancingCount").value(2))
                .andExpect(jsonPath("$.eliminatedCount").value(1))
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(p3Id));

        // 12. Broadcast / Live-Drop, Sponsor Slides & Speaker Briefing
        long slideId = createAndGetId("/api/v1/broadcast/slides", ADMIN_KEY, """
                {"title": "Rogue Fitness Sponsor", "slideType": "SPONSOR", "subtitle": "Official Equipment Partner"}
                """);
        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "activeScene": "LIVE_HEAT",
                                  "activeHeatId": %d,
                                  "activeDivisionId": %d,
                                  "activeSlideId": %d,
                                  "tickerText": "Welcome to Roma Open Throwdown 2026!"
                                }
                                """.formatted(heat1Id, eliteMenDivId, slideId)))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/v1/broadcast/overlay"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.branding.eventName").value("Roma Open Throwdown 2026"))
                .andExpect(jsonPath("$.activeHeat.id").value(heat1Id))
                .andExpect(jsonPath("$.top10Leaderboard.standings", hasSize(3)))
                .andExpect(jsonPath("$.activeSlide.title").value("Rogue Fitness Sponsor"));

        mockMvc.perform(get("/api/v1/speaker/heat/{heatId}", heat1Id))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes", hasSize(3)))
                .andExpect(jsonPath("$.lanes[?(@.participantId==" + p1Id + ")].divisionLeader").value(contains(true)))
                .andExpect(jsonPath("$.lanes[?(@.participantId==" + p1Id + ")].athletes[0].bio").value(contains("3x National Finalist")));

        // 13. Announcements & Private Judge Notes
        mockMvc.perform(post("/api/v1/announcements")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"title\":\"Briefing in 10 min\",\"message\":\"All athletes at Main Floor\",\"priority\":\"URGENT\",\"pinned\":true}"))
                .andExpect(status().isCreated());
        mockMvc.perform(get("/api/v1/announcements"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)));

        // Private judge notes blocked for public, accessible for JUDGE
        mockMvc.perform(get("/api/v1/judge-notes"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/judge-notes")
                        .header("X-API-Key", JUDGE_KEY)
                        .header("X-Judge-Code", "JDG-01")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"heatId\":" + heat1Id + ", \"message\":\"Watch lockout on Push Jerks\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.authorName").value("Giulia Galli"));

        // 14. CSV Import & Exports (participants, leaderboard, workout scores, heat sheet)
        // First disable required custom field so simple CSV rows import smoothly
        mockMvc.perform(post("/api/v1/event-config/custom-fields")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fieldKey\":\"notes\",\"label\":\"Notes\",\"fieldType\":\"TEXT\",\"required\":false}"));
        // Delete the required tshirt_size field before bulk CSV test
        JsonNode fields = objectMapper.readTree(mockMvc.perform(get("/api/v1/event-config/custom-fields"))
                .andReturn().getResponse().getContentAsString());
        for (JsonNode f : fields) {
            if ("tshirt_size".equals(f.get("fieldKey").asText())) {
                mockMvc.perform(delete("/api/v1/event-config/custom-fields/" + f.get("id").asLong())
                                .header("X-API-Key", ADMIN_KEY))
                        .andExpect(status().isNoContent());
            }
        }

        String csvPayload = """
                division,display_name,athlete_name,athlete_surname,gender,box_club,country
                Scaled Women,Elena Neri,Elena,Neri,FEMALE,CrossFit Napoli,ITA
                Scaled Women,Chiara Sole,Chiara,Sole,FEMALE,CrossFit Bari,ITA
                """;
        mockMvc.perform(post("/api/v1/participants/import-csv")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType("text/csv")
                        .content(csvPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.importedCount").value(2))
                .andExpect(jsonPath("$.skippedCount").value(0));

        mockMvc.perform(get("/api/v1/leaderboard/division/{divId}/export-csv", eliteMenDivId))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Marco Rossi")));

        mockMvc.perform(get("/api/v1/heats/export-csv?workoutId=" + workout1Id))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Main Floor")));
    }

    @Test
    void highPointSystemWithFinalMultiplierAndPostCutExclusion() throws Exception {
        // Configure HIGH_POINT table [100, 90, 80]
        mockMvc.perform(put("/api/v1/event-config")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "High Point Cup",
                                  "scoringSystem": "HIGH_POINT",
                                  "highPointTable": [100, 90, 80],
                                  "tiebreakStrategy": "COUNTBACK_THEN_LAST_WORKOUT",
                                  "autoValidateScores": true
                                }
                                """))
                .andExpect(status().isOk());

        long divId = createAndGetId("/api/v1/divisions", ADMIN_KEY, """
                {"name": "RX Women", "teamSize": 1, "genderRule": "FEMALE"}
                """);
        long arenaId = createAndGetId("/api/v1/arenas", ADMIN_KEY, """
                {"name": "Arena A", "laneCount": 4}
                """);

        long a1 = createAndGetId("/api/v1/participants", ADMIN_KEY, """
                {"divisionId":%d, "displayName":"Anna", "waiverAccepted":true}
                """.formatted(divId));
        long a2 = createAndGetId("/api/v1/participants", ADMIN_KEY, """
                {"divisionId":%d, "displayName":"Bea", "waiverAccepted":true}
                """.formatted(divId));
        long a3 = createAndGetId("/api/v1/participants", ADMIN_KEY, """
                {"divisionId":%d, "displayName":"Carla", "waiverAccepted":true}
                """.formatted(divId));

        // Event 1 (1x): Anna 1st (100), Bea 2nd (90), Carla 3rd (80)
        JsonNode w1 = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Qualifier WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreLabel":"1","scoreType":"REPS","pointsMultiplier":1.0}]
                }
                """.formatted(divId));
        long w1Id = w1.get("id").asLong();
        long b1Id = w1.get("blocks").get(0).get("id").asLong();

        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + a1 + ",\"workoutBlockId\":" + b1Id + ",\"reps\":200}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + a2 + ",\"workoutBlockId\":" + b1Id + ",\"reps\":180}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + a3 + ",\"workoutBlockId\":" + b1Id + ",\"reps\":150}");

        // Cut to Top 2 -> Carla is cut after event 1
        mockMvc.perform(post("/api/v1/workouts/{id}/apply-cut", w1Id)
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"topN\": 2}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.eliminatedParticipantIds[0]").value(a3));

        // Final Event 2 (2x multiplier): Bea beats Anna (200 vs 180) -> Bea total 90+200=290, Anna 100+180=280, Carla stays cut at 80!
        JsonNode w2 = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Grand Final",
                  "eventNumber": 2,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "isFinal": true,
                  "blocks": [{"blockType":"FOR_TIME","timeCapSeconds":600,"scored":true,"scoreLabel":"FINAL","scoreType":"TIME","pointsMultiplier":2.0}]
                }
                """.formatted(divId));
        long w2Id = w2.get("id").asLong();
        long b2Id = w2.get("blocks").get(0).get("id").asLong();

        // Generate Final heats -> ONLY 2 advancing athletes should be placed (Carla excluded!)
        MvcResult finalHeatRes = mockMvc.perform(post("/api/v1/heats/generate")
                        .header("X-API-Key", ADMIN_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "workoutId": %d,
                                  "arenaId": %d,
                                  "firstHeatStartTime": "2026-12-01T16:00:00",
                                  "seedingStrategy": "LEADERBOARD_ASC",
                                  "centerLaneSeeding": true
                                }
                                """.formatted(w2Id, arenaId)))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode finalHeat = objectMapper.readTree(finalHeatRes.getResponse().getContentAsString()).get(0);
        int occupiedLanes = 0;
        for (JsonNode lane : finalHeat.get("lanes")) {
            if (!lane.get("participantId").isNull()) {
                occupiedLanes++;
                assertThat(lane.get("participantId").asLong()).isNotEqualTo(a3);
            }
        }
        assertThat(occupiedLanes).isEqualTo(2);

        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + a2 + ",\"workoutBlockId\":" + b2Id + ",\"timeSeconds\":290}");
        postJson("/api/v1/scores", JUDGE_KEY, "{\"participantId\":" + a1 + ",\"workoutBlockId\":" + b2Id + ",\"timeSeconds\":310}");

        mockMvc.perform(get("/api/v1/leaderboard/division/{divId}", divId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scoringSystem").value("HIGH_POINT"))
                .andExpect(jsonPath("$.standings[0].participantId").value(a2))
                .andExpect(jsonPath("$.standings[0].totalPoints").value(290))
                .andExpect(jsonPath("$.standings[1].participantId").value(a1))
                .andExpect(jsonPath("$.standings[1].totalPoints").value(280))
                .andExpect(jsonPath("$.standings[2].participantId").value(a3))
                .andExpect(jsonPath("$.standings[2].cut").value(true))
                .andExpect(jsonPath("$.standings[2].totalPoints").value(80))
                .andExpect(jsonPath("$.standings[2].placements[1].formattedScore").value("CUT"));
    }

    private long createAndGetId(String url, String apiKey, String jsonBody) throws Exception {
        return postJson(url, apiKey, jsonBody).get("id").asLong();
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
