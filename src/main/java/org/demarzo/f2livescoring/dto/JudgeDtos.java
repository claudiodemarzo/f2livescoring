package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class JudgeDtos {

    private JudgeDtos() {
    }

    public record JudgeRequest(
            @NotBlank @Size(max = 120) String name,
            @NotBlank @Size(max = 120) String surname,
            @Size(max = 64) String code,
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
