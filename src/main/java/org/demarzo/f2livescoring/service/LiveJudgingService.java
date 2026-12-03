package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.demarzo.f2livescoring.dto.HeatDtos.HeatResponse;
import org.demarzo.f2livescoring.dto.HeatDtos.LiveLaneUpdateRequest;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Heat;
import org.demarzo.f2livescoring.model.HeatLane;
import org.demarzo.f2livescoring.model.HeatStatus;
import org.demarzo.f2livescoring.model.Judge;
import org.demarzo.f2livescoring.model.LaneLiveStatus;
import org.demarzo.f2livescoring.repository.HeatLaneRepository;
import org.demarzo.f2livescoring.repository.JudgeRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

@Slf4j
@Service
@RequiredArgsConstructor
public class LiveJudgingService {

    private static final int LOCK_STRIPES = 256;
    private static final Set<HeatStatus> JUDGING_ALLOWED_STATUSES = EnumSet.of(
            HeatStatus.COUNTDOWN,
            HeatStatus.RUNNING,
            HeatStatus.PAUSED,
            HeatStatus.FINISHED
    );

    private final HeatLaneRepository heatLaneRepository;
    private final JudgeRepository judgeRepository;
    private final HeatService heatService;
    private final TransactionTemplate transactionTemplate;
    private final ReentrantLock[] laneLocks = createLockStripes();

    private static ReentrantLock[] createLockStripes() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    private ReentrantLock lockForLane(Long heatId, int laneNumber) {
        long key = (heatId != null ? heatId * 31L : 0L) + laneNumber;
        return laneLocks[Math.floorMod(key, LOCK_STRIPES)];
    }

    public HeatResponse updateLaneLive(Long heatId, int laneNumber, LiveLaneUpdateRequest req) {
        validateRequest(req);

        Lock heatReadLock = heatService.readLockForHeat(heatId);
        ReentrantLock laneLock = lockForLane(heatId, laneNumber);
        heatReadLock.lock();
        try {
            laneLock.lock();
            try {
                HeatResponse heatResponse = transactionTemplate.execute(status -> doUpdateLaneLive(heatId, laneNumber, req));
                if (heatResponse != null) {
                    heatService.broadcastHeatUpdate(heatResponse);
                }
                return heatResponse;
            } finally {
                laneLock.unlock();
            }
        } finally {
            heatReadLock.unlock();
        }
    }

