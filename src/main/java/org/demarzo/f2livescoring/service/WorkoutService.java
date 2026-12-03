package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.DivisionLeaderboardResponse;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.LeaderboardRow;
import org.demarzo.f2livescoring.dto.WorkoutDtos.*;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.repository.DivisionRepository;
import org.demarzo.f2livescoring.repository.HeatRepository;
import org.demarzo.f2livescoring.repository.MovementRepository;
import org.demarzo.f2livescoring.repository.ParticipantRepository;
import org.demarzo.f2livescoring.repository.ScoreRepository;
import org.demarzo.f2livescoring.repository.WorkoutRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class WorkoutService {

    private final WorkoutRepository workoutRepository;
    private final DivisionRepository divisionRepository;
    private final MovementRepository movementRepository;
    private final ParticipantRepository participantRepository;
    private final ScoreRepository scoreRepository;
    private final HeatRepository heatRepository;
    private final LeaderboardService leaderboardService;

    @Transactional(readOnly = true)
    public List<WorkoutResponse> findAll(Long divisionId, boolean includeDrafts) {
        boolean allowDrafts = includeDrafts && AuthContext.current().atLeast(Role.JUDGE);
        List<Workout> workouts = divisionId != null
                ? workoutRepository.findAllByDivisionIdOrderByEventNumberAsc(divisionId)
                : workoutRepository.findAllByOrderByDivisionIdAscEventNumberAsc();
        Instant now = Instant.now();
        return workouts.stream()
                .filter(w -> allowDrafts || (w.getStatus() == WorkoutStatus.PUBLISHED
                        && (w.getReleaseAt() == null || !w.getReleaseAt().isAfter(now))))
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public WorkoutResponse findById(Long id) {
        Workout workout = getEntity(id);
        boolean isStaff = AuthContext.current().atLeast(Role.JUDGE);
        if (!isStaff && (workout.getStatus() != WorkoutStatus.PUBLISHED
                || (workout.getReleaseAt() != null && workout.getReleaseAt().isAfter(Instant.now())))) {
            throw new ResourceNotFoundException("Workout not found: " + id);
        }
        return toResponse(workout);
    }

    @Transactional
    public WorkoutResponse create(WorkoutRequest req) {
        Division division = divisionRepository.findById(req.divisionId())
                .orElseThrow(() -> new ResourceNotFoundException("Division not found: " + req.divisionId()));
        if (workoutRepository.existsByDivisionIdAndEventNumber(division.getId(), req.eventNumber())) {
            throw new ConflictException("Workout with eventNumber " + req.eventNumber()
                    + " already exists in division " + division.getId());
        }
        Workout workout = new Workout();
        workout.setDivision(division);
        applyWorkoutFields(workout, req);
        replaceBlocks(workout, req.blocks());
        return toResponse(workoutRepository.save(workout));
    }

    @Transactional
    public WorkoutResponse update(Long id, WorkoutRequest req) {
        Workout workout = getEntity(id);
        Division division = divisionRepository.findById(req.divisionId())
                .orElseThrow(() -> new ResourceNotFoundException("Division not found: " + req.divisionId()));
        if (!workout.getDivision().getId().equals(division.getId())) {
            if (scoreRepository.existsByWorkoutId(workout.getId())) {
                throw new ConflictException("Cannot change division of a workout that already has recorded scores");
            }
            if (!heatRepository.findAllByWorkoutIdOrderByHeatNumberAsc(workout.getId()).isEmpty()) {
                throw new ConflictException("Cannot change division of a workout that already has scheduled heats");
            }
        }
        if (workoutRepository.existsByDivisionIdAndEventNumberAndIdNot(division.getId(), req.eventNumber(), workout.getId())) {
            throw new ConflictException("Workout with eventNumber " + req.eventNumber()
                    + " already exists in division " + division.getId());
        }
        workout.setDivision(division);
        applyWorkoutFields(workout, req);
        if (req.blocks() != null) {
            replaceBlocks(workout, req.blocks());
        }
        return toResponse(workoutRepository.save(workout));
    }

    @Transactional
    public WorkoutResponse updateStatus(Long id, WorkoutStatusRequest req) {
        Workout workout = getEntity(id);
        if (req.status() != null) {
            workout.setStatus(req.status());
        }
        if (req.scoresRevealed() != null) {
            workout.setScoresRevealed(req.scoresRevealed());
        }
        if (req.releaseAt() != null) {
            workout.setReleaseAt(req.releaseAt());
        }
        return toResponse(workoutRepository.save(workout));
    }

    @Transactional
    public WorkoutResponse cloneToDivision(Long sourceWorkoutId, CloneWorkoutRequest req) {
        Workout source = getEntity(sourceWorkoutId);
        Division targetDivision = divisionRepository.findById(req.targetDivisionId())
                .orElseThrow(() -> new ResourceNotFoundException("Target division not found: " + req.targetDivisionId()));

        int targetEventNumber = req.newEventNumber() != null ? req.newEventNumber() : source.getEventNumber();
        if (workoutRepository.existsByDivisionIdAndEventNumber(targetDivision.getId(), targetEventNumber)) {
            throw new ConflictException("Workout with eventNumber " + targetEventNumber
                    + " already exists in division " + targetDivision.getId());
        }

        Workout copy = new Workout();
        copy.setDivision(targetDivision);
        copy.setName(req.newName() != null && !req.newName().isBlank() ? req.newName().trim() : source.getName());
        copy.setEventNumber(targetEventNumber);
        copy.setDescription(source.getDescription());
        copy.setMovementStandards(source.getMovementStandards());
        copy.setFlowNotes(source.getFlowNotes());
        copy.setStatus(WorkoutStatus.DRAFT);
        copy.setReleaseAt(source.getReleaseAt());
        copy.setScoresRevealed(source.isScoresRevealed());
        copy.setFinal(source.isFinal());
        copy.setCutTopN(source.getCutTopN());
        copy.setDefaultDurationMinutes(source.getDefaultDurationMinutes());

        for (WorkoutBlock srcBlock : source.getBlocks()) {
            WorkoutBlock blockCopy = new WorkoutBlock();
            blockCopy.setOrderIndex(srcBlock.getOrderIndex());
            blockCopy.setName(srcBlock.getName());
            blockCopy.setWorkoutBlockType(srcBlock.getWorkoutBlockType());
            blockCopy.setRounds(srcBlock.getRounds());
            blockCopy.setTimeCapSeconds(srcBlock.getTimeCapSeconds());
            blockCopy.setIntervalSeconds(srcBlock.getIntervalSeconds());
            blockCopy.setScored(srcBlock.isScored());
            blockCopy.setScoreLabel(srcBlock.getScoreLabel());
            blockCopy.setScoreType(srcBlock.getScoreType());
            blockCopy.setTargetTotalReps(srcBlock.getTargetTotalReps());
            blockCopy.setTiebreakEnabled(srcBlock.isTiebreakEnabled());
            blockCopy.setTiebreakLabel(srcBlock.getTiebreakLabel());
            blockCopy.setPointsMultiplier(srcBlock.getPointsMultiplier());

            for (WorkoutBlockMovement srcMov : srcBlock.getMovements()) {
                WorkoutBlockMovement movCopy = new WorkoutBlockMovement();
                movCopy.setMovement(srcMov.getMovement());
                movCopy.setOrderIndex(srcMov.getOrderIndex());
                movCopy.setReps(srcMov.getReps());
                movCopy.setVolume(srcMov.getVolume());
                movCopy.setUnit(srcMov.getUnit());
                movCopy.setNotes(srcMov.getNotes());
                blockCopy.addMovement(movCopy);
            }
            copy.addBlock(blockCopy);
        }

        return toResponse(workoutRepository.save(copy));
    }

    /**
     * Applies a competition cut after this workout's eventNumber:
     * Top N active participants advance; everyone ranked below Top N is marked cutAfterEventNumber = workout.eventNumber.
     */
    @Transactional
    public ApplyCutResponse applyCut(Long workoutId, ApplyCutRequest req) {
        Workout workout = getEntity(workoutId);
        Long divisionId = workout.getDivision().getId();
        int eventNumber = workout.getEventNumber();
        int topN = req.topN();

        // Reset participants previously cut at this exact eventNumber so re-applying re-evaluates them cleanly
        List<Participant> divisionParticipants = participantRepository.findAllByDivisionIdOrderByBibNumberAscDisplayNameAsc(divisionId);
        boolean anyReset = false;
        for (Participant p : divisionParticipants) {
            if (Objects.equals(p.getCutAfterEventNumber(), eventNumber)) {
                p.setCutAfterEventNumber(null);
                anyReset = true;
            }
        }
        if (anyReset) {
            participantRepository.saveAllAndFlush(divisionParticipants);
        }

        DivisionLeaderboardResponse lb = leaderboardService.getDivisionLeaderboard(divisionId, true, eventNumber);
        List<LeaderboardRow> eligibleRows = lb.standings().stream()
                .filter(row -> row.status() == ParticipantStatus.APPROVED && !row.cut())
                .toList();

        List<Long> advancingIds = new ArrayList<>();
        List<Long> eliminatedIds = new ArrayList<>();

        // Preserve ties at the cut line: advance all eligible participants with overallRank <= topN
        for (LeaderboardRow row : eligibleRows) {
            if (row.overallRank() <= topN) {
                advancingIds.add(row.participantId());
            } else {
                eliminatedIds.add(row.participantId());
            }
        }

        Set<Long> eliminatedSet = eliminatedIds.stream().collect(Collectors.toSet());
        for (Participant p : divisionParticipants) {
            if (eliminatedSet.contains(p.getId())) {
                p.setCutAfterEventNumber(eventNumber);
            }
        }
        participantRepository.saveAll(divisionParticipants);

        return new ApplyCutResponse(
                divisionId,
                eventNumber,
                advancingIds.size(),
                eliminatedIds.size(),
                advancingIds,
                eliminatedIds
        );
    }

    @Transactional
    public void delete(Long id) {
        Workout workout = getEntity(id);
        workoutRepository.delete(workout);
    }

    public Workout getEntity(Long id) {
        return workoutRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Workout not found: " + id));
    }

    private void applyWorkoutFields(Workout workout, WorkoutRequest req) {
        workout.setName(req.name().trim());
        workout.setEventNumber(req.eventNumber());
        workout.setDescription(req.description());
        workout.setMovementStandards(req.movementStandards());
        workout.setFlowNotes(req.flowNotes());
        workout.setStatus(req.status() != null ? req.status() : WorkoutStatus.DRAFT);
        workout.setReleaseAt(req.releaseAt());
        workout.setScoresRevealed(req.scoresRevealed() == null || req.scoresRevealed());
        workout.setFinal(Boolean.TRUE.equals(req.isFinal()));
        workout.setCutTopN(req.cutTopN());
        workout.setDefaultDurationMinutes(req.defaultDurationMinutes());
    }

    private void replaceBlocks(Workout workout, List<WorkoutBlockRequest> blockRequests) {
        List<WorkoutBlock> existingBlocks = workout.getBlocks();
        List<WorkoutBlockRequest> incoming = blockRequests != null ? blockRequests : List.of();

        // Remove trailing blocks only if not referenced by scores
        for (int i = existingBlocks.size() - 1; i >= incoming.size(); i--) {
            WorkoutBlock toRemove = existingBlocks.get(i);
            if (toRemove.getId() != null && scoreRepository.existsByWorkoutBlockId(toRemove.getId())) {
                throw new ConflictException("Cannot remove workout block " + toRemove.getId() + " because scores exist for it");
            }
            existingBlocks.remove(i);
        }

        int scoredCounter = 0;
        for (int i = 0; i < incoming.size(); i++) {
            WorkoutBlockRequest br = incoming.get(i);
            boolean reused = i < existingBlocks.size();
            WorkoutBlock block = reused ? existingBlocks.get(i) : new WorkoutBlock();

            block.setOrderIndex(br.orderIndex() != null ? br.orderIndex() : i);
            block.setName(br.name());
            block.setWorkoutBlockType(br.blockType());
            block.setRounds(br.rounds());
            block.setTimeCapSeconds(br.timeCapSeconds());
            block.setIntervalSeconds(br.intervalSeconds());

            boolean isScored = br.scored() != null ? br.scored() : (br.blockType() != WorkoutBlockType.REST);
            if (reused && !isScored && block.getId() != null && scoreRepository.existsByWorkoutBlockId(block.getId())) {
                throw new ConflictException("Cannot mark workout block " + block.getId() + " as unscored because scores exist for it");
            }
            block.setScored(isScored);
            if (isScored) {
                scoredCounter++;
                String defaultLabel = incoming.size() == 1
                        ? String.valueOf(workout.getEventNumber())
                        : workout.getEventNumber() + String.valueOf((char) ('A' + scoredCounter - 1));
                block.setScoreLabel(br.scoreLabel() != null && !br.scoreLabel().isBlank() ? br.scoreLabel().trim() : defaultLabel);
                block.setScoreType(br.scoreType() != null ? br.scoreType() : inferDefaultScoreType(br.blockType()));
            } else {
                block.setScoreLabel(br.scoreLabel());
                block.setScoreType(null);
            }

            block.setTargetTotalReps(br.targetTotalReps());
            block.setTiebreakEnabled(Boolean.TRUE.equals(br.tiebreakEnabled()));
            block.setTiebreakLabel(br.tiebreakLabel());
            block.setPointsMultiplier(br.pointsMultiplier() != null ? br.pointsMultiplier() : BigDecimal.ONE);

            block.getMovements().clear();
            if (br.movements() != null) {
                for (int j = 0; j < br.movements().size(); j++) {
                    WorkoutMovementRequest mr = br.movements().get(j);
                    Movement movement = resolveMovement(mr);
                    WorkoutBlockMovement wbm = new WorkoutBlockMovement();
                    wbm.setMovement(movement);
                    wbm.setOrderIndex(mr.orderIndex() != null ? mr.orderIndex() : j);
                    wbm.setReps(mr.reps());
                    wbm.setVolume(mr.volume());
                    wbm.setUnit(mr.unit() != null ? mr.unit() : Unit.NONE);
                    wbm.setNotes(mr.notes());
                    block.addMovement(wbm);
                }
            }
            if (!reused) {
                workout.addBlock(block);
            }
        }
    }

    private Movement resolveMovement(WorkoutMovementRequest mr) {
        if (mr.movementId() != null) {
            return movementRepository.findById(mr.movementId())
                    .orElseThrow(() -> new ResourceNotFoundException("Movement not found: " + mr.movementId()));
        }
        if (mr.movementName() != null && !mr.movementName().isBlank()) {
            String name = mr.movementName().trim();
            return movementRepository.findByNameIgnoreCase(name)
                    .orElseGet(() -> movementRepository.save(new Movement(name)));
        }
        throw new BadRequestException("Workout movement must specify movementId or movementName");
    }

    private ScoreType inferDefaultScoreType(WorkoutBlockType blockType) {
        return switch (blockType) {
            case FOR_TIME -> ScoreType.TIME;
            case FOR_WEIGHT -> ScoreType.WEIGHT;
            case AMRAP, EMOM, LADDER, INTERVAL -> ScoreType.REPS;
            case REST -> null;
        };
    }

    public WorkoutResponse toResponse(Workout w) {
        List<WorkoutBlockResponse> blocks = w.getBlocks().stream()
                .map(b -> new WorkoutBlockResponse(
                        b.getId(),
                        b.getOrderIndex(),
                        b.getName(),
                        b.getWorkoutBlockType(),
                        b.getRounds(),
                        b.getTimeCapSeconds(),
                        b.getIntervalSeconds(),
                        b.isScored(),
                        b.getScoreLabel(),
                        b.getScoreType(),
                        b.getTargetTotalReps(),
                        b.isTiebreakEnabled(),
                        b.getTiebreakLabel(),
                        b.getPointsMultiplier(),
                        b.getMovements().stream()
                                .map(m -> new WorkoutMovementResponse(
                                        m.getId(),
                                        m.getMovement().getId(),
                                        m.getMovement().getName(),
                                        m.getOrderIndex(),
                                        m.getReps(),
                                        m.getVolume(),
                                        m.getUnit(),
                                        m.getNotes()
                                ))
                                .toList()
                ))
                .toList();

        return new WorkoutResponse(
                w.getId(),
                w.getName(),
                w.getEventNumber(),
                w.getDivision().getId(),
                w.getDivision().getName(),
                w.getDescription(),
                w.getMovementStandards(),
                w.getFlowNotes(),
                w.getStatus(),
                w.getReleaseAt(),
                w.isScoresRevealed(),
                w.isFinal(),
                w.getCutTopN(),
                w.getDefaultDurationMinutes(),
                w.estimateDurationMinutes(),
                blocks
        );
    }
}