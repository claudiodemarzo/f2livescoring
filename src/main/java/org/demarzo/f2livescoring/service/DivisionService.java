package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.DivisionDtos.DivisionRequest;
import org.demarzo.f2livescoring.dto.DivisionDtos.DivisionResponse;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Division;
import org.demarzo.f2livescoring.model.GenderRule;
import org.demarzo.f2livescoring.model.ParticipantStatus;
import org.demarzo.f2livescoring.repository.DivisionRepository;
import org.demarzo.f2livescoring.repository.ParticipantRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class DivisionService {

    private static final List<ParticipantStatus> COUNTED_STATUSES =
            List.of(ParticipantStatus.PENDING, ParticipantStatus.APPROVED);

    private final DivisionRepository divisionRepository;
    private final ParticipantRepository participantRepository;

    @Transactional(readOnly = true)
    public List<DivisionResponse> findAll(boolean activeOnly) {
        List<Division> divisions = activeOnly
                ? divisionRepository.findAllByActiveTrueOrderByDisplayOrderAscNameAsc()
                : divisionRepository.findAllByOrderByDisplayOrderAscNameAsc();
        return divisions.stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public DivisionResponse findById(Long id) {
        return toResponse(getEntity(id));
    }

    @Transactional
    public DivisionResponse create(DivisionRequest req) {
        String name = req.name().trim();
        if (divisionRepository.findByNameIgnoreCase(name).isPresent()) {
            throw new ConflictException("Division already exists: " + name);
        }
        validateAgeBounds(req.minAge(), req.maxAge());

        Division division = new Division();
        applyRequest(division, req);
        return toResponse(divisionRepository.saveAndFlush(division));
    }

    @Transactional
    public DivisionResponse update(Long id, DivisionRequest req) {
        Division division = getEntity(id);
        String name = req.name().trim();
        divisionRepository.findByNameIgnoreCase(name)
                .filter(existing -> !existing.getId().equals(id))
                .ifPresent(existing -> {
                    throw new ConflictException("Division already exists: " + name);
                });
        validateAgeBounds(req.minAge(), req.maxAge());

        applyRequest(division, req);
        return toResponse(divisionRepository.saveAndFlush(division));
    }

    @Transactional
    public void delete(Long id) {
        Division division = getEntity(id);
        divisionRepository.delete(division);
    }

    public Division getEntity(Long id) {
        return divisionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Division not found: " + id));
    }

    private void validateAgeBounds(Integer minAge, Integer maxAge) {
        if (minAge != null && maxAge != null && minAge > maxAge) {
            throw new BadRequestException("minAge cannot be greater than maxAge");
        }
    }

    private void applyRequest(Division division, DivisionRequest req) {
        division.setName(req.name().trim());
        division.setDescription(req.description());
        division.setTeamSize(req.teamSize() != null ? req.teamSize() : 1);
        division.setGenderRule(req.genderRule() != null ? req.genderRule() : GenderRule.ANY);
        division.setMinAge(req.minAge());
        division.setMaxAge(req.maxAge());
        division.setMaxParticipants(req.maxParticipants());
        division.setScoringSystemOverride(req.scoringSystemOverride());
        division.setDisplayOrder(req.displayOrder() != null ? req.displayOrder() : 0);
        division.setActive(req.active() == null || req.active());
    }

    public DivisionResponse toResponse(Division division) {
        long registered = participantRepository.countByDivisionIdAndStatusIn(division.getId(), COUNTED_STATUSES);
        return new DivisionResponse(
                division.getId(),
                division.getName(),
                division.getDescription(),
                division.getTeamSize(),
                division.getGenderRule(),
                division.getMinAge(),
                division.getMaxAge(),
                division.getMaxParticipants(),
                registered,
                division.getScoringSystemOverride(),
                division.getDisplayOrder(),
                division.isActive()
        );
    }
}
