package org.demarzo.f2livescoring.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.demarzo.f2livescoring.dto.HeatDtos.*;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.DivisionLeaderboardResponse;
import org.demarzo.f2livescoring.dto.LeaderboardDtos.LeaderboardRow;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.*;
import org.demarzo.f2livescoring.repository.*;
import org.demarzo.f2livescoring.security.AuthContext;
import org.demarzo.f2livescoring.security.Role;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

@Slf4j
@Service
@RequiredArgsConstructor
public class HeatService {

    private static final int LOCK_STRIPES = 256;
    private static final int MAX_SHIFT_MINUTES = 525_600; // +/- 1 year

    private final HeatRepository heatRepository;
    private final HeatLaneRepository heatLaneRepository;
    private final WorkoutRepository workoutRepository;
    private final ArenaRepository arenaRepository;
    private final ParticipantRepository participantRepository;
    private final JudgeRepository judgeRepository;
    private final LeaderboardService leaderboardService;
    private final SimpMessagingTemplate messagingTemplate;
    private final TransactionTemplate transactionTemplate;
    private final EntityManager entityManager;

    // Lock hierarchy (strict DAG, never acquire a lower-level lock while holding a higher-level lock):
    // Level 0: heatGenerationLock (cross-arena judge & workout heat generation serialization)
    // Level 1: workoutLocks[stripe(workoutId)]
    // Level 2: heatLocks[stripe(heatId)] (RW lock: writeLock for heat mutations/timer/lane-assign/swap sorted ascending; readLock for live judging)
    // Level 3: LiveJudgingService.laneLocks[stripe(heatId, laneNumber)]
    private final ReentrantLock heatGenerationLock = new ReentrantLock();
    private final ReentrantLock[] workoutLocks = createLockStripes();
    private final ReentrantReadWriteLock[] heatLocks = createReadWriteLockStripes();

