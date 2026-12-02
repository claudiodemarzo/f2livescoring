package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.NotBlank;

import java.time.Instant;

public final class JudgeNoteDtos {

    private JudgeNoteDtos() {
    }

    public record JudgeNoteRequest(
            Long workoutId,
            Long heatId,
            @NotBlank String message,
            Boolean pinned,
            String authorName,
            String judgeCode
    ) {
    }

    public record JudgeNoteResponse(
            Long id,
            Long judgeId,
            String authorName,
            Long workoutId,
            String workoutName,
            Long heatId,
            Integer heatNumber,
            String message,
            boolean pinned,
            Instant createdAt
    ) {
    }
}
