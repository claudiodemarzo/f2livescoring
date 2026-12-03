package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.ParticipantDtos.*;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.repository.DivisionRepository;
import org.demarzo.f2livescoring.repository.HeatLaneRepository;
import org.demarzo.f2livescoring.repository.ParticipantMemberRepository;
import org.demarzo.f2livescoring.repository.ParticipantRepository;
import org.demarzo.f2livescoring.repository.ScoreRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;

@Service
@RequiredArgsConstructor
public class ParticipantService {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final List<ParticipantStatus> CAPACITY_STATUSES = List.of(
            ParticipantStatus.PENDING, ParticipantStatus.APPROVED
    );

    private final ParticipantRepository participantRepository;
    private final ParticipantMemberRepository participantMemberRepository;
    private final DivisionRepository divisionRepository;
    private final AthleteService athleteService;
    private final EventConfigService eventConfigService;
    private final HeatLaneRepository heatLaneRepository;
    private final ScoreRepository scoreRepository;
    private final LeaderboardService leaderboardService;
    private final JsonHelper jsonHelper;

    @Transactional(readOnly = true)
    public List<ParticipantResponse> findAll(Long divisionId, ParticipantStatus status, Boolean checkedIn) {
        List<Participant> list = divisionId != null
                ? participantRepository.findAllByDivisionIdWithMembers(divisionId)
                : participantRepository.findAll();
        boolean includePrivatePin = AuthContext.current().atLeast(Role.JUDGE);
        return list.stream()
                .filter(p -> status == null || p.getStatus() == status)
                .filter(p -> checkedIn == null || p.isCheckedIn() == checkedIn)
                .map(p -> toResponse(p, includePrivatePin))
                .toList();
    }

    @Transactional(readOnly = true)
    public ParticipantResponse findById(Long id) {
        Participant p = getEntityWithMembers(id);
        return toResponse(p, AuthContext.current().atLeast(Role.JUDGE));
    }

    @Transactional(readOnly = true)
    public ParticipantResponse findByCheckInCode(String code) {
        Participant p = participantRepository.findByCheckInCodeIgnoreCase(code.trim())
                .orElseThrow(() -> new ResourceNotFoundException("Participant not found for check-in code: " + code));
        return toResponse(p, AuthContext.current().atLeast(Role.JUDGE));
    }