    private static ReentrantLock[] createLockStripes() {
        ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new ReentrantLock();
        }
        return locks;
    }

    private static ReentrantReadWriteLock[] createReadWriteLockStripes() {
        ReentrantReadWriteLock[] locks = new ReentrantReadWriteLock[LOCK_STRIPES];
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new ReentrantReadWriteLock();
        }
        return locks;
    }

    private ReentrantLock lockForWorkout(Long workoutId) {
        return workoutLocks[stripeIndex(workoutId)];
    }

    private Lock writeLockForHeat(Long heatId) {
        return heatLocks[stripeIndex(heatId)].writeLock();
    }

    Lock readLockForHeat(Long heatId) {
        return heatLocks[stripeIndex(heatId)].readLock();
    }

    private int stripeIndex(Long id) {
        return Math.floorMod(id != null ? id : 0L, LOCK_STRIPES);
    }

    public static boolean isWorkoutReleasedToPublic(Workout workout, Instant now) {
        return workout != null
                && workout.getStatus() == WorkoutStatus.PUBLISHED
                && (workout.getReleaseAt() == null || !workout.getReleaseAt().isAfter(now));
    }

    @Transactional(readOnly = true)
    public List<HeatResponse> findAll(Long workoutId, Long arenaId, Long divisionId) {
        boolean isStaff = AuthContext.current().atLeast(Role.JUDGE);
        Instant now = Instant.now();
        List<Heat> heats;
        if (workoutId != null) {
            heats = heatRepository.findAllByWorkoutIdOrderByHeatNumberAsc(workoutId);
        } else if (arenaId != null) {
            heats = heatRepository.findAllByArenaIdOrderByScheduledStartTimeAscHeatNumberAsc(arenaId);
        } else if (divisionId != null) {
            heats = heatRepository.findAllByWorkoutDivisionIdOrderByScheduledStartTimeAscHeatNumberAsc(divisionId);
        } else {
            heats = heatRepository.findAllByOrderByScheduledStartTimeAscHeatNumberAsc();
        }
        return heats.stream()
                .filter(h -> isStaff || isWorkoutReleasedToPublic(h.getWorkout(), now))
                .filter(h -> workoutId == null || h.getWorkout().getId().equals(workoutId))
                .filter(h -> arenaId == null || h.getArena().getId().equals(arenaId))
                .filter(h -> divisionId == null || h.getWorkout().getDivision().getId().equals(divisionId))
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public HeatResponse findById(Long id) {
        Heat heat = getDetailedEntity(id);
        if (!AuthContext.current().atLeast(Role.JUDGE)
                && !isWorkoutReleasedToPublic(heat.getWorkout(), Instant.now())) {
            throw new ResourceNotFoundException("Heat not found: " + id);
        }
        return toResponse(heat);
    }

    @Transactional
    public HeatResponse create(HeatRequest req) {
        Workout workout = workoutRepository.findById(req.workoutId())
                .orElseThrow(() -> new ResourceNotFoundException("Workout not found: " + req.workoutId()));
        Arena arena = arenaRepository.findById(req.arenaId())
                .orElseThrow(() -> new ResourceNotFoundException("Arena not found: " + req.arenaId()));
        if (!arena.isActive()) {
            throw new BadRequestException("Cannot schedule heat on inactive arena: " + arena.getName());
        }

        int maxHeatNumber = heatRepository.findMaxHeatNumberByWorkoutId(workout.getId());
        int heatNumber = req.heatNumber() != null ? req.heatNumber() : maxHeatNumber + 1;
        if (heatRepository.existsByWorkoutIdAndHeatNumber(workout.getId(), heatNumber)) {
            throw new ConflictException("Heat number " + heatNumber + " already exists for workout " + workout.getId());
        }

        Heat heat = new Heat();
        heat.setWorkout(workout);
        heat.setArena(arena);
        heat.setHeatNumber(heatNumber);
        heat.setName(req.name() != null && !req.name().isBlank()
                ? req.name().trim()
                : "Heat " + heatNumber + " - " + workout.getDivision().getName());
        heat.setScheduledStartTime(req.scheduledStartTime());
        heat.setDurationMinutes(req.durationMinutes() != null ? req.durationMinutes() : workout.estimateDurationMinutes());
        heat.setCountdownSeconds(req.countdownSeconds() != null ? req.countdownSeconds() : 10);
        heat.setStatus(HeatStatus.SCHEDULED);

        for (int laneNum = 1; laneNum <= arena.getLaneCount(); laneNum++) {
            HeatLane lane = new HeatLane();
            lane.setLaneNumber(laneNum);
            lane.setLiveStatus(LaneLiveStatus.WAITING);
            heat.addLane(lane);
        }

        return toResponse(heatRepository.save(heat));
    }

    public HeatResponse update(Long id, HeatRequest req) {
        Lock lock = writeLockForHeat(id);
        lock.lock();
        try {
            return transactionTemplate.execute(status -> doUpdate(id, req));
        } finally {
            lock.unlock();
        }
    }

    private HeatResponse doUpdate(Long id, HeatRequest req) {
        Heat heat = heatRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + id));
        if (heat.getStatus() != HeatStatus.SCHEDULED && heat.getStatus() != HeatStatus.WARMUP) {
            throw new ConflictException("Cannot update heat in status " + heat.getStatus());
        }
        if (req.workoutId() != null && !req.workoutId().equals(heat.getWorkout().getId())) {
            Workout targetWorkout = workoutRepository.findById(req.workoutId())
                    .orElseThrow(() -> new ResourceNotFoundException("Workout not found: " + req.workoutId()));
            boolean hasAssignedParticipants = heat.getLanes().stream().anyMatch(l -> l.getParticipant() != null);
            if (!targetWorkout.getDivision().getId().equals(heat.getWorkout().getDivision().getId())
                    && hasAssignedParticipants) {
                throw new BadRequestException("Cannot change heat to workout in a different division while participants are assigned");
            }
            if (hasAssignedParticipants) {
                for (HeatLane lane : heat.getLanes()) {
                    Participant p = lane.getParticipant();
                    if (p != null) {
                        Integer cutAfter = p.getCutAfterEventNumber();
                        if (cutAfter != null && cutAfter < targetWorkout.getEventNumber()) {
                            throw new BadRequestException("Assigned participant " + p.getId()
                                    + " is cut before target workout event " + targetWorkout.getEventNumber());
                        }
                        if (heatLaneRepository.existsOtherLaneWithParticipantInWorkout(
                                targetWorkout.getId(), p.getId(), heat.getId(), lane.getLaneNumber())) {
                            throw new ConflictException("Assigned participant " + p.getId()
                                    + " is already assigned in target workout " + targetWorkout.getId());
                        }
                    }
                }
            }
            int targetHeatNumber = req.heatNumber() != null ? req.heatNumber() : heat.getHeatNumber();
            if (heatRepository.existsByWorkoutIdAndHeatNumberAndIdNot(
                    targetWorkout.getId(), targetHeatNumber, heat.getId())) {
                throw new ConflictException("Heat number " + targetHeatNumber
                        + " already exists for workout " + targetWorkout.getId());
            }
            heat.setWorkout(targetWorkout);
        }
        if (req.arenaId() != null && !req.arenaId().equals(heat.getArena().getId())) {
            Arena arena = arenaRepository.findById(req.arenaId())
                    .orElseThrow(() -> new ResourceNotFoundException("Arena not found: " + req.arenaId()));
            if (!arena.isActive()) {
                throw new BadRequestException("Cannot move heat to inactive arena: " + arena.getName());
            }
            boolean hasOccupiedOverflow = heat.getLanes().stream()
                    .anyMatch(l -> l.getLaneNumber() > arena.getLaneCount()
                            && (l.getParticipant() != null || l.getJudge() != null));
            if (hasOccupiedOverflow) {
                throw new ConflictException("Cannot move heat to arena '" + arena.getName()
                        + "' (" + arena.getLaneCount() + " lanes) because occupied lanes exist beyond lane " + arena.getLaneCount());
            }
            heat.getLanes().removeIf(l -> l.getLaneNumber() > arena.getLaneCount()
                    && l.getParticipant() == null && l.getJudge() == null);
            heat.setArena(arena);
        }
        if (req.heatNumber() != null && req.heatNumber() != heat.getHeatNumber()) {
            if (heatRepository.existsByWorkoutIdAndHeatNumberAndIdNot(
                    heat.getWorkout().getId(), req.heatNumber(), heat.getId())) {
                throw new ConflictException("Heat number " + req.heatNumber()
                        + " already exists for workout " + heat.getWorkout().getId());
            }
            heat.setHeatNumber(req.heatNumber());
        }
        if (req.name() != null && !req.name().isBlank()) {
            heat.setName(req.name().trim());
        }
        if (req.scheduledStartTime() != null) {
            heat.setScheduledStartTime(req.scheduledStartTime());
        }
        if (req.durationMinutes() != null) {
            heat.setDurationMinutes(req.durationMinutes());
        }
        if (req.countdownSeconds() != null) {
            heat.setCountdownSeconds(req.countdownSeconds());
        }
        heatRepository.saveAndFlush(heat);
        return toResponse(getDetailedEntity(id));
    }

    public void delete(Long id) {
        Lock lock = writeLockForHeat(id);
        lock.lock();
        try {
            transactionTemplate.executeWithoutResult(status -> {
                Heat heat = heatRepository.findByIdForUpdate(id)
                        .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + id));
                if (heat.getStatus() != HeatStatus.SCHEDULED && heat.getStatus() != HeatStatus.WARMUP) {
                    throw new ConflictException("Cannot delete heat in status " + heat.getStatus());
                }
                heatRepository.delete(heat);
            });
        } finally {
            lock.unlock();
        }
    }

    /**
     * One-click automatic Heat generator supporting multi-arena lanes,
     * leaderboard-based seeding, center-lane placement, and optional judge auto-pairing.
     */
    public List<HeatResponse> generateHeats(GenerateHeatsRequest req) {
        heatGenerationLock.lock();
        try {
            return transactionTemplate.execute(status -> doGenerateHeats(req));
        } finally {
            heatGenerationLock.unlock();
        }
    }

    private List<HeatResponse> doGenerateHeats(GenerateHeatsRequest req) {
        Workout workout = entityManager.find(Workout.class, req.workoutId(), LockModeType.PESSIMISTIC_WRITE);
        if (workout == null) {
            throw new ResourceNotFoundException("Workout not found: " + req.workoutId());
        }
        Arena arena = arenaRepository.findById(req.arenaId())
                .orElseThrow(() -> new ResourceNotFoundException("Arena not found: " + req.arenaId()));
        if (!arena.isActive()) {
            throw new BadRequestException("Cannot generate heats on inactive arena: " + arena.getName());
        }

        if (Boolean.TRUE.equals(req.replaceExisting())) {
            List<Heat> oldHeats = heatRepository.findAllByWorkoutIdOrderByHeatNumberAsc(workout.getId());
            boolean anyActive = oldHeats.stream().anyMatch(h -> h.getStatus() != HeatStatus.SCHEDULED);
            if (anyActive) {
                throw new ConflictException("Cannot replace heats because one or more heats have already started");
            }
            heatRepository.deleteAll(oldHeats);
            heatRepository.flush();
        }

        int lanesPerHeat = req.lanesPerHeat() != null
                ? Math.min(req.lanesPerHeat(), arena.getLaneCount())
                : arena.getLaneCount();
        if (lanesPerHeat < 1) {
            throw new BadRequestException("lanesPerHeat must be at least 1");
        }

        boolean onlyCheckedIn = Boolean.TRUE.equals(req.onlyCheckedIn());
        List<Participant> divisionEligible = participantRepository
                .findAllByDivisionIdAndStatusOrderByBibNumberAscDisplayNameAsc(workout.getDivision().getId(), ParticipantStatus.APPROVED)
                .stream()
                .filter(p -> p.getCutAfterEventNumber() == null || p.getCutAfterEventNumber() >= workout.getEventNumber())
                .filter(p -> !onlyCheckedIn || p.isCheckedIn())
                .toList();

        if (divisionEligible.isEmpty()) {
            throw new BadRequestException("No eligible participants found in division '" + workout.getDivision().getName() + "'");
        }

        Set<Long> alreadyScheduledIds = new HashSet<>(heatLaneRepository.findParticipantIdsByWorkoutId(workout.getId()));
        List<Participant> eligible = new ArrayList<>(divisionEligible.stream()
                .filter(p -> !alreadyScheduledIds.contains(p.getId()))
                .toList());

        if (eligible.isEmpty()) {
            throw new ConflictException("All eligible participants are already assigned to heats for workout " + workout.getId()
                    + "; set replaceExisting=true to regenerate");
        }

        SeedingStrategy strategy = req.seedingStrategy() != null ? req.seedingStrategy() : SeedingStrategy.LEADERBOARD_ASC;
        List<Participant> ordered = orderParticipants(eligible, workout.getDivision().getId(), strategy);

        int durationMinutes = req.durationMinutes() != null ? req.durationMinutes() : workout.estimateDurationMinutes();
        int changeoverMinutes = req.changeoverMinutes() != null ? req.changeoverMinutes() : 5;
        boolean centerLane = req.centerLaneSeeding() == null || req.centerLaneSeeding();
        boolean autoJudges = Boolean.TRUE.equals(req.autoAssignJudges());

        List<Judge> availableJudges = autoJudges ? judgeRepository.findAllByActiveTrueOrderBySurnameAscNameAsc() : List.of();
        List<Heat> scheduledHeatsForOverlap = autoJudges
                ? new ArrayList<>(heatRepository.findAllWithScheduledTimeAndLanes())
                : List.of();
        int baseHeatNumber = heatRepository.findMaxHeatNumberByWorkoutId(workout.getId());

        int numHeats = (int) Math.ceil((double) ordered.size() / lanesPerHeat);
        int remainder = ordered.size() % lanesPerHeat;
        int cursorIndex = 0;
        List<Heat> created = new ArrayList<>();
        LocalDateTime cursorTime = req.firstHeatStartTime();

        // Partition participants into heats; for LEADERBOARD_ASC, place partial remainder in Heat 1 so final Heat is full
        for (int hIdx = 0; hIdx < numHeats; hIdx++) {
            int batchSize = (strategy == SeedingStrategy.LEADERBOARD_ASC && remainder != 0 && hIdx == 0)
                    ? remainder
                    : Math.min(lanesPerHeat, ordered.size() - cursorIndex);
            List<Participant> heatBatch = new ArrayList<>(ordered.subList(cursorIndex, cursorIndex + batchSize));
            cursorIndex += batchSize;

            // For center-lane placement, sort batch best-first so the #1 seed of this heat lands in the center lane
            if (strategy == SeedingStrategy.LEADERBOARD_ASC) {
                Collections.reverse(heatBatch);
            }

            int heatNumber = baseHeatNumber + hIdx + 1;
            Heat heat = new Heat();
            heat.setWorkout(workout);
            heat.setArena(arena);
            heat.setHeatNumber(heatNumber);
            heat.setName("Heat " + heatNumber + " - " + workout.getDivision().getName());
            heat.setScheduledStartTime(cursorTime);
            heat.setDurationMinutes(durationMinutes);
            heat.setCountdownSeconds(10);
            heat.setStatus(HeatStatus.SCHEDULED);

            List<Integer> lanePlacementOrder = centerLane
                    ? computeCenterLaneOrder(lanesPerHeat)
                    : sequentialLaneOrder(lanesPerHeat);

            Map<Integer, Participant> participantByLane = new HashMap<>();
            for (int i = 0; i < heatBatch.size(); i++) {
                participantByLane.put(lanePlacementOrder.get(i), heatBatch.get(i));
            }

            List<Judge> freeJudgesForHeat = autoJudges
                    ? findAvailableJudgesForWindow(availableJudges, scheduledHeatsForOverlap, cursorTime, durationMinutes)
                    : List.of();

            int judgeIdx = 0;
            for (int laneNum = 1; laneNum <= lanesPerHeat; laneNum++) {
                HeatLane lane = new HeatLane();
                lane.setLaneNumber(laneNum);
                lane.setLiveStatus(LaneLiveStatus.WAITING);
                Participant assigned = participantByLane.get(laneNum);
                lane.setParticipant(assigned);
                if (assigned != null && judgeIdx < freeJudgesForHeat.size()) {
                    lane.setJudge(freeJudgesForHeat.get(judgeIdx));
                    judgeIdx++;
                }
                heat.addLane(lane);
            }

            Heat saved = heatRepository.save(heat);
            created.add(saved);
            if (autoJudges) {
                scheduledHeatsForOverlap.add(saved);
            }
            cursorTime = cursorTime.plusMinutes(durationMinutes + changeoverMinutes);
        }

        return created.stream().map(this::toResponse).toList();
    }

    private List<Judge> findAvailableJudgesForWindow(
            List<Judge> activeJudges,
            List<Heat> scheduledHeats,
            LocalDateTime windowStart,
            int durationMinutes
    ) {
        if (activeJudges.isEmpty()) {
            return List.of();
        }
        Set<Long> busyJudgeIds = new HashSet<>();
        if (windowStart != null) {
            LocalDateTime windowEnd = windowStart.plusMinutes(Math.max(1, durationMinutes));
            for (Heat existing : scheduledHeats) {
                LocalDateTime existingStart = existing.getScheduledStartTime();
                if (existingStart == null) {
                    continue;
                }
                LocalDateTime existingEnd = existingStart.plusMinutes(Math.max(1, existing.getDurationMinutes()));
                if (windowStart.isBefore(existingEnd) && existingStart.isBefore(windowEnd)) {
                    for (HeatLane lane : existing.getLanes()) {
                        if (lane.getJudge() != null) {
                            busyJudgeIds.add(lane.getJudge().getId());
                        }
                    }
                }
            }
        }
        return activeJudges.stream()
                .filter(j -> !busyJudgeIds.contains(j.getId()))
                .toList();
    }

    @Transactional
    public List<HeatResponse> shiftSchedule(ShiftScheduleRequest req) {
        if (req.shiftMinutes() == null
                || req.shiftMinutes() < -MAX_SHIFT_MINUTES
                || req.shiftMinutes() > MAX_SHIFT_MINUTES) {
            throw new BadRequestException("shiftMinutes must be between -" + MAX_SHIFT_MINUTES + " and " + MAX_SHIFT_MINUTES);
        }
        List<Heat> targets;
        if (req.heatIds() != null && !req.heatIds().isEmpty()) {
            targets = heatRepository.findAllById(req.heatIds());
        } else if (req.workoutId() != null) {
            targets = heatRepository.findAllByWorkoutIdOrderByHeatNumberAsc(req.workoutId());
        } else if (req.arenaId() != null) {
            targets = heatRepository.findAllByArenaIdOrderByScheduledStartTimeAscHeatNumberAsc(req.arenaId());
        } else {
            targets = heatRepository.findAllByOrderByScheduledStartTimeAscHeatNumberAsc();
        }

        List<Heat> eligibleTargets = targets.stream()
                .filter(h -> req.workoutId() == null || h.getWorkout().getId().equals(req.workoutId()))
                .filter(h -> req.arenaId() == null || h.getArena().getId().equals(req.arenaId()))
                .filter(h -> h.getStatus() == HeatStatus.SCHEDULED || h.getStatus() == HeatStatus.WARMUP)
                .toList();

        for (Heat heat : eligibleTargets) {
            if (heat.getScheduledStartTime() != null) {
                LocalDateTime shifted = heat.getScheduledStartTime().plusMinutes(req.shiftMinutes());
                if (shifted.getYear() < 1970 || shifted.getYear() > 9999) {
                    throw new BadRequestException("Shifted scheduledStartTime is out of valid year range (1970..9999)");
                }
                heat.setScheduledStartTime(shifted);
            }
        }
        return heatRepository.saveAll(eligibleTargets).stream().map(this::toResponse).toList();
    }

    public HeatResponse assignLane(Long heatId, int laneNumber, AssignLaneRequest req) {
        Long workoutId = heatRepository.findWorkoutIdById(heatId)
                .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + heatId));
        ReentrantLock workoutLock = lockForWorkout(workoutId);
        Lock heatLock = writeLockForHeat(heatId);
        workoutLock.lock();
        try {
            heatLock.lock();
            try {
                HeatResponse response = transactionTemplate.execute(status -> doAssignLane(heatId, laneNumber, req));
                if (response != null) {
                    broadcastHeatUpdate(response);
                }
                return response;
            } finally {
                heatLock.unlock();
            }
        } finally {
            workoutLock.unlock();
        }
    }

    private HeatResponse doAssignLane(Long heatId, int laneNumber, AssignLaneRequest req) {
        Long workoutId = heatRepository.findWorkoutIdById(heatId)
                .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + heatId));
        entityManager.find(Workout.class, workoutId, LockModeType.PESSIMISTIC_WRITE);
        Heat heat = heatRepository.findByIdForUpdate(heatId)
                .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + heatId));

        if (heat.getStatus() != HeatStatus.SCHEDULED && heat.getStatus() != HeatStatus.WARMUP) {
            throw new ConflictException("Cannot modify lane assignments for heat in status " + heat.getStatus());
        }

        int maxLanes = heat.getArena().getLaneCount();
        if (laneNumber < 1 || laneNumber > maxLanes) {
            throw new BadRequestException("Lane number " + laneNumber + " is out of bounds for arena '"
                    + heat.getArena().getName() + "' (valid: 1.." + maxLanes + ")");
        }

        Participant participant = null;
        if (req.participantId() != null) {
            participant = participantRepository.findById(req.participantId())
                    .orElseThrow(() -> new ResourceNotFoundException("Participant not found: " + req.participantId()));
            if (!participant.getDivision().getId().equals(heat.getWorkout().getDivision().getId())) {
                throw new BadRequestException("Participant division does not match heat workout division");
            }
            if (participant.getStatus() != ParticipantStatus.APPROVED) {
                throw new BadRequestException("Cannot assign participant with status " + participant.getStatus() + " to a heat lane");
            }
            Integer cutAfter = participant.getCutAfterEventNumber();
            if (cutAfter != null && cutAfter < heat.getWorkout().getEventNumber()) {
                throw new BadRequestException("Participant was cut after event " + cutAfter
                        + " and is ineligible for event " + heat.getWorkout().getEventNumber());
            }
            if (heatLaneRepository.existsOtherLaneWithParticipantInWorkout(
                    heat.getWorkout().getId(), participant.getId(), heat.getId(), laneNumber)) {
                throw new ConflictException("Participant " + participant.getId()
                        + " is already assigned to another lane in workout " + heat.getWorkout().getId());
            }
        }

        Judge judge = null;
        if (req.judgeId() != null) {
            judge = judgeRepository.findById(req.judgeId())
                    .orElseThrow(() -> new ResourceNotFoundException("Judge not found: " + req.judgeId()));
            if (!judge.isActive()) {
                throw new BadRequestException("Cannot assign inactive judge: " + judge.getId());
            }
            Long judgeId = judge.getId();
            boolean duplicateJudgeInHeat = heat.getLanes().stream()
                    .anyMatch(l -> l.getLaneNumber() != laneNumber
                            && l.getJudge() != null
                            && l.getJudge().getId().equals(judgeId));
            if (duplicateJudgeInHeat) {
                throw new ConflictException("Judge " + judgeId + " is already assigned to another lane in heat " + heatId);
            }
        }

        HeatLane lane = heat.getLanes().stream()
                .filter(l -> l.getLaneNumber() == laneNumber)
                .findFirst()
                .orElseGet(() -> {
                    HeatLane nl = new HeatLane();
                    nl.setLaneNumber(laneNumber);
                    nl.setLiveStatus(LaneLiveStatus.WAITING);
                    heat.addLane(nl);
                    return nl;
                });

        lane.setParticipant(participant);
        lane.setJudge(judge);

        heatRepository.saveAndFlush(heat);
        return toResponse(getDetailedEntity(heatId));
    }

    public List<HeatResponse> swapLanes(SwapLanesRequest req) {
        int s1 = stripeIndex(req.sourceHeatId());
        int s2 = stripeIndex(req.targetHeatId());
        Lock firstLock = heatLocks[Math.min(s1, s2)].writeLock();
        Lock secondLock = (s1 != s2) ? heatLocks[Math.max(s1, s2)].writeLock() : null;

        firstLock.lock();
        try {
            if (secondLock != null) {
                secondLock.lock();
            }
            try {
                List<HeatResponse> responses = transactionTemplate.execute(status -> doSwapLanes(req));
                if (responses != null) {
                    for (HeatResponse resp : responses) {
                        broadcastHeatUpdate(resp);
                    }
                }
                return responses;
            } finally {
                if (secondLock != null) {
                    secondLock.unlock();
                }
            }
        } finally {
            firstLock.unlock();
        }
    }

    private List<HeatResponse> doSwapLanes(SwapLanesRequest req) {
        Long firstHeatId = Math.min(req.sourceHeatId(), req.targetHeatId());
        Long secondHeatId = Math.max(req.sourceHeatId(), req.targetHeatId());
        heatRepository.findByIdForUpdate(firstHeatId)
                .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + firstHeatId));
        if (!firstHeatId.equals(secondHeatId)) {
            heatRepository.findByIdForUpdate(secondHeatId)
                    .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + secondHeatId));
        }

        HeatLane source = heatLaneRepository.findByHeatIdAndLaneNumber(req.sourceHeatId(), req.sourceLaneNumber())
                .orElseThrow(() -> new ResourceNotFoundException("Source lane not found: heat=" + req.sourceHeatId() + ", lane=" + req.sourceLaneNumber()));
        HeatLane target = heatLaneRepository.findByHeatIdAndLaneNumber(req.targetHeatId(), req.targetLaneNumber())
                .orElseThrow(() -> new ResourceNotFoundException("Target lane not found: heat=" + req.targetHeatId() + ", lane=" + req.targetLaneNumber()));

        Heat sourceHeat = source.getHeat();
        Heat targetHeat = target.getHeat();
        if (!sourceHeat.getWorkout().getId().equals(targetHeat.getWorkout().getId())) {
            throw new BadRequestException("Cannot swap lanes across different workouts");
        }
        if (!sourceHeat.getWorkout().getDivision().getId().equals(targetHeat.getWorkout().getDivision().getId())) {
            throw new BadRequestException("Cannot swap lanes across different divisions");
        }
        if (sourceHeat.getStatus() != HeatStatus.SCHEDULED && sourceHeat.getStatus() != HeatStatus.WARMUP) {
            throw new ConflictException("Cannot swap lanes while source heat is in status " + sourceHeat.getStatus());
        }
        if (targetHeat.getStatus() != HeatStatus.SCHEDULED && targetHeat.getStatus() != HeatStatus.WARMUP) {
            throw new ConflictException("Cannot swap lanes while target heat is in status " + targetHeat.getStatus());
        }

        Participant srcParticipant = source.getParticipant();
        Participant tgtParticipant = target.getParticipant();
        if (req.sourceHeatId().equals(req.targetHeatId())
                && req.sourceLaneNumber().equals(req.targetLaneNumber())) {
            return List.of(toResponse(getDetailedEntity(req.sourceHeatId())));
        }
        if (req.sourceHeatId().equals(req.targetHeatId()) && srcParticipant != null) {
            // Temporarily vacate source to avoid transient UNIQUE (heat_id, participant_id) violation
            source.setParticipant(null);
            heatLaneRepository.saveAndFlush(source);
        }
        target.setParticipant(srcParticipant);
        heatLaneRepository.saveAndFlush(target);
        source.setParticipant(tgtParticipant);
        heatLaneRepository.saveAndFlush(source);

        HeatResponse srcResp = toResponse(getDetailedEntity(req.sourceHeatId()));
        if (req.sourceHeatId().equals(req.targetHeatId())) {
            return List.of(srcResp);
        }
        HeatResponse tgtResp = toResponse(getDetailedEntity(req.targetHeatId()));
        return List.of(srcResp, tgtResp);
    }

    public HeatResponse controlTimer(Long heatId, String action, Integer countdownOverride) {
        Lock lock = writeLockForHeat(heatId);
        lock.lock();
        try {
            HeatResponse response = transactionTemplate.execute(status -> doControlTimer(heatId, action, countdownOverride));
            if (response != null) {
                broadcastHeatUpdate(response);
            }
            return response;
        } finally {
            lock.unlock();
        }
    }

    private HeatResponse doControlTimer(Long heatId, String action, Integer countdownOverride) {
        Heat heat = heatRepository.findByIdForUpdate(heatId)
                .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + heatId));
        Instant now = Instant.now();
        String normalized = action != null ? action.trim().toLowerCase(Locale.ROOT) : "";

        switch (normalized) {
            case "warmup" -> {
                if (heat.getStatus() != HeatStatus.SCHEDULED && heat.getStatus() != HeatStatus.WARMUP) {
                    throw new BadRequestException("Cannot transition heat to WARMUP from status " + heat.getStatus());
                }
                heat.setStatus(HeatStatus.WARMUP);
            }
            case "start" -> {
                if (heat.getStatus() != HeatStatus.SCHEDULED && heat.getStatus() != HeatStatus.WARMUP) {
                    throw new BadRequestException("Cannot start heat from status " + heat.getStatus());
                }
                if (countdownOverride != null && countdownOverride < 0) {
                    throw new BadRequestException("countdownSeconds must be >= 0");
                }
                int countdown = countdownOverride != null ? countdownOverride : heat.getCountdownSeconds();
                heat.setCountdownSeconds(Math.max(0, countdown));
                heat.setTimerStartedAt(now);
                heat.setTimerPausedAt(null);
                heat.setAccumulatedPausedMillis(0L);
                heat.setTimerStoppedAt(null);
                heat.setStatus(countdown > 0 ? HeatStatus.COUNTDOWN : HeatStatus.RUNNING);
                activateOccupiedWaitingLanes(heat, now);
            }
            case "running" -> {
                HeatStatus current = heat.getStatus();
                if (current == HeatStatus.SCHEDULED || current == HeatStatus.WARMUP) {
                    heat.setCountdownSeconds(0);
                    heat.setTimerStartedAt(now);
                    heat.setTimerPausedAt(null);
                    heat.setAccumulatedPausedMillis(0L);
                    heat.setTimerStoppedAt(null);
                    heat.setStatus(HeatStatus.RUNNING);
                    activateOccupiedWaitingLanes(heat, now);
                } else if (current == HeatStatus.COUNTDOWN) {
                    if (heat.computeElapsedMillis(now) < 0) {
                        heat.setCountdownSeconds(0);
                        heat.setTimerStartedAt(now);
                        heat.setAccumulatedPausedMillis(0L);
                    }
                    heat.setTimerPausedAt(null);
                    heat.setStatus(HeatStatus.RUNNING);
                    activateOccupiedWaitingLanes(heat, now);
                } else {
                    throw new BadRequestException("Cannot transition heat to RUNNING from status " + current);
                }
            }
            case "pause" -> {
                if (heat.getStatus() != HeatStatus.RUNNING && heat.getStatus() != HeatStatus.COUNTDOWN) {
                    throw new BadRequestException("Cannot pause heat in status " + heat.getStatus());
                }
                heat.setTimerPausedAt(now);
                heat.setStatus(HeatStatus.PAUSED);
            }
            case "resume" -> {
                if (heat.getStatus() != HeatStatus.PAUSED || heat.getTimerPausedAt() == null) {
                    throw new BadRequestException("Cannot resume heat that is not paused");
                }
                long pausedDuration = Duration.between(heat.getTimerPausedAt(), now).toMillis();
                heat.setAccumulatedPausedMillis(heat.getAccumulatedPausedMillis() + Math.max(0L, pausedDuration));
                heat.setTimerPausedAt(null);
                long elapsed = heat.computeElapsedMillis(now);
                heat.setStatus(elapsed < 0 ? HeatStatus.COUNTDOWN : HeatStatus.RUNNING);
            }
            case "stop", "finish" -> {
                if (heat.getStatus() != HeatStatus.RUNNING
                        && heat.getStatus() != HeatStatus.COUNTDOWN
                        && heat.getStatus() != HeatStatus.PAUSED) {
                    throw new BadRequestException("Cannot stop heat in status " + heat.getStatus());
                }
                if ((heat.getStatus() == HeatStatus.COUNTDOWN || heat.getStatus() == HeatStatus.PAUSED)
                        && heat.computeElapsedMillis(now) < 0) {
                    throw new BadRequestException("Cannot stop heat while countdown is still active; use 'reset' to cancel");
                }
                if (heat.getStatus() == HeatStatus.PAUSED && heat.getTimerPausedAt() != null) {
                    heat.setTimerStoppedAt(heat.getTimerPausedAt());
                } else {
                    heat.setTimerStoppedAt(now);
                }
                heat.setTimerPausedAt(null);
                heat.setStatus(HeatStatus.FINISHED);
            }
            case "complete" -> {
                if (heat.getStatus() != HeatStatus.FINISHED
                        && heat.getStatus() != HeatStatus.RUNNING
                        && heat.getStatus() != HeatStatus.COUNTDOWN
                        && heat.getStatus() != HeatStatus.PAUSED) {
                    throw new BadRequestException("Cannot complete heat in status " + heat.getStatus());
                }
                if ((heat.getStatus() == HeatStatus.COUNTDOWN || heat.getStatus() == HeatStatus.PAUSED)
                        && heat.computeElapsedMillis(now) < 0) {
                    throw new BadRequestException("Cannot complete heat while countdown is still active; use 'reset' to cancel");
                }
                if (heat.getStatus() == HeatStatus.PAUSED && heat.getTimerPausedAt() != null) {
                    heat.setTimerStoppedAt(heat.getTimerPausedAt());
                } else if (heat.getTimerStoppedAt() == null) {
                    heat.setTimerStoppedAt(now);
                }
                heat.setTimerPausedAt(null);
                heat.setStatus(HeatStatus.COMPLETED);
            }
            case "reset" -> {
                if (heat.getStatus() == HeatStatus.COMPLETED) {
                    throw new ConflictException("Cannot reset a COMPLETED heat");
                }
                heat.setStatus(HeatStatus.SCHEDULED);
                heat.setTimerStartedAt(null);
                heat.setTimerPausedAt(null);
                heat.setAccumulatedPausedMillis(0L);
                heat.setTimerStoppedAt(null);
                for (HeatLane lane : heat.getLanes()) {
                    lane.setLiveStatus(LaneLiveStatus.WAITING);
                    lane.setCurrentBlockIndex(0);
                    lane.setCurrentRound(1);
                    lane.setCurrentMovementIndex(0);
                    lane.setCurrentReps(0);
                    lane.setNoRepCount(0);
                    lane.setCurrentWeight(null);
                    lane.setLastTiebreakSeconds(null);
                    lane.setFinishTimeSeconds(null);
                    lane.setLastUpdatedAt(now);
                }
            }
            default -> throw new BadRequestException("Unknown timer action: " + action
                    + ". Allowed: warmup, start, running, pause, resume, stop, complete, reset");
        }

        heatRepository.saveAndFlush(heat);
        return toResponse(getDetailedEntity(heatId));
    }

    private void activateOccupiedWaitingLanes(Heat heat, Instant now) {
        for (HeatLane lane : heat.getLanes()) {
            if (lane.getParticipant() != null && lane.getLiveStatus() == LaneLiveStatus.WAITING) {
                lane.setLiveStatus(LaneLiveStatus.ACTIVE);
                lane.setLastUpdatedAt(now);
            }
        }
    }

    public void broadcastHeatUpdate(HeatResponse response) {
        HeatResponse publicPayload = redactJudgeCodes(response);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    messagingTemplate.convertAndSend("/topic/heats/" + publicPayload.id(), publicPayload);
                }
            });
        } else {
            messagingTemplate.convertAndSend("/topic/heats/" + publicPayload.id(), publicPayload);
        }
    }

    private HeatResponse redactJudgeCodes(HeatResponse response) {
        boolean anyJudgeCode = response.lanes().stream().anyMatch(l -> l.judgeCode() != null);
        if (!anyJudgeCode) {
            return response;
        }
        List<HeatLaneResponse> sanitizedLanes = response.lanes().stream()
                .map(l -> new HeatLaneResponse(
                        l.id(), l.laneNumber(), l.participantId(), l.participantName(),
                        l.bibNumber(), l.boxClub(), l.country(),
                        l.judgeId(), l.judgeName(), null,
                        l.liveStatus(), l.currentBlockIndex(), l.currentRound(),
                        l.currentMovementIndex(), l.currentReps(), l.noRepCount(),
                        l.currentWeight(), l.lastTiebreakSeconds(), l.finishTimeSeconds(),
                        l.liveRank(), l.lastUpdatedAt()
                ))
                .toList();
        return new HeatResponse(
                response.id(), response.workoutId(), response.eventNumber(), response.workoutName(),
                response.divisionId(), response.divisionName(), response.arenaId(), response.arenaName(),
                response.heatNumber(), response.name(), response.scheduledStartTime(),
                response.durationMinutes(), response.timer(), sanitizedLanes
        );
    }

    public Heat getEntity(Long id) {
        return heatRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + id));
    }

    public Heat getDetailedEntity(Long id) {
        return heatRepository.findByIdDetailed(id)
                .orElseThrow(() -> new ResourceNotFoundException("Heat not found: " + id));
    }

    /**
     * Computes CrossFit/Circle21 center-lane fill order (e.g. 6 lanes -> [3, 4, 2, 5, 1, 6]).
     */
    public static List<Integer> computeCenterLaneOrder(int laneCount) {
        List<Integer> order = new ArrayList<>(laneCount);
        int center = (laneCount + 1) / 2;
        order.add(center);
        for (int offset = 1; order.size() < laneCount; offset++) {
            if (center + offset <= laneCount) {
                order.add(center + offset);
            }
            if (center - offset >= 1 && order.size() < laneCount) {
                order.add(center - offset);
            }
        }
        return order;
    }

    private List<Integer> sequentialLaneOrder(int laneCount) {
        List<Integer> order = new ArrayList<>(laneCount);
        for (int i = 1; i <= laneCount; i++) {
            order.add(i);
        }
        return order;
    }

    private List<Participant> orderParticipants(List<Participant> eligible, Long divisionId, SeedingStrategy strategy) {
        List<Participant> copy = new ArrayList<>(eligible);
        switch (strategy) {
            case RANDOM -> Collections.shuffle(copy);
            case ALPHABETICAL -> copy.sort(Comparator.comparing(Participant::getDisplayName, String.CASE_INSENSITIVE_ORDER));
            case LEADERBOARD_ASC, LEADERBOARD_DESC -> {
                DivisionLeaderboardResponse lb = leaderboardService.getDivisionLeaderboard(divisionId, true);
                Map<Long, Integer> rankIndex = new HashMap<>();
                for (int i = 0; i < lb.standings().size(); i++) {
                    LeaderboardRow row = lb.standings().get(i);
                    rankIndex.put(row.participantId(), i);
                }
                copy.sort(Comparator.comparingInt(p -> rankIndex.getOrDefault(p.getId(), Integer.MAX_VALUE)));
                if (strategy == SeedingStrategy.LEADERBOARD_ASC) {
                    // Lowest ranked first (Heat 1), #1 ranked last (Final Heat)
                    Collections.reverse(copy);
                }
            }
        }
        return copy;
    }

    public HeatResponse toResponse(Heat heat) {
        return toResponse(heat, AuthContext.current().atLeast(Role.JUDGE));
    }

    public HeatResponse toPublicResponse(Heat heat) {
        return toResponse(heat, false);
    }

    public HeatResponse toResponse(Heat heat, boolean includeJudgeCodes) {
        Instant now = Instant.now();
        long elapsedMillis = heat.computeElapsedMillis(now);

        HeatStatus effectiveStatus = heat.getStatus();
        if (effectiveStatus == HeatStatus.COUNTDOWN && elapsedMillis >= 0) {
            effectiveStatus = HeatStatus.RUNNING;
        }

        HeatTimerState timer = new HeatTimerState(
                effectiveStatus,
                heat.getCountdownSeconds(),
                heat.getTimerStartedAt(),
                heat.getTimerPausedAt(),
                heat.getAccumulatedPausedMillis(),
                heat.getTimerStoppedAt(),
                elapsedMillis,
                now
        );

        Map<Long, Integer> liveRanks = computeLiveLaneRanks(heat.getLanes(), heat.getWorkout().getBlocks());

        List<HeatLaneResponse> lanes = heat.getLanes().stream()
                .sorted(Comparator.comparingInt(HeatLane::getLaneNumber))
                .map(l -> new HeatLaneResponse(
                        l.getId(),
                        l.getLaneNumber(),
                        l.getParticipant() != null ? l.getParticipant().getId() : null,
                        l.getParticipant() != null ? l.getParticipant().getDisplayName() : null,
                        l.getParticipant() != null ? l.getParticipant().getBibNumber() : null,
                        l.getParticipant() != null ? l.getParticipant().getBoxClub() : null,
                        l.getParticipant() != null ? l.getParticipant().getCountry() : null,
                        l.getJudge() != null ? l.getJudge().getId() : null,
                        l.getJudge() != null ? l.getJudge().getFullName() : null,
                        includeJudgeCodes && l.getJudge() != null ? l.getJudge().getCode() : null,
                        l.getLiveStatus(),
                        l.getCurrentBlockIndex(),
                        l.getCurrentRound(),
                        l.getCurrentMovementIndex(),
                        l.getCurrentReps(),
                        l.getNoRepCount(),
                        l.getCurrentWeight(),
                        l.getLastTiebreakSeconds(),
                        l.getFinishTimeSeconds(),
                        l.getId() != null ? liveRanks.get(l.getId()) : null,
                        l.getLastUpdatedAt()
                ))
                .toList();

        Workout w = heat.getWorkout();
        return new HeatResponse(
                heat.getId(),
                w.getId(),
                w.getEventNumber(),
                w.getName(),
                w.getDivision().getId(),
                w.getDivision().getName(),
                heat.getArena().getId(),
                heat.getArena().getName(),
                heat.getHeatNumber(),
                heat.getName(),
                heat.getScheduledStartTime(),
                heat.getDurationMinutes(),
                timer,
                lanes
        );
    }

    private Map<Long, Integer> computeLiveLaneRanks(List<HeatLane> lanes, List<WorkoutBlock> blocks) {
        List<WorkoutBlock> safeBlocks = blocks != null ? blocks : List.of();
        Comparator<HeatLane> comparator = (a, b) -> compareLiveLaneProgress(a, b, safeBlocks);

        List<HeatLane> occupied = lanes.stream()
                .filter(l -> l.getParticipant() != null && l.getId() != null)
                .sorted(comparator)
                .toList();

        Map<Long, Integer> result = new HashMap<>();
        for (int i = 0; i < occupied.size(); i++) {
            if (i > 0 && comparator.compare(occupied.get(i - 1), occupied.get(i)) == 0) {
                result.put(occupied.get(i).getId(), result.get(occupied.get(i - 1).getId()));
            } else {
                result.put(occupied.get(i).getId(), i + 1);
            }
        }
        return result;
    }

    private int compareLiveLaneProgress(HeatLane a, HeatLane b, List<WorkoutBlock> blocks) {
        int outerA = outerStatusTier(a.getLiveStatus());
        int outerB = outerStatusTier(b.getLiveStatus());
        if (outerA != outerB) {
            return Integer.compare(outerA, outerB);
        }
        if (outerA == 1 || outerA == 3) {
            return 0;
        }

        boolean multiBlock = blocks.size() > 1;
        if (multiBlock) {
            int blockCmp = Integer.compare(b.getCurrentBlockIndex(), a.getCurrentBlockIndex());
            if (blockCmp != 0) {
                return blockCmp;
            }
        }

        ScoreType scoreType = resolveScoreType(blocks, multiBlock ? a.getCurrentBlockIndex() : 0);

        if (scoreType == ScoreType.TIME) {
            int finishTierA = a.getLiveStatus() == LaneLiveStatus.FINISHED ? 0 : 1;
            int finishTierB = b.getLiveStatus() == LaneLiveStatus.FINISHED ? 0 : 1;
            if (finishTierA != finishTierB) {
                return Integer.compare(finishTierA, finishTierB);
            }
            if (finishTierA == 0) {
                int timeCmp = compareNullableAsc(a.getFinishTimeSeconds(), b.getFinishTimeSeconds());
                if (timeCmp != 0) {
                    return timeCmp;
                }
                return compareNullableAsc(a.getLastTiebreakSeconds(), b.getLastTiebreakSeconds());
            }
            int repCmp = Integer.compare(b.getCurrentReps(), a.getCurrentReps());
            if (repCmp != 0) {
                return repCmp;
            }
            int weightCmp = compareNullableDesc(a.getCurrentWeight(), b.getCurrentWeight());
            if (weightCmp != 0) {
                return weightCmp;
            }
            return compareNullableAsc(a.getLastTiebreakSeconds(), b.getLastTiebreakSeconds());
        }

        if (scoreType == ScoreType.WEIGHT) {
            int weightCmp = compareNullableDesc(a.getCurrentWeight(), b.getCurrentWeight());
            if (weightCmp != 0) {
                return weightCmp;
            }
            int repCmp = Integer.compare(b.getCurrentReps(), a.getCurrentReps());
            if (repCmp != 0) {
                return repCmp;
            }
            return compareNullableAsc(a.getLastTiebreakSeconds(), b.getLastTiebreakSeconds());
        }

        // REPS / AMRAP / CALORIES / DISTANCE / WATTS / POINTS: higher reps wins regardless of FINISHED vs ACTIVE
        int repCmp = Integer.compare(b.getCurrentReps(), a.getCurrentReps());
        if (repCmp != 0) {
            return repCmp;
        }
        int weightCmp = compareNullableDesc(a.getCurrentWeight(), b.getCurrentWeight());
        if (weightCmp != 0) {
            return weightCmp;
        }
        return compareNullableAsc(a.getLastTiebreakSeconds(), b.getLastTiebreakSeconds());
    }

    private ScoreType resolveScoreType(List<WorkoutBlock> blocks, int blockIndex) {
        if (blocks == null || blocks.isEmpty()) {
            return ScoreType.TIME;
        }
        int idx = Math.max(0, Math.min(blockIndex, blocks.size() - 1));
        WorkoutBlock block = blocks.get(idx);
        if (block.getScoreType() != null) {
            return block.getScoreType();
        }
        if (block.getWorkoutBlockType() == WorkoutBlockType.FOR_WEIGHT) {
            return ScoreType.WEIGHT;
        }
        if (block.getWorkoutBlockType() == WorkoutBlockType.FOR_TIME) {
            return ScoreType.TIME;
        }
        return ScoreType.REPS;
    }

    private int outerStatusTier(LaneLiveStatus status) {
        if (status == null) {
            return 1;
        }
        return switch (status) {
            case FINISHED, ACTIVE, CAPPED -> 0;
            case WAITING -> 1;
            case DNF -> 2;
            case DNS -> 3;
        };
    }

    private int compareNullableAsc(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        return a.compareTo(b);
    }

    private int compareNullableDesc(BigDecimal a, BigDecimal b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        return b.compareTo(a);
    }
}
