package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.demarzo.f2livescoring.model.HeatStatus;
import org.demarzo.f2livescoring.model.LaneLiveStatus;
import org.demarzo.f2livescoring.model.SeedingStrategy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

public final class HeatDtos {

    private HeatDtos() {
    }

    public record HeatRequest(
            @NotNull Long workoutId,
            @NotNull Long arenaId,
            @Min(1) Integer heatNumber,
            @Size(max = 200) String name,
            LocalDateTime scheduledStartTime,
            @Min(1) Integer durationMinutes,
            @Min(0) Integer countdownSeconds
    ) {
    }

    public record GenerateHeatsRequest(
            @NotNull Long workoutId,
            @NotNull Long arenaId,
            @NotNull LocalDateTime firstHeatStartTime,
            @Min(1) Integer durationMinutes,
            @Min(0) Integer changeoverMinutes,
            @Min(1) Integer lanesPerHeat,
            SeedingStrategy seedingStrategy,
            Boolean centerLaneSeeding,
            Boolean onlyCheckedIn,
            Boolean autoAssignJudges,
            Boolean replaceExisting
    ) {
    }

    public record ShiftScheduleRequest(
            Long arenaId,
            Long workoutId,
            List<Long> heatIds,
            @NotNull @Min(-525600) @Max(525600) Integer shiftMinutes
    ) {
    }

    public record AssignLaneRequest(
            Long participantId,
            Long judgeId
    ) {
    }

    public record SwapLanesRequest(
            @NotNull Long sourceHeatId,
            @NotNull @Min(1) Integer sourceLaneNumber,
            @NotNull Long targetHeatId,
            @NotNull @Min(1) Integer targetLaneNumber
    ) {
    }

    public record TimerActionRequest(
            String action,
            @Min(0) Integer countdownSeconds
    ) {
    }

    public record LiveLaneUpdateRequest(
            LaneLiveStatus liveStatus,
            @Min(0) Integer currentBlockIndex,
            @Min(1) Integer currentRound,
            @Min(0) Integer currentMovementIndex,
            @Min(0) Integer currentReps,
            Integer repDelta,
            Integer noRepDelta,
            @Min(0) Integer noRepCount,
            @DecimalMin("0.0") @Digits(integer = 8, fraction = 2) BigDecimal currentWeight,
            @DecimalMin("0.0") @Digits(integer = 7, fraction = 3) BigDecimal tiebreakSeconds,
            @DecimalMin("0.0") @Digits(integer = 7, fraction = 3) BigDecimal finishTimeSeconds,
            @Size(max = 64) String judgeCode
    ) {
    }

    public record HeatLaneResponse(
            Long id,
            int laneNumber,
            Long participantId,
            String participantName,
            Integer bibNumber,
            String boxClub,
            String country,
            Long judgeId,
            String judgeName,
            String judgeCode,
            LaneLiveStatus liveStatus,
            int currentBlockIndex,
            int currentRound,
            int currentMovementIndex,
            int currentReps,
            int noRepCount,
            BigDecimal currentWeight,
            BigDecimal lastTiebreakSeconds,
            BigDecimal finishTimeSeconds,
            Integer liveRank,
            Instant lastUpdatedAt
    ) {
    }

    public record HeatTimerState(
            HeatStatus status,
            int countdownSeconds,
            Instant timerStartedAt,
            Instant timerPausedAt,
            long accumulatedPausedMillis,
            Instant timerStoppedAt,
            long elapsedMillis,
            Instant serverTime
    ) {
    }

    public record HeatResponse(
            Long id,
            Long workoutId,
            int eventNumber,
            String workoutName,
            Long divisionId,
            String divisionName,
            Long arenaId,
            String arenaName,
            int heatNumber,
            String name,
            LocalDateTime scheduledStartTime,
            int durationMinutes,
            HeatTimerState timer,
            List<HeatLaneResponse> lanes
    ) {
    }
}