    @Transactional
    public ParticipantResponse register(RegisterParticipantRequest req) {
        EventConfig config = eventConfigService.getOrCreateEntity();
        boolean isStaff = AuthContext.current().atLeast(Role.ADMIN);

        if (!isStaff) {
            if (!config.isRegistrationOpen()) {
                throw new BadRequestException("Event registration is currently closed");
            }
            LocalDateTime now = LocalDateTime.now();
            if (config.getRegistrationStartDate() != null && now.isBefore(config.getRegistrationStartDate())) {
                throw new BadRequestException("Event registration has not opened yet");
            }
            if (config.getRegistrationEndDate() != null && now.isAfter(config.getRegistrationEndDate())) {
                throw new BadRequestException("Event registration window has closed");
            }
        }

        // Lock division row to serialize capacity checks, bib auto-assignment, and duplicate-athlete checks
        Division division = divisionRepository.findByIdForUpdate(req.divisionId())
                .orElseThrow(() -> new ResourceNotFoundException("Division not found: " + req.divisionId()));
        if (!division.isActive() && !isStaff) {
            throw new BadRequestException("Division is not active: " + division.getName());
        }

        if (!isStaff && config.getWaiverText() != null && !config.getWaiverText().isBlank() && !Boolean.TRUE.equals(req.waiverAccepted())) {
            throw new BadRequestException("Waiver acceptance is required to register");
        }

        validateCustomFields(req.customFields());

        // Resolve athletes / team members
        List<MemberInput> memberInputs = req.members() != null ? req.members() : List.of();
        if (!isStaff && memberInputs.isEmpty()) {
            throw new BadRequestException("Registration for division '" + division.getName()
                    + "' must include " + division.getTeamSize() + " member(s)");
        }
        if (memberInputs.isEmpty() && (req.displayName() == null || req.displayName().isBlank())) {
            throw new BadRequestException("Either members or displayName must be provided");
        }
        if (!memberInputs.isEmpty() && memberInputs.size() != division.getTeamSize()) {
            throw new BadRequestException("Division '" + division.getName() + "' requires exactly " + division.getTeamSize() + " member(s), got " + memberInputs.size());
        }

        List<Athlete> resolvedAthletes = new ArrayList<>();
        List<Boolean> captainFlags = new ArrayList<>();
        Set<Long> seenAthleteIds = new HashSet<>();
        for (int i = 0; i < memberInputs.size(); i++) {
            MemberInput mi = memberInputs.get(i);
            Athlete athlete;
            if (mi.athleteId() != null) {
                athlete = athleteService.getEntity(mi.athleteId());
            } else if (mi.newAthlete() != null) {
                athlete = athleteService.createEntity(mi.newAthlete());
            } else {
                throw new BadRequestException("Each member must specify either athleteId or newAthlete");
            }
            if (!seenAthleteIds.add(athlete.getId())) {
                throw new BadRequestException("Duplicate athlete in the same registration: " + athlete.getId());
            }
            if (participantMemberRepository.existsByAthleteIdAndParticipantDivisionId(athlete.getId(), division.getId())) {
                throw new ConflictException("Athlete " + athlete.getId() + " is already registered in division '" + division.getName() + "'");
            }
            resolvedAthletes.add(athlete);
            captainFlags.add(mi.captain() != null ? mi.captain() : (i == 0));
        }

        if (!resolvedAthletes.isEmpty()) {
            validateDivisionEligibility(division, resolvedAthletes);
        }

        ParticipantStatus initialStatus = ParticipantStatus.APPROVED;
        if (division.getMaxParticipants() != null) {
            long currentCount = participantRepository.countByDivisionIdAndStatusIn(division.getId(), CAPACITY_STATUSES);
            if (currentCount >= division.getMaxParticipants()) {
                initialStatus = ParticipantStatus.WAITLISTED;
            }
        }

        Participant participant = new Participant();
        participant.setDivision(division);

        String displayName = (req.displayName() != null && !req.displayName().isBlank())
                ? req.displayName().trim()
                : (!resolvedAthletes.isEmpty() ? resolvedAthletes.get(0).getFullName().trim() : "Unnamed");
        participant.setDisplayName(displayName);

        Integer bibNumber = req.bibNumber();
        if (bibNumber == null) {
            Integer maxBib = participantRepository.findMaxBibNumberByDivisionId(division.getId());
            bibNumber = (maxBib != null ? maxBib : 0) + 1;
        } else {
            if (bibNumber < 1) {
                throw new BadRequestException("bibNumber must be at least 1");
            }
            if (participantRepository.existsByDivisionIdAndBibNumber(division.getId(), bibNumber)) {
                throw new ConflictException("Bib number " + bibNumber + " is already assigned in division '" + division.getName() + "'");
            }
        }
        participant.setBibNumber(bibNumber);

        String boxClub = req.boxClub();
        if ((boxClub == null || boxClub.isBlank()) && !resolvedAthletes.isEmpty()) {
            boxClub = resolvedAthletes.get(0).getBoxClub();
        }
        participant.setBoxClub(boxClub);

        String country = req.country();
        if ((country == null || country.isBlank()) && !resolvedAthletes.isEmpty()) {
            country = resolvedAthletes.get(0).getCountry();
        }
        participant.setCountry(country);

        participant.setStatus(initialStatus);
        boolean waiver = Boolean.TRUE.equals(req.waiverAccepted());
        participant.setWaiverAccepted(waiver);
        participant.setWaiverAcceptedAt(waiver ? Instant.now() : null);
        participant.setCustomFieldsJson(req.customFields() != null ? jsonHelper.toJson(req.customFields()) : null);
        participant.setCheckInCode(generateUniqueCheckInCode());
        participant.setConfirmationPin(generateConfirmationPin());
        participant.setRegisteredAt(Instant.now());

        for (int i = 0; i < resolvedAthletes.size(); i++) {
            participant.addMember(resolvedAthletes.get(i), captainFlags.get(i), i);
        }

        Participant saved = participantRepository.saveAndFlush(participant);
        // Return confirmationPin on registration so the registering athlete/admin receives it
        return toResponse(saved, true);
    }

