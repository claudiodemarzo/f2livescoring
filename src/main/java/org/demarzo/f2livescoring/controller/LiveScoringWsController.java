package org.demarzo.f2livescoring.controller;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.HeatDtos.LiveLaneUpdateRequest;
import org.demarzo.f2livescoring.dto.HeatDtos.TimerActionRequest;
import org.demarzo.f2livescoring.dto.JudgeNoteDtos.JudgeNoteRequest;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.StompPrincipal;
import org.demarzo.f2livescoring.service.HeatService;
import org.demarzo.f2livescoring.service.JudgeNoteService;
import org.demarzo.f2livescoring.service.LiveJudgingService;
import org.springframework.messaging.handler.annotation.DestinationVariable;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Controller;

import java.security.Principal;

@Controller
@RequiredArgsConstructor
public class LiveScoringWsController {

    private final LiveJudgingService liveJudgingService;
    private final HeatService heatService;
    private final JudgeNoteService judgeNoteService;

    @MessageMapping("/heats/{heatId}/lanes/{laneNumber}/update")
    public void handleLiveLaneUpdate(
            @DestinationVariable Long heatId,
            @DestinationVariable int laneNumber,
            @Valid @Payload LiveLaneUpdateRequest request,
            Principal principal
    ) {
        runWithPrincipal(principal, () -> liveJudgingService.updateLaneLive(heatId, laneNumber, request));
    }

    @MessageMapping("/heats/{heatId}/timer")
    public void handleTimerCommand(
            @DestinationVariable Long heatId,
            @Valid @Payload TimerActionRequest request,
            Principal principal
    ) {
        runWithPrincipal(principal, () -> heatService.controlTimer(heatId, request.action(), request.countdownSeconds()));
    }

    @MessageMapping("/judge-notes")
    public void handleJudgeNote(
            @Valid @Payload JudgeNoteRequest request,
            Principal principal
    ) {
        runWithPrincipal(principal, () -> judgeNoteService.create(request));
    }

    private void runWithPrincipal(Principal principal, Runnable action) {
        try {
            if (principal instanceof StompPrincipal sp) {
                AuthContext.set(sp.getAuthPrincipal());
            }
            action.run();
        } finally {
            AuthContext.clear();
        }
    }
}
