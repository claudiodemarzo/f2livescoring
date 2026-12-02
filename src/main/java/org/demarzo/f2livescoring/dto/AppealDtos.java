package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.demarzo.f2livescoring.model.AppealStatus;
import org.demarzo.f2livescoring.model.ScoreOutcome;

import java.math.BigDecimal;
import java.time.Instant;

public final class AppealDtos {

    private AppealDtos() {
    }

    public record CreateAppealRequest(
            @NotNull Long scoreId,
            @NotBlank String reason,
            String requestedAdjustment,
            String participantPin,
            String submittedBy
    ) {
    }

    public record ScoreAdjustment(
            ScoreOutcome outcome,
            BigDecimal timeSeconds,
            Integer reps,
            BigDecimal numericValue,
            BigDecimal tiebreakSeconds,
            Integer penaltyReps,
            BigDecimal penaltySeconds,
            String notes
    ) {
    }

    public record ReviewAppealRequest(
            @NotNull AppealStatus decision,
            String resolutionNotes,
            ScoreAdjustment scoreAdjustment
    ) {
    }

    public record AppealResponse(
            Long id,
            Long scoreId,
            Long participantId,
            String participantName,
            Long workoutId,
            String workoutName,
            String scoreLabel,
            String reason,
            String requestedAdjustment,
            AppealStatus status,
            String submittedBy,
            Instant submittedAt,
            String reviewedBy,
            String resolutionNotes,
            Instant resolvedAt
    ) {
    }
}
