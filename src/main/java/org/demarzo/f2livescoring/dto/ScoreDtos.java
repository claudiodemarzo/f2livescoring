package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.demarzo.f2livescoring.model.ScoreOutcome;
import org.demarzo.f2livescoring.model.ScoreStatus;
import org.demarzo.f2livescoring.model.ScoreType;

import java.math.BigDecimal;
import java.time.Instant;

public final class ScoreDtos {

    private ScoreDtos() {
    }

    public record SubmitScoreRequest(
            @NotNull Long participantId,
            @NotNull Long workoutBlockId,
            Long heatLaneId,
            Long judgeId,
            String judgeCode,
            ScoreOutcome outcome,
            @DecimalMin("0") @Digits(integer = 7, fraction = 3) BigDecimal timeSeconds,
            @Min(0) Integer reps,
            @DecimalMin("0") @Digits(integer = 9, fraction = 3) BigDecimal numericValue,
            @DecimalMin("0") @Digits(integer = 7, fraction = 3) BigDecimal tiebreakSeconds,
            @Min(0) Integer penaltyReps,
            @DecimalMin("0") @Digits(integer = 7, fraction = 3) BigDecimal penaltySeconds,
            @Min(0) Integer noRepCount,
            Boolean athleteConfirmed,
            String athletePin,
            String notes,
            String reason
    ) {
    }

    public record ConfirmScoreRequest(
            String confirmationPin,
            Boolean staffOverride
    ) {
    }

    public record ScoreStatusActionRequest(
            String reason
    ) {
    }

    public record ScoreResponse(
            Long id,
            Long participantId,
            String participantName,
            Integer bibNumber,
            Long divisionId,
            Long workoutId,
            int eventNumber,
            String workoutName,
            Long workoutBlockId,
            String scoreLabel,
            ScoreType scoreType,
            Long heatLaneId,
            Long judgeId,
            String judgeName,
            ScoreOutcome outcome,
            ScoreStatus status,
            BigDecimal timeSeconds,
            BigDecimal effectiveTimeSeconds,
            Integer reps,
            Integer effectiveReps,
            BigDecimal numericValue,
            BigDecimal tiebreakSeconds,
            int penaltyReps,
            BigDecimal penaltySeconds,
            int noRepCount,
            String formattedDisplay,
            boolean athleteConfirmed,
            Instant athleteConfirmedAt,
            String validatedBy,
            Instant validatedAt,
            String notes,
            Instant submittedAt,
            Instant updatedAt
    ) {
    }

    public record ScoreAuditLogResponse(
            Long id,
            Long scoreId,
            String action,
            String actor,
            String actorRole,
            String previousSnapshotJson,
            String newSnapshotJson,
            String reason,
            Instant createdAt
    ) {
    }
}
