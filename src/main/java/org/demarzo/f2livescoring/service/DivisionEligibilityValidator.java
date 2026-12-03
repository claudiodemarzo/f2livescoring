package org.demarzo.f2livescoring.service;

import org.demarzo.f2livescoring.model.Athlete;
import org.demarzo.f2livescoring.model.Division;
import org.demarzo.f2livescoring.model.Gender;
import org.demarzo.f2livescoring.model.GenderRule;

import java.time.LocalDate;
import java.time.Period;
import java.util.List;
import java.util.Optional;

public final class DivisionEligibilityValidator {

    private DivisionEligibilityValidator() {
    }

    public record AthleteProfile(String fullName, Gender gender, LocalDate dateOfBirth) {
        public static AthleteProfile from(Athlete athlete) {
            return new AthleteProfile(athlete.getFullName().trim(), athlete.getGender(), athlete.getDateOfBirth());
        }
    }

    public static Optional<String> checkEligibility(Division division, List<AthleteProfile> athletes) {
        return checkEligibility(
                division.getName(),
                division.getGenderRule(),
                division.getMinAge(),
                division.getMaxAge(),
                athletes
        );
    }

    public static Optional<String> checkEligibility(
            String divisionName,
            GenderRule rule,
            Integer minAge,
            Integer maxAge,
            List<AthleteProfile> athletes
    ) {
        if (rule == GenderRule.MALE) {
            boolean invalid = athletes.stream().anyMatch(a -> a.gender() != Gender.MALE);
            if (invalid) {
                return Optional.of("Division '" + divisionName + "' is restricted to MALE athletes");
            }
        } else if (rule == GenderRule.FEMALE) {
            boolean invalid = athletes.stream().anyMatch(a -> a.gender() != Gender.FEMALE);
            if (invalid) {
                return Optional.of("Division '" + divisionName + "' is restricted to FEMALE athletes");
            }
        } else if (rule == GenderRule.MIXED) {
            boolean anyNull = athletes.stream().anyMatch(a -> a.gender() == null);
            boolean hasMale = athletes.stream().anyMatch(a -> a.gender() == Gender.MALE);
            boolean hasFemale = athletes.stream().anyMatch(a -> a.gender() == Gender.FEMALE);
            if (athletes.size() < 2 || anyNull || !(hasMale && hasFemale)) {
                return Optional.of("Division '" + divisionName + "' requires MIXED gender team composition");
            }
        }

        if (minAge != null || maxAge != null) {
            LocalDate today = LocalDate.now();
            for (AthleteProfile a : athletes) {
                if (a.dateOfBirth() == null) {
                    return Optional.of("Athlete " + a.fullName()
                            + " must provide dateOfBirth for age-restricted division '" + divisionName + "'");
                }
                int age = Period.between(a.dateOfBirth(), today).getYears();
                if (minAge != null && age < minAge) {
                    return Optional.of("Athlete " + a.fullName() + " does not meet minimum age " + minAge);
                }
                if (maxAge != null && age > maxAge) {
                    return Optional.of("Athlete " + a.fullName() + " exceeds maximum age " + maxAge);
                }
            }
        }

        return Optional.empty();
    }
}
