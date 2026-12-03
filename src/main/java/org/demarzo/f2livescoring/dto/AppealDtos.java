package org.demarzo.f2livescoring.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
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
            @Size(max = 150) String submittedBy
    ) {
    }

    public record ScoreAdjustment(
            ScoreOutcome outcome,
            @DecimalMin("0") @Digits(integer = 7, fraction = 3) BigDecimal timeSeconds,
            @Min(0) Integer reps,
            @DecimalMin("0") @Digits(integer = 9, fraction = 3) BigDecimal numericValue,
            @DecimalMin("0") @Digits(integer = 7, fraction = 3) BigDecimal tiebreakSeconds,
            @Min(0) Integer penaltyReps,
            @DecimalMin("0") @Digits(integer = 7, fraction = 3) BigDecimal penaltySeconds,
            String notes
    ) {
    }

    public record ReviewAppealRequest(
            @NotNull AppealStatus decision,
            String resolutionNotes,
            @Valid ScoreAdjustment scoreAdjustment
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
