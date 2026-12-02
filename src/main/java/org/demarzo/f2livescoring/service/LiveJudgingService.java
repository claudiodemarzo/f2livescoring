package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.demarzo.f2livescoring.dto.HeatDtos.HeatResponse;
import org.demarzo.f2livescoring.dto.HeatDtos.LiveLaneUpdateRequest;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Heat;
import org.demarzo.f2livescoring.model.HeatLane;
import org.demarzo.f2livescoring.model.LaneLiveStatus;
import org.demarzo.f2livescoring.repository.HeatLaneRepository;
import org.demarzo.f2livescoring.repository.JudgeRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;

@Slf4j
@Service
@RequiredArgsConstructor
public class LiveJudgingService {

    private final HeatLaneRepository heatLaneRepository;
    private final JudgeRepository judgeRepository;
    private final HeatService heatService;

    @Transactional
    public HeatResponse updateLaneLive(Long heatId, int laneNumber, LiveLaneUpdateRequest req) {
        HeatLane lane = heatLaneRepository.findByHeatIdAndLaneNumber(heatId, laneNumber)
                .orElseThrow(() -> new ResourceNotFoundException("Heat lane not found: heat=" + heatId + ", lane=" + laneNumber));

        if (lane.getParticipant() == null) {
            throw new BadRequestException("Cannot judge empty lane " + laneNumber + " in heat " + heatId);
        }

        Instant now = Instant.now();
        Heat heat = lane.getHeat();

        String judgeCode = req.judgeCode() != null && !req.judgeCode().isBlank()
                ? req.judgeCode().trim()
                : AuthContext.current().judgeCode();
        if (judgeCode != null && lane.getJudge() == null) {
            judgeRepository.findByCodeIgnoreCase(judgeCode).ifPresent(lane::setJudge);
        }

        if (req.currentBlockIndex() != null) {
            lane.setCurrentBlockIndex(Math.max(0, req.currentBlockIndex()));
        }
        if (req.currentRound() != null) {
            lane.setCurrentRound(Math.max(1, req.currentRound()));
        }
        if (req.currentMovementIndex() != null) {
            lane.setCurrentMovementIndex(Math.max(0, req.currentMovementIndex()));
        }
        if (req.currentReps() != null) {
            lane.setCurrentReps(Math.max(0, req.currentReps()));
        } else if (req.repDelta() != null) {
            lane.setCurrentReps(Math.max(0, lane.getCurrentReps() + req.repDelta()));
        }

        if (req.noRepCount() != null) {
            lane.setNoRepCount(Math.max(0, req.noRepCount()));
        } else if (req.noRepDelta() != null) {
            lane.setNoRepCount(Math.max(0, lane.getNoRepCount() + req.noRepDelta()));
        }

        if (req.currentWeight() != null) {
            lane.setCurrentWeight(req.currentWeight());
        }
        if (req.tiebreakSeconds() != null) {
            lane.setLastTiebreakSeconds(req.tiebreakSeconds());
        }

        if (req.liveStatus() != null) {
            lane.setLiveStatus(req.liveStatus());
            if (req.liveStatus() == LaneLiveStatus.FINISHED) {
                if (req.finishTimeSeconds() != null) {
                    lane.setFinishTimeSeconds(req.finishTimeSeconds());
                } else if (lane.getFinishTimeSeconds() == null && heat.getTimerStartedAt() != null) {
                    long elapsedMs = Math.max(0L, heat.computeElapsedMillis(now));
                    lane.setFinishTimeSeconds(BigDecimal.valueOf(elapsedMs).divide(BigDecimal.valueOf(1000), 3, RoundingMode.HALF_UP));
                }
            }
        } else if (lane.getLiveStatus() == LaneLiveStatus.WAITING) {
            lane.setLiveStatus(LaneLiveStatus.ACTIVE);
        }

        if (req.finishTimeSeconds() != null) {
            lane.setFinishTimeSeconds(req.finishTimeSeconds());
        }

        lane.setLastUpdatedAt(now);
        heatLaneRepository.save(lane);

        HeatResponse heatResponse = heatService.toResponse(heatService.getDetailedEntity(heatId));
        heatService.broadcastHeatUpdate(heatResponse);
        return heatResponse;
    }
}