    @Transactional
    public ParticipantResponse update(Long id, UpdateParticipantRequest req) {
        if (req.bibNumber() != null && req.bibNumber() < 1) {
            throw new BadRequestException("bibNumber must be at least 1");
        }

        Long currentDivisionId = participantRepository.findDivisionIdById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Participant not found: " + id));
        Long targetDivisionId = req.divisionId() != null ? req.divisionId() : currentDivisionId;

        // Lock Division FIRST, then Participant (strict acyclic lock hierarchy: Division -> Participant -> Score)
        Division targetDivision = divisionRepository.findByIdForUpdate(targetDivisionId)
                .orElseThrow(() -> new ResourceNotFoundException("Division not found: " + targetDivisionId));
        Participant participant = participantRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Participant not found: " + id));

        if (req.divisionId() == null && !participant.getDivision().getId().equals(targetDivisionId)) {
            throw new ConflictException("Participant division changed concurrently; please retry");
        }

        boolean movingDivision = !targetDivision.getId().equals(participant.getDivision().getId());
        ParticipantStatus effectiveStatus = req.status() != null ? req.status() : participant.getStatus();
        boolean occupiesTargetCapacity = CAPACITY_STATUSES.contains(effectiveStatus);
        boolean alreadyOccupiedTargetCapacity = !movingDivision && CAPACITY_STATUSES.contains(participant.getStatus());

        if (movingDivision) {
            if (scoreRepository.existsByParticipantId(participant.getId())) {
                throw new ConflictException("Cannot move participant " + participant.getId()
                        + " to another division because recorded scores already exist");
            }
            if (!heatLaneRepository.findAllByParticipantIdOrderByHeatScheduledStartTimeAsc(participant.getId()).isEmpty()) {
                throw new ConflictException("Cannot move participant " + participant.getId()
                        + " to another division because heat lane assignments already exist");
            }

            List<Athlete> athletes = participant.getMembers().stream()
                    .map(ParticipantMember::getAthlete)
                    .toList();
            if (athletes.isEmpty()) {
                if (targetDivision.getTeamSize() > 1
                        || targetDivision.getGenderRule() != GenderRule.ANY
                        || targetDivision.getMinAge() != null
                        || targetDivision.getMaxAge() != null) {
                    throw new BadRequestException("Participant lacks athlete member records required by division '"
                            + targetDivision.getName() + "'");
                }
            } else {
                if (athletes.size() != targetDivision.getTeamSize()) {
                    throw new BadRequestException("Division '" + targetDivision.getName() + "' requires exactly "
                            + targetDivision.getTeamSize() + " member(s), got " + athletes.size());
                }
                for (Athlete a : athletes) {
                    if (participantMemberRepository.existsByAthleteIdAndParticipantDivisionId(a.getId(), targetDivision.getId())) {
                        throw new ConflictException("Athlete " + a.getId() + " is already registered in division '" + targetDivision.getName() + "'");
                    }
                }
                validateDivisionEligibility(targetDivision, athletes);
            }

            Integer effectiveBib = req.bibNumber() != null ? req.bibNumber() : participant.getBibNumber();
            if (effectiveBib != null && participantRepository.existsByDivisionIdAndBibNumberAndIdNot(
                    targetDivision.getId(), effectiveBib, participant.getId())) {
                throw new ConflictException("Bib number " + effectiveBib + " is already assigned in division '"
                        + targetDivision.getName() + "'");
            }
        }

        if (occupiesTargetCapacity && !alreadyOccupiedTargetCapacity && targetDivision.getMaxParticipants() != null) {
            long currentCount = participantRepository.countByDivisionIdAndStatusIn(targetDivision.getId(), CAPACITY_STATUSES);
            if (currentCount >= targetDivision.getMaxParticipants()) {
                throw new ConflictException("Division '" + targetDivision.getName()
                        + "' has reached maximum capacity of " + targetDivision.getMaxParticipants());
            }
        }

        if (movingDivision) {
            participant.setDivision(targetDivision);
            participant.setCutAfterEventNumber(null);
        }
        if (req.displayName() != null && !req.displayName().isBlank()) {
            participant.setDisplayName(req.displayName().trim());
        }
        if (req.bibNumber() != null) {
            if (!movingDivision && participantRepository.existsByDivisionIdAndBibNumberAndIdNot(
                    targetDivision.getId(), req.bibNumber(), participant.getId())) {
                throw new ConflictException("Bib number " + req.bibNumber() + " is already assigned in division '"
                        + targetDivision.getName() + "'");
            }
            participant.setBibNumber(req.bibNumber());
        }
        if (req.boxClub() != null) {
            participant.setBoxClub(req.boxClub());
        }
        if (req.country() != null) {
            participant.setCountry(req.country());
        }
        if (req.status() != null) {
            participant.setStatus(req.status());
        }
        if (req.waiverAccepted() != null) {
            participant.setWaiverAccepted(req.waiverAccepted());
            if (req.waiverAccepted() && participant.getWaiverAcceptedAt() == null) {
                participant.setWaiverAcceptedAt(Instant.now());
            }
        }
        if (req.customFields() != null) {
            validateCustomFields(req.customFields());
            participant.setCustomFieldsJson(jsonHelper.toJson(req.customFields()));
        }
        if (req.cutAfterEventNumber() != null) {
            participant.setCutAfterEventNumber(req.cutAfterEventNumber() <= 0 ? null : req.cutAfterEventNumber());
        }

        return toResponse(participantRepository.saveAndFlush(participant), true);
    }

