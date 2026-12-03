package org.demarzo.f2livescoring;

import org.demarzo.f2livescoring.dto.HeatDtos.LiveLaneUpdateRequest;
import org.demarzo.f2livescoring.dto.HeatDtos.TimerActionRequest;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteRequest;
import org.demarzo.f2livescoring.model.LaneLiveStatus;
import org.demarzo.f2livescoring.repository.JudgeNoteRepository;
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
import org.springframework.messaging.converter.StringMessageConverter;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Type;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StompAndHeatSecurityTest {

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
    private JudgeNoteRepository judgeNoteRepository;

    @BeforeEach
    void resetBefore() {
        cleanDatabase();
    }

    @AfterEach
    void resetAfter() {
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
                SET leaderboard_frozen = FALSE, frozen_after_event_number = NULL
                WHERE id = 1
                """);
    }

    @Test
    void stompRejectsDirectSendToTopicWithErrorFrameAndBlocksDelivery() throws Exception {
        BlockingQueue<String> receivedBySpectator = new LinkedBlockingQueue<>();
        BlockingQueue<Throwable> attackerErrors = new LinkedBlockingQueue<>();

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
        Thread.sleep(200);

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

        try {
            attackerSession.send("/topic/announcements", "{\"title\":\"FORGED\",\"message\":\"Evacuate\"}");

            String forged = receivedBySpectator.poll(800, TimeUnit.MILLISECONDS);
            Throwable err = attackerErrors.poll(1000, TimeUnit.MILLISECONDS);

            assertThat(forged).isNull();
            assertThat(err).isNotNull();
        } finally {
            if (spectatorSession.isConnected()) spectatorSession.disconnect();
            if (attackerSession.isConnected()) attackerSession.disconnect();
        }
    }

    @Test
    void stompDoubleSlashDestinationsDoNotBypassAuthorization() throws Exception {
        long heatId = seedActiveHeat();
        BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();

        StompSession publicSession = connectJsonStomp(null, errors);
        try {
            publicSession.send("/app//judge-notes", new JudgeNoteRequest(null, null, "Double slash bypass", false, "Anon", null));
            Throwable err1 = errors.poll(1000, TimeUnit.MILLISECONDS);
            assertThat(err1).isNotNull();
        } finally {
            if (publicSession.isConnected()) publicSession.disconnect();
        }

        BlockingQueue<Throwable> errors2 = new LinkedBlockingQueue<>();
        StompSession publicSession2 = connectJsonStomp(null, errors2);
        try {
            publicSession2.send("/app//heats/" + heatId + "/lanes/1/update",
                    new LiveLaneUpdateRequest(LaneLiveStatus.ACTIVE, 0, 1, 0, 777, null, null, null, null, null, null, null));
            Throwable err2 = errors2.poll(1000, TimeUnit.MILLISECONDS);
            assertThat(err2).isNotNull();
        } finally {
            if (publicSession2.isConnected()) publicSession2.disconnect();
        }

        BlockingQueue<Throwable> judgeTimerErrors = new LinkedBlockingQueue<>();
        StompSession judgeSession = connectJsonStomp(JUDGE_KEY, judgeTimerErrors);
        try {
            judgeSession.send("/app//heats/" + heatId + "//timer", new TimerActionRequest("stop", null));
            Throwable err3 = judgeTimerErrors.poll(1000, TimeUnit.MILLISECONDS);
            assertThat(err3).isNotNull();
        } finally {
            if (judgeSession.isConnected()) judgeSession.disconnect();
        }

        assertThat(judgeNoteRepository.findAll()).isEmpty();
        mockMvc.perform(get("/api/v1/heats/{id}", heatId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes[0].currentReps").value(0))
                .andExpect(jsonPath("$.timer.status").value("RUNNING"));
    }

    @Test
    void stompRejectsAntPatternSubscribeBypassesToPrivateJudgeNotes() throws Exception {
        for (String pattern : new String[]{"/topic/judge-note?", "/topic/?udge-notes", "/topic/{x}", "/**", "/*/*"}) {
            BlockingQueue<String> leaked = new LinkedBlockingQueue<>();
            BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();

            WebSocketStompClient client = new WebSocketStompClient(new StandardWebSocketClient());
            client.setMessageConverter(new StringMessageConverter());
            StompSession session = client.connectAsync(
                    "ws://localhost:" + port + "/ws",
                    new WebSocketHttpHeaders(),
                    new StompHeaders(), // PUBLIC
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

            try {
                session.subscribe(pattern, new StompFrameHandler() {
                    @Override
                    public Type getPayloadType(StompHeaders headers) {
                        return String.class;
                    }

                    @Override
                    public void handleFrame(StompHeaders headers, Object payload) {
                        leaked.offer((String) payload);
                    }
                });

                Throwable err = errors.poll(1500, TimeUnit.MILLISECONDS);
                assertThat(err)
                        .as("PUBLIC SUBSCRIBE to '%s' must be rejected with STOMP ERROR", pattern)
                        .isNotNull();

                mockMvc.perform(post("/api/v1/judge-notes")
                                .header("X-API-Key", JUDGE_KEY)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"message\":\"SECRET NOTE FOR " + pattern + "\"}"))
                        .andExpect(status().isCreated());

                assertThat(leaked.poll(300, TimeUnit.MILLISECONDS))
                        .as("PUBLIC SUBSCRIBE to '%s' must not receive private judge-notes", pattern)
                        .isNull();
            } finally {
                if (session.isConnected()) session.disconnect();
            }
        }
    }

    @Test
    void stompRejectsDotDotTraversalSendToBrokerTopicEvenForAuthenticatedJudge() throws Exception {
        BlockingQueue<String> receivedByListener = new LinkedBlockingQueue<>();
        BlockingQueue<Throwable> judgeErrors = new LinkedBlockingQueue<>();

        WebSocketStompClient listenerClient = new WebSocketStompClient(new StandardWebSocketClient());
        listenerClient.setMessageConverter(new StringMessageConverter());
        StompHeaders listenerHeaders = new StompHeaders();
        listenerHeaders.add(ApiKeyService.HEADER_API_KEY, JUDGE_KEY);
        StompSession listenerSession = listenerClient.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                listenerHeaders,
                new StompSessionHandlerAdapter() {}
        ).get(5, TimeUnit.SECONDS);

        listenerSession.subscribe("/topic/broadcast/../../app/judge-notes", new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return String.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                receivedByListener.offer((String) payload);
            }
        });
        Thread.sleep(200);

        StompSession judgeSession = connectJsonStomp(JUDGE_KEY, judgeErrors);
        try {
            judgeSession.send("/topic/broadcast/../../app/judge-notes",
                    new JudgeNoteRequest(null, null, "Traversal spoof", false, "Judge", null));

            Throwable err = judgeErrors.poll(1500, TimeUnit.MILLISECONDS);
            assertThat(err)
                    .as("SEND to '/topic/broadcast/../../app/judge-notes' must be rejected even for JUDGE")
                    .isNotNull();
            assertThat(receivedByListener.poll(300, TimeUnit.MILLISECONDS)).isNull();
            assertThat(judgeNoteRepository.findAll()).isEmpty();
        } finally {
            if (listenerSession.isConnected()) listenerSession.disconnect();
            if (judgeSession.isConnected()) judgeSession.disconnect();
        }
    }

    @Test
    void stompJudgeNotesRejectBlankAndNullMessages() throws Exception {
        StompSession judgeSession = connectJsonStomp(JUDGE_KEY, new LinkedBlockingQueue<>());
        try {
            judgeSession.send("/app/judge-notes", new JudgeNoteRequest(null, null, "   ", false, "Judge", null));
            judgeSession.send("/app/judge-notes", new JudgeNoteRequest(null, null, null, false, "Judge", null));
            Thread.sleep(400);
            assertThat(judgeNoteRepository.findAll()).isEmpty();
        } finally {
            if (judgeSession.isConnected()) judgeSession.disconnect();
        }
    }

    @Test
    void publicHeatEndpointsAndOverlayDoNotLeakPrivateJudgeCodes() throws Exception {
        long divId = postJson("/api/v1/divisions", ADMIN_KEY,
                "{\"name\":\"SecDiv\",\"teamSize\":1,\"genderRule\":\"ANY\"}").get("id").asLong();
        long participantId = postJson("/api/v1/participants", ADMIN_KEY,
                "{\"divisionId\":" + divId + ",\"displayName\":\"Ath 1\",\"waiverAccepted\":true}").get("id").asLong();
        long workoutId = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Sec WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId)).get("id").asLong();
        long arenaId = postJson("/api/v1/arenas", ADMIN_KEY,
                "{\"name\":\"Sec Arena\",\"laneCount\":4}").get("id").asLong();
        long judgeId = postJson("/api/v1/judges", HEAD_JUDGE_KEY,
                "{\"name\":\"Secret\",\"surname\":\"Judge\",\"code\":\"JDG-PRIV-99\"}").get("id").asLong();
        long heatId = postJson("/api/v1/heats", ADMIN_KEY,
                "{\"workoutId\":" + workoutId + ",\"arenaId\":" + arenaId + ",\"heatNumber\":1}").get("id").asLong();

        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + participantId + ",\"judgeId\":" + judgeId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes[0].judgeCode").value("JDG-PRIV-99"));

        // Public GET /heats/{id}, /heats/{id}/live, /heats, and /broadcast/overlay must mask judgeCode
        for (String url : new String[]{"/api/v1/heats/" + heatId, "/api/v1/heats/" + heatId + "/live"}) {
            JsonNode heat = objectMapper.readTree(
                    mockMvc.perform(get(url))
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString());
            assertThat(heat.get("lanes").get(0).get("judgeCode").isNull()).isTrue();
            assertThat(heat.get("lanes").get(0).get("judgeName").asText()).isEqualTo("Secret Judge");
        }

        // Staff JUDGE caller still receives judgeCode
        mockMvc.perform(get("/api/v1/heats/{id}", heatId).header("X-API-Key", JUDGE_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lanes[0].judgeCode").value("JDG-PRIV-99"));

        // Broadcast overlay never exposes judgeCode
        mockMvc.perform(put("/api/v1/broadcast/state")
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"activeScene\":\"LIVE_HEAT\",\"activeHeatId\":" + heatId + "}"))
                .andExpect(status().isOk());

        JsonNode overlay = objectMapper.readTree(
                mockMvc.perform(get("/api/v1/broadcast/overlay"))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString());
        assertThat(overlay.get("activeHeat").get("lanes").get(0).get("judgeCode").isNull()).isTrue();
    }

    @Test
    void stomp12StompHandshakeFrameAuthenticatesValidKeysAndRejectsInvalidKeys() throws Exception {
        // 1. Invalid API key over STOMP 1.2 'STOMP' frame must NOT return CONNECTED
        List<String> badKeyFrames = sendRawStompFrames(
                "STOMP\naccept-version:1.2\nhost:localhost\nX-API-Key:completely-invalid-key\n\n\u0000"
        );
        assertThat(badKeyFrames).noneSatisfy(f -> assertThat(f).startsWith("CONNECTED"));

        // 2. Valid JUDGE key over STOMP 1.2 'STOMP' frame must authenticate StompPrincipal for /topic/judge-notes
        List<String> validJudgeFrames = sendRawStompFrames(
                "STOMP\naccept-version:1.2\nhost:localhost\nX-API-Key:" + JUDGE_KEY + "\n\n\u0000",
                "SUBSCRIBE\nid:sub-0\ndestination:/topic/judge-notes\nreceipt:r-1\n\n\u0000"
        );
        assertThat(validJudgeFrames).anySatisfy(f -> assertThat(f).startsWith("CONNECTED"));
        assertThat(validJudgeFrames).noneSatisfy(f -> assertThat(f).startsWith("ERROR"));
    }

    private List<String> sendRawStompFrames(String... frames) throws Exception {
        BlockingQueue<String> inbound = new LinkedBlockingQueue<>();
        StandardWebSocketClient client = new StandardWebSocketClient();
        WebSocketSession wsSession = client.execute(
                new TextWebSocketHandler() {
                    @Override
                    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
                        inbound.offer(message.getPayload().replace("\u0000", ""));
                    }
                },
                new WebSocketHttpHeaders(),
                URI.create("ws://localhost:" + port + "/ws")
        ).get(5, TimeUnit.SECONDS);

        List<String> received = new ArrayList<>();
        try {
            for (int i = 0; i < frames.length; i++) {
                if (!wsSession.isOpen()) {
                    break;
                }
                wsSession.sendMessage(new TextMessage(frames[i]));
                String reply = inbound.poll(1500, TimeUnit.MILLISECONDS);
                if (reply != null) {
                    received.add(reply);
                }
            }
            // Drain any trailing frame briefly
            String extra = inbound.poll(300, TimeUnit.MILLISECONDS);
            if (extra != null) {
                received.add(extra);
            }
        } finally {
            if (wsSession.isOpen()) {
                wsSession.close();
            }
        }
        return received;
    }

    private long seedActiveHeat() throws Exception {
        long divId = postJson("/api/v1/divisions", ADMIN_KEY,
                "{\"name\":\"WsSecDiv\",\"teamSize\":1,\"genderRule\":\"ANY\"}").get("id").asLong();
        long participantId = postJson("/api/v1/participants", ADMIN_KEY,
                "{\"divisionId\":" + divId + ",\"displayName\":\"Ws Ath\",\"waiverAccepted\":true}").get("id").asLong();
        long workoutId = postJson("/api/v1/workouts", ADMIN_KEY, """
                {
                  "name": "Ws WOD",
                  "eventNumber": 1,
                  "divisionId": %d,
                  "status": "PUBLISHED",
                  "blocks": [{"blockType":"AMRAP","timeCapSeconds":600,"scored":true,"scoreType":"REPS"}]
                }
                """.formatted(divId)).get("id").asLong();
        long arenaId = postJson("/api/v1/arenas", ADMIN_KEY,
                "{\"name\":\"Ws Arena\",\"laneCount\":4}").get("id").asLong();
        long heatId = postJson("/api/v1/heats", ADMIN_KEY,
                "{\"workoutId\":" + workoutId + ",\"arenaId\":" + arenaId + ",\"heatNumber\":1,\"countdownSeconds\":0}").get("id").asLong();
        mockMvc.perform(put("/api/v1/heats/{heatId}/lanes/1", heatId)
                        .header("X-API-Key", HEAD_JUDGE_KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"participantId\":" + participantId + "}"))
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

    private JsonNode postJson(String url, String apiKey, String jsonBody) throws Exception {
        MvcResult result = mockMvc.perform(post(url)
                        .header("X-API-Key", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonBody))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }
}
