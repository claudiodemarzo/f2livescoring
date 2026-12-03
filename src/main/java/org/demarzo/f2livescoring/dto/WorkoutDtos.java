package org.demarzo.f2livescoring.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.demarzo.f2livescoring.model.ScoreType;
import org.demarzo.f2livescoring.model.Unit;
import org.demarzo.f2livescoring.model.WorkoutBlockType;
import org.demarzo.f2livescoring.model.WorkoutStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

public final class WorkoutDtos {

    private WorkoutDtos() {
    }

    public record WorkoutMovementRequest(
            Long movementId,
            @Size(max = 150) String movementName,
            Integer orderIndex,
            @Min(0) Integer reps,
            @DecimalMin("0") @Digits(integer = 8, fraction = 2) BigDecimal volume,
            Unit unit,
            @Size(max = 255) String notes
    ) {
    }

    public record WorkoutBlockRequest(
            Integer orderIndex,
            @Size(max = 150) String name,
            @NotNull WorkoutBlockType blockType,
            @Min(0) Integer rounds,
            @Min(0) Long timeCapSeconds,
            @Min(0) Long intervalSeconds,
            Boolean scored,
            @Size(max = 50) String scoreLabel,
            ScoreType scoreType,
            @Min(0) Integer targetTotalReps,
            Boolean tiebreakEnabled,
            @Size(max = 150) String tiebreakLabel,
            @DecimalMin("0") @Digits(integer = 4, fraction = 2) BigDecimal pointsMultiplier,
            List<@Valid WorkoutMovementRequest> movements
    ) {
    }

    public record WorkoutRequest(
            @NotBlank @Size(max = 200) String name,
            @NotNull @Min(1) Integer eventNumber,
            @NotNull Long divisionId,
            String description,
            String movementStandards,
            String flowNotes,
            WorkoutStatus status,
            Instant releaseAt,
            Boolean scoresRevealed,
            Boolean isFinal,
            @Min(1) Integer cutTopN,
            @Min(1) Integer defaultDurationMinutes,
            List<@Valid WorkoutBlockRequest> blocks
    ) {
    }

    public record CloneWorkoutRequest(
            @NotNull Long targetDivisionId,
            @Size(max = 200) String newName,
            @Min(1) Integer newEventNumber
    ) {
    }

    public record WorkoutStatusRequest(
            WorkoutStatus status,
            Boolean scoresRevealed,
            Instant releaseAt
    ) {
    }

    public record ApplyCutRequest(
            @NotNull @Min(1) Integer topN
    ) {
    }

    public record ApplyCutResponse(
            Long divisionId,
            Integer cutAfterEventNumber,
            int advancingCount,
            int eliminatedCount,
            List<Long> advancingParticipantIds,
            List<Long> eliminatedParticipantIds
    ) {
    }

    public record WorkoutMovementResponse(
            Long id,
            Long movementId,
            String movementName,
            int orderIndex,
            Integer reps,
            BigDecimal volume,
            Unit unit,
            String notes
    ) {
    }

    public record WorkoutBlockResponse(
            Long id,
            int orderIndex,
            String name,
            WorkoutBlockType blockType,
            Integer rounds,
            Long timeCapSeconds,
            Long intervalSeconds,
            boolean scored,
            String scoreLabel,
            ScoreType scoreType,
            Integer targetTotalReps,
            boolean tiebreakEnabled,
            String tiebreakLabel,
            BigDecimal pointsMultiplier,
            List<WorkoutMovementResponse> movements
    ) {
    }

    public record WorkoutResponse(
            Long id,
            String name,
            Integer eventNumber,
            Long divisionId,
            String divisionName,
            String description,
            String movementStandards,
            String flowNotes,
            WorkoutStatus status,
            Instant releaseAt,
            boolean scoresRevealed,
            boolean isFinal,
            Integer cutTopN,
            Integer defaultDurationMinutes,
            int estimatedDurationMinutes,
            List<WorkoutBlockResponse> blocks
    ) {
    }
}