    private HeatResponse doUpdateLaneLive(Long heatId, int laneNumber, LiveLaneUpdateRequest req) {
        HeatLane lane = heatLaneRepository.findByHeatIdAndLaneNumberForUpdate(heatId, laneNumber)
                .orElseThrow(() -> new ResourceNotFoundException("Heat lane not found: heat=" + heatId + ", lane=" + laneNumber));

        if (lane.getParticipant() == null) {
            throw new BadRequestException("Cannot judge empty lane " + laneNumber + " in heat " + heatId);
        }

        Instant now = Instant.now();
        Heat heat = lane.getHeat();
        if (!JUDGING_ALLOWED_STATUSES.contains(heat.getStatus())) {
            throw new ConflictException("Cannot record live judging updates while heat is in status " + heat.getStatus());
        }
        boolean inActiveCountdown = (heat.getStatus() == HeatStatus.COUNTDOWN || heat.getStatus() == HeatStatus.PAUSED)
                && heat.computeElapsedMillis(now) < 0;
        if (inActiveCountdown && (req.liveStatus() == LaneLiveStatus.FINISHED || req.finishTimeSeconds() != null)) {
            throw new BadRequestException("Cannot mark lane FINISHED or record finishTimeSeconds while heat countdown is still active");
        }

        String judgeCode = req.judgeCode() != null && !req.judgeCode().isBlank()
                ? req.judgeCode().trim()
                : AuthContext.current().judgeCode();
        if (judgeCode != null && lane.getJudge() == null) {
            judgeRepository.findByCodeIgnoreCase(judgeCode)
                    .filter(Judge::isActive)
                    .ifPresent(lane::setJudge);
        }

        if (req.currentBlockIndex() != null) {
            int blockCount = heat.getWorkout().getBlocks() != null ? heat.getWorkout().getBlocks().size() : 0;
            int maxAllowedIndex = Math.max(0, blockCount - 1);
            if (req.currentBlockIndex() > maxAllowedIndex) {
                throw new BadRequestException("currentBlockIndex " + req.currentBlockIndex()
                        + " is out of bounds for workout with " + blockCount + " block(s) (valid: 0.." + maxAllowedIndex + ")");
            }
            lane.setCurrentBlockIndex(req.currentBlockIndex());
        }
        if (req.currentRound() != null) {
            lane.setCurrentRound(req.currentRound());
        }
        if (req.currentMovementIndex() != null) {
            lane.setCurrentMovementIndex(req.currentMovementIndex());
        }
        if (req.currentReps() != null) {
            lane.setCurrentReps(req.currentReps());
        } else if (req.repDelta() != null) {
            long nextReps = (long) lane.getCurrentReps() + req.repDelta();
            if (nextReps > Integer.MAX_VALUE) {
                throw new BadRequestException("repDelta causes currentReps to overflow maximum allowed integer value");
            }
            lane.setCurrentReps((int) Math.max(0L, nextReps));
        }

        if (req.noRepCount() != null) {
            lane.setNoRepCount(req.noRepCount());
        } else if (req.noRepDelta() != null) {
            long nextNoReps = (long) lane.getNoRepCount() + req.noRepDelta();
            if (nextNoReps > Integer.MAX_VALUE) {
                throw new BadRequestException("noRepDelta causes noRepCount to overflow maximum allowed integer value");
            }
            lane.setNoRepCount((int) Math.max(0L, nextNoReps));
        }

        if (req.currentWeight() != null) {
            lane.setCurrentWeight(req.currentWeight());
        }
        if (req.tiebreakSeconds() != null) {
            lane.setLastTiebreakSeconds(req.tiebreakSeconds());
        }

        if (req.liveStatus() != null) {
            if (req.liveStatus() != LaneLiveStatus.FINISHED && req.finishTimeSeconds() != null) {
                throw new BadRequestException("finishTimeSeconds can only be set when liveStatus is FINISHED");
            }
            lane.setLiveStatus(req.liveStatus());
            if (req.liveStatus() == LaneLiveStatus.FINISHED) {
                if (req.finishTimeSeconds() != null) {
                    lane.setFinishTimeSeconds(req.finishTimeSeconds());
                } else if (lane.getFinishTimeSeconds() == null && heat.getTimerStartedAt() != null) {
                    long elapsedMs = Math.max(0L, heat.computeElapsedMillis(now));
                    lane.setFinishTimeSeconds(BigDecimal.valueOf(elapsedMs).divide(BigDecimal.valueOf(1000), 3, RoundingMode.HALF_UP));
                }
            } else {
                lane.setFinishTimeSeconds(null);
            }
        } else {
            if (lane.getLiveStatus() == LaneLiveStatus.WAITING) {
                lane.setLiveStatus(LaneLiveStatus.ACTIVE);
            }
            if (req.finishTimeSeconds() != null) {
                lane.setFinishTimeSeconds(req.finishTimeSeconds());
            }
        }

        lane.setLastUpdatedAt(now);
        heatLaneRepository.saveAndFlush(lane);

        return heatService.toResponse(heatService.getDetailedEntity(heatId));
    }

    private void validateRequest(LiveLaneUpdateRequest req) {
        if (req == null) {
            throw new BadRequestException("Live lane update payload must not be null");
        }
        if (req.currentBlockIndex() != null && req.currentBlockIndex() < 0) {
            throw new BadRequestException("currentBlockIndex must be >= 0");
        }
        if (req.currentRound() != null && req.currentRound() < 1) {
            throw new BadRequestException("currentRound must be >= 1");
        }
        if (req.currentMovementIndex() != null && req.currentMovementIndex() < 0) {
            throw new BadRequestException("currentMovementIndex must be >= 0");
        }
        if (req.currentReps() != null && req.currentReps() < 0) {
            throw new BadRequestException("currentReps must be >= 0");
        }
        if (req.noRepCount() != null && req.noRepCount() < 0) {
            throw new BadRequestException("noRepCount must be >= 0");
        }
        if (req.currentWeight() != null && req.currentWeight().compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("currentWeight must be >= 0");
        }
        if (req.tiebreakSeconds() != null && req.tiebreakSeconds().compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("tiebreakSeconds must be >= 0");
        }
        if (req.finishTimeSeconds() != null && req.finishTimeSeconds().compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("finishTimeSeconds must be >= 0");
        }
    }
}
