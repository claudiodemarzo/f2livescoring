package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import org.demarzo.f2livescoring.model.Gender;

import java.time.LocalDate;
import java.util.Map;

public final class AthleteDtos {

    private AthleteDtos() {
    }

    public record AthleteRequest(
            @NotBlank String name,
            @NotBlank String surname,
            @Email String email,
            Gender gender,
            LocalDate dateOfBirth,
            String boxClub,
            String country,
            String bio,
            Map<String, String> highlights,
            String instagramHandle
    ) {
    }

    public record AthleteResponse(
            Long id,
            String name,
            String surname,
            String fullName,
            String email,
            Gender gender,
            LocalDate dateOfBirth,
            String boxClub,
            String country,
            String bio,
            Map<String, String> highlights,
            String instagramHandle
    ) {
    }
}
