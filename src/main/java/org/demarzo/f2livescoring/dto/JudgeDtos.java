package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.NotBlank;

public final class JudgeDtos {

    private JudgeDtos() {
    }

    public record JudgeRequest(
            @NotBlank String name,
            @NotBlank String surname,
            String code,
            Boolean headJudge,
            Boolean active,
            String notes
    ) {
    }

    public record JudgeResponse(
            Long id,
            String name,
            String surname,
            String fullName,
            String code,
            boolean headJudge,
            boolean active,
            String notes
    ) {
    }
}