    @Transactional
    public ParticipantResponse checkIn(CheckInRequest req) {
        boolean hasCode = req.checkInCode() != null && !req.checkInCode().isBlank();
        boolean hasId = req.participantId() != null;
        if (!hasCode && !hasId) {
            throw new BadRequestException("Either checkInCode or participantId must be provided");
        }
        Participant participant;
        if (hasCode) {
            participant = participantRepository.findByCheckInCodeIgnoreCase(req.checkInCode().trim())
                    .orElseThrow(() -> new ResourceNotFoundException("Participant not found for check-in code: " + req.checkInCode()));
            if (hasId && !participant.getId().equals(req.participantId())) {
                throw new BadRequestException("checkInCode does not match participantId " + req.participantId());
            }
        } else {
            participant = getEntityWithMembers(req.participantId());
        }

        if (participant.getStatus() != ParticipantStatus.APPROVED) {
            throw new ConflictException("Cannot check in participant with status " + participant.getStatus());
        }
        participant.setCheckedIn(true);
        if (participant.getCheckedInAt() == null) {
            participant.setCheckedInAt(Instant.now());
        }
        return toResponse(participantRepository.save(participant), true);
    }

    @Transactional
    public ParticipantResponse undoCheckIn(Long id) {
        Participant participant = getEntityWithMembers(id);
        participant.setCheckedIn(false);
        participant.setCheckedInAt(null);
        return toResponse(participantRepository.save(participant), true);
    }

    @Transactional(readOnly = true)
    public ParticipantScheduleResponse getPersonalSchedule(Long participantId) {
        Participant participant = getEntityWithMembers(participantId);
        boolean staff = AuthContext.current().atLeast(Role.JUDGE);
        Instant now = Instant.now();

        List<HeatLane> lanes = heatLaneRepository.findAllByParticipantIdOrderByHeatScheduledStartTimeAsc(participantId);
        List<ScheduledHeatItem> items = lanes.stream()
                .filter(lane -> {
                    if (staff) {
                        return true;
                    }
                    Workout workout = lane.getHeat().getWorkout();
                    return workout.getStatus() == WorkoutStatus.PUBLISHED
                            && (workout.getReleaseAt() == null || !workout.getReleaseAt().isAfter(now));
                })
                .map(lane -> {
                    Heat heat = lane.getHeat();
                    Workout workout = heat.getWorkout();
                    Arena arena = heat.getArena();
                    return new ScheduledHeatItem(
                            heat.getId(),
                            heat.getHeatNumber(),
                            heat.getName(),
                            workout.getId(),
                            workout.getEventNumber(),
                            workout.getName(),
                            arena.getId(),
                            arena.getName(),
                            lane.getLaneNumber(),
                            lane.getJudge() != null ? lane.getJudge().getFullName() : null,
                            heat.getScheduledStartTime(),
                            heat.getDurationMinutes(),
                            heat.getStatus()
                    );
                })
                .toList();

        Integer rank = leaderboardService.findParticipantRank(participant.getDivision().getId(), participantId, staff);

        return new ParticipantScheduleResponse(
                participant.getId(),
                participant.getDisplayName(),
                participant.getDivision().getId(),
                participant.getDivision().getName(),
                participant.getBibNumber(),
                participant.isCheckedIn(),
                staff ? participant.getCheckInCode() : null,
                rank,
                items
        );
    }

    @Transactional
    public void delete(Long id) {
        Participant participant = getEntity(id);
        participantRepository.delete(participant);
    }

    public Participant getEntity(Long id) {
        return participantRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Participant not found: " + id));
    }

    public Participant getEntityWithMembers(Long id) {
        return participantRepository.findByIdWithMembers(id)
                .orElseThrow(() -> new ResourceNotFoundException("Participant not found: " + id));
    }

