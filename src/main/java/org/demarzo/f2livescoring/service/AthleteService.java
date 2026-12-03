package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.AthleteDtos.AthleteRequest;
import org.demarzo.f2livescoring.dto.AthleteDtos.AthleteResponse;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Athlete;
import org.demarzo.f2livescoring.model.Participant;
import org.demarzo.f2livescoring.repository.AthleteRepository;
import org.demarzo.f2livescoring.repository.ParticipantRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;

@Service
@RequiredArgsConstructor
public class AthleteService {

    private final AthleteRepository athleteRepository;
    private final ParticipantRepository participantRepository;
    private final JsonHelper jsonHelper;

    @Transactional(readOnly = true)
    public List<AthleteResponse> findAll() {
        return athleteRepository.findAllByOrderBySurnameAscNameAsc().stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<AthleteResponse> search(String query) {
        if (query == null || query.isBlank()) {
            return findAll();
        }
        return athleteRepository.search(query.trim()).stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public AthleteResponse findById(Long id) {
        return toResponse(getEntity(id));
    }

    @Transactional
    public AthleteResponse create(AthleteRequest req) {
        Athlete athlete = new Athlete();
        applyRequest(athlete, req);
        return toResponse(athleteRepository.save(athlete));
    }

    @Transactional
    public Athlete createEntity(AthleteRequest req) {
        Athlete athlete = new Athlete();
        applyRequest(athlete, req);
        return athleteRepository.save(athlete);
    }

    @Transactional
    public AthleteResponse update(Long id, AthleteRequest req) {
        Athlete athlete = getEntity(id);
        validateDateOfBirth(req.dateOfBirth());
        validateEnrolledDivisionEligibility(athlete.getId(), req);
        applyRequest(athlete, req);
        return toResponse(athleteRepository.save(athlete));
    }

    @Transactional
    public void delete(Long id) {
        Athlete athlete = getEntity(id);
        athleteRepository.delete(athlete);
    }

    public Athlete getEntity(Long id) {
        return athleteRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Athlete not found: " + id));
    }

    private void applyRequest(Athlete athlete, AthleteRequest req) {
        validateDateOfBirth(req.dateOfBirth());
        athlete.setName(req.name().trim());
        athlete.setSurname(req.surname().trim());
        athlete.setEmail(req.email() != null && !req.email().isBlank() ? req.email().trim() : null);
        athlete.setGender(req.gender());
        athlete.setDateOfBirth(req.dateOfBirth());
        athlete.setBoxClub(req.boxClub() != null ? req.boxClub().trim() : null);
        athlete.setCountry(req.country() != null ? req.country().trim() : null);
        athlete.setBio(req.bio());
        athlete.setHighlightsJson(req.highlights() != null ? jsonHelper.toJson(req.highlights()) : null);
        athlete.setInstagramHandle(req.instagramHandle());
    }

    private void validateDateOfBirth(LocalDate dateOfBirth) {
        if (dateOfBirth != null && dateOfBirth.isAfter(LocalDate.now())) {
            throw new BadRequestException("dateOfBirth cannot be in the future");
        }
    }

    private void validateEnrolledDivisionEligibility(Long athleteId, AthleteRequest req) {
        List<Participant> enrolled = participantRepository.findAllByMemberAthleteIdWithDivisionAndMembers(athleteId);
        if (enrolled.isEmpty()) {
            return;
        }
        String updatedFullName = (req.name().trim() + " " + req.surname().trim()).trim();
        for (Participant p : enrolled) {
            List<DivisionEligibilityValidator.AthleteProfile> profiles = p.getMembers().stream()
                    .map(m -> {
                        Athlete member = m.getAthlete();
                        if (member.getId().equals(athleteId)) {
                            return new DivisionEligibilityValidator.AthleteProfile(
                                    updatedFullName, req.gender(), req.dateOfBirth()
                            );
                        }
                        return DivisionEligibilityValidator.AthleteProfile.from(member);
                    })
                    .toList();
            DivisionEligibilityValidator.checkEligibility(p.getDivision(), profiles)
                    .ifPresent(reason -> {
                        throw new ConflictException("Athlete update violates enrolled division '"
                                + p.getDivision().getName() + "': " + reason);
                    });
        }
    }

    public AthleteResponse toResponse(Athlete athlete) {
        return toResponse(athlete, AuthContext.current().atLeast(Role.JUDGE));
    }

    public AthleteResponse toResponse(Athlete athlete, boolean includePii) {
        return new AthleteResponse(
                athlete.getId(),
                athlete.getName(),
                athlete.getSurname(),
                athlete.getFullName().trim(),
                includePii ? athlete.getEmail() : null,
                athlete.getGender(),
                includePii ? athlete.getDateOfBirth() : null,
                athlete.getBoxClub(),
                athlete.getCountry(),
                athlete.getBio(),
                jsonHelper.toStringMap(athlete.getHighlightsJson()),
                athlete.getInstagramHandle()
        );
    }
}
