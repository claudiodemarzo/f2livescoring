package org.demarzo.f2livescoring.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PastOrPresent;
import jakarta.validation.constraints.Size;
import org.demarzo.f2livescoring.model.Gender;

import java.time.LocalDate;
import java.util.Map;

public final class AthleteDtos {

    private AthleteDtos() {
    }

    public record AthleteRequest(
            @NotBlank @Size(max = 120) String name,
            @NotBlank @Size(max = 120) String surname,
            @Email @Size(max = 200) String email,
            Gender gender,
            @PastOrPresent LocalDate dateOfBirth,
            @Size(max = 150) String boxClub,
            @Size(max = 80) String country,
            String bio,
            Map<String, String> highlights,
            @Size(max = 120) String instagramHandle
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