    private void validateCustomFields(Map<String, Object> submitted) {
        List<CustomRegistrationField> activeFields = eventConfigService.getActiveCustomFieldEntities();
        Map<String, Object> values = submitted != null ? submitted : Collections.emptyMap();
        for (CustomRegistrationField field : activeFields) {
            Object val = values.get(field.getFieldKey());
            boolean empty = val == null || val.toString().isBlank();
            if (field.isRequired() && empty) {
                throw new BadRequestException("Missing required registration field: " + field.getLabel() + " (" + field.getFieldKey() + ")");
            }
            if (empty) {
                continue;
            }
            switch (field.getFieldType()) {
                case SELECT -> {
                    List<String> options = jsonHelper.toStringList(field.getOptionsJson());
                    if (!options.isEmpty() && !options.contains(val.toString())) {
                        throw new BadRequestException("Invalid value for field '" + field.getFieldKey() + "'. Allowed: " + options);
                    }
                }
                case NUMBER -> {
                    if (val instanceof Number n) {
                        double d = n.doubleValue();
                        if (Double.isNaN(d) || Double.isInfinite(d)) {
                            throw new BadRequestException("Field '" + field.getFieldKey() + "' must be a finite number");
                        }
                    } else if (val instanceof String s) {
                        try {
                            new BigDecimal(s.trim());
                        } catch (NumberFormatException ex) {
                            throw new BadRequestException("Field '" + field.getFieldKey() + "' must be a valid number");
                        }
                    } else {
                        throw new BadRequestException("Field '" + field.getFieldKey() + "' must be a valid number");
                    }
                }
                case DATE -> {
                    if (val instanceof String s) {
                        try {
                            LocalDate.parse(s.trim());
                        } catch (DateTimeParseException ex) {
                            throw new BadRequestException("Field '" + field.getFieldKey() + "' must be a valid ISO date (YYYY-MM-DD)");
                        }
                    } else {
                        throw new BadRequestException("Field '" + field.getFieldKey() + "' must be a valid ISO date (YYYY-MM-DD)");
                    }
                }
                case BOOLEAN -> {
                    if (!(val instanceof Boolean)) {
                        if (val instanceof String s) {
                            String trimmed = s.trim();
                            if (!trimmed.equalsIgnoreCase("true") && !trimmed.equalsIgnoreCase("false")) {
                                throw new BadRequestException("Field '" + field.getFieldKey() + "' must be a boolean (true/false)");
                            }
                        } else {
                            throw new BadRequestException("Field '" + field.getFieldKey() + "' must be a boolean (true/false)");
                        }
                    }
                }
                case TEXT -> {
                    // Any non-empty text value is accepted
                }
            }
        }
    }

    private void validateDivisionEligibility(Division division, List<Athlete> athletes) {
        List<DivisionEligibilityValidator.AthleteProfile> profiles = athletes.stream()
                .map(DivisionEligibilityValidator.AthleteProfile::from)
                .toList();
        DivisionEligibilityValidator.checkEligibility(division, profiles)
                .ifPresent(reason -> {
                    throw new BadRequestException(reason);
                });
    }

    private String generateUniqueCheckInCode() {
        String code;
        do {
            code = "F2-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT);
        } while (participantRepository.findByCheckInCodeIgnoreCase(code).isPresent());
        return code;
    }

    private String generateConfirmationPin() {
        return String.format("%04d", RANDOM.nextInt(10000));
    }

    public ParticipantResponse toResponse(Participant p, boolean includePrivateFields) {
        List<ParticipantMemberResponse> memberResponses = p.getMembers().stream()
                .map(m -> new ParticipantMemberResponse(
                        m.getAthlete().getId(),
                        m.getAthlete().getFullName().trim(),
                        m.getAthlete().getBoxClub(),
                        m.getAthlete().getCountry(),
                        m.isCaptain(),
                        m.getMemberOrder()
                ))
                .toList();

        return new ParticipantResponse(
                p.getId(),
                p.getDivision().getId(),
                p.getDivision().getName(),
                p.getDisplayName(),
                p.getBibNumber(),
                p.getBoxClub(),
                p.getCountry(),
                p.getStatus(),
                p.isWaiverAccepted(),
                p.getWaiverAcceptedAt(),
                includePrivateFields ? jsonHelper.toObjectMap(p.getCustomFieldsJson()) : null,
                includePrivateFields ? p.getCheckInCode() : null,
                p.isCheckedIn(),
                p.getCheckedInAt(),
                includePrivateFields ? p.getConfirmationPin() : null,
                p.getCutAfterEventNumber(),
                p.getRegisteredAt(),
                memberResponses
        );
    }
}
