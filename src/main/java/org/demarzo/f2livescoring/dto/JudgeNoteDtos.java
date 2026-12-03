package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;

public final class JudgeNoteDtos {

    private JudgeNoteDtos() {
    }

    public record JudgeNoteRequest(
            Long workoutId,
            Long heatId,
            @NotBlank String message,
            Boolean pinned,
            @Size(max = 150) String authorName,
            @Size(max = 64) String judgeCode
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
