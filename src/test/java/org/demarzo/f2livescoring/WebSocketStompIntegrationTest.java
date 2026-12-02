package org.demarzo.f2livescoring;

import org.demarzo.f2livescoring.dto.ArenaDtos.ArenaRequest;
import org.demarzo.f2livescoring.dto.AthleteDtos.AthleteRequest;
import org.demarzo.f2livescoring.dto.DivisionDtos.DivisionRequest;
import org.demarzo.f2livescoring.dto.HeatDtos.*;
import org.demarzo.f2livescoring.dto.ParticipantDtos.MemberInput;
import org.demarzo.f2livescoring.dto.ParticipantDtos.RegisterParticipantRequest;
import org.demarzo.f2livescoring.dto.WorkoutDtos.WorkoutBlockRequest;
import org.demarzo.f2livescoring.dto.WorkoutDtos.WorkoutRequest;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.security.ApiKeyService;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.AuthPrincipal;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.messaging.converter.JacksonJsonMessageConverter;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.BEFORE_EACH_TEST_METHOD)
class WebSocketStompIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private DivisionService divisionService;
    @Autowired
    private ParticipantService participantService;
    @Autowired
    private WorkoutService workoutService;
    @Autowired
    private ArenaService arenaService;
    @Autowired
    private HeatService heatService;

    @Test
    void stompClientReceivesRealTimeTimerAndLiveRepByRepUpdates() throws Exception {
        long heatId;
        int targetLane;

        // Seed minimal heat via services under ADMIN context
        AuthContext.set(new AuthPrincipal(Role.ADMIN, "test-admin", null));
        try {
            var div = divisionService.create(new DivisionRequest("WS Men", null, 1, GenderRule.ANY, null, null, null, null, 0, true));
            var participant = participantService.register(new RegisterParticipantRequest(
                    div.id(), "Live Athlete", 1, "Box WS", "ITA", true, null,
                    List.of(new MemberInput(null, new AthleteRequest("Live", "Athlete", null, Gender.MALE, null, "Box WS", "ITA", null, null, null), true))
            ));
            var workout = workoutService.create(new WorkoutRequest(
                    "WS AMRAP", 1, div.id(), null, null, null, WorkoutStatus.PUBLISHED, null, true, false, null, 10,
                    List.of(new WorkoutBlockRequest(0, "AMRAP", WorkoutBlockType.AMRAP, null, 600L, null, true, "1", ScoreType.REPS, null, false, null, BigDecimal.ONE, List.of()))
            ));
            var arena = arenaService.create(new ArenaRequest("WS Floor", 4, null, true));
            var heat = heatService.create(new HeatRequest(workout.id(), arena.id(), 1, "WS Heat 1", LocalDateTime.now(), 10, 0));
            heatService.assignLane(heat.id(), 1, new AssignLaneRequest(participant.id(), null));
            heatId = heat.id();
            targetLane = 1;
        } finally {
            AuthContext.clear();
        }

        WebSocketStompClient stompClient = new WebSocketStompClient(new StandardWebSocketClient());
        stompClient.setMessageConverter(new JacksonJsonMessageConverter());

        StompHeaders connectHeaders = new StompHeaders();
        connectHeaders.add(ApiKeyService.HEADER_API_KEY, "test-head-judge-key");

        BlockingQueue<HeatResponse> received = new LinkedBlockingQueue<>();

        StompSession session = stompClient.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                connectHeaders,
                new StompSessionHandlerAdapter() {}
        ).get(5, TimeUnit.SECONDS);

        session.subscribe("/topic/heats/" + heatId, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return HeatResponse.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                received.offer((HeatResponse) payload);
            }
        });

        // Wait briefly for subscription registration
        Thread.sleep(200);

        // 1. Send timer START command over STOMP
        session.send("/app/heats/" + heatId + "/timer", new TimerActionRequest("start", 0));
        HeatResponse started = received.poll(5, TimeUnit.SECONDS);
        assertThat(started).isNotNull();
        assertThat(started.timer().status()).isEqualTo(HeatStatus.RUNNING);

        // 2. Send live rep-by-rep update (+15 reps) over STOMP
        session.send("/app/heats/" + heatId + "/lanes/" + targetLane + "/update",
                new LiveLaneUpdateRequest(LaneLiveStatus.ACTIVE, 0, 1, 0, null, 15, null, null, null, null, null, null));

        HeatResponse repUpdate = received.poll(5, TimeUnit.SECONDS);
        assertThat(repUpdate).isNotNull();
        HeatLaneResponse lane1 = repUpdate.lanes().stream()
                .filter(l -> l.laneNumber() == targetLane)
                .findFirst()
                .orElseThrow();
        assertThat(lane1.currentReps()).isEqualTo(15);
        assertThat(lane1.liveRank()).isEqualTo(1);

        session.disconnect();
    }

    @Test
    void stompRejectsPublicSubscriptionToPrivateJudgeNotes() throws Exception {
        WebSocketStompClient stompClient = new WebSocketStompClient(new StandardWebSocketClient());
        stompClient.setMessageConverter(new JacksonJsonMessageConverter());

        BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();

        StompSession session = stompClient.connectAsync(
                "ws://localhost:" + port + "/ws",
                new WebSocketHttpHeaders(),
                new StompHeaders(), // No API key -> PUBLIC
                new StompSessionHandlerAdapter() {
                    @Override
                    public void handleException(StompSession s, StompCommand cmd, StompHeaders h, byte[] payload, Throwable ex) {
                        errors.offer(ex);
                    }

                    @Override
                    public void handleTransportError(StompSession s, Throwable ex) {
                        errors.offer(ex);
                    }
                }
        ).get(5, TimeUnit.SECONDS);

        session.subscribe("/topic/judge-notes", new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return String.class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
            }
        });

        Throwable error = errors.poll(5, TimeUnit.SECONDS);
        assertThat(error).isNotNull();
    }
}
