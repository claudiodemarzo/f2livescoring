package org.demarzo.f2livescoring.repository;

import jakarta.persistence.LockModeType;
import org.demarzo.f2livescoring.model.HeatLane;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface HeatLaneRepository extends JpaRepository<HeatLane, Long> {
    Optional<HeatLane> findByHeatIdAndLaneNumber(Long heatId, int laneNumber);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from HeatLane l where l.heat.id = :heatId and l.laneNumber = :laneNumber")
    Optional<HeatLane> findByHeatIdAndLaneNumberForUpdate(@Param("heatId") Long heatId, @Param("laneNumber") int laneNumber);

    List<HeatLane> findAllByParticipantIdOrderByHeatScheduledStartTimeAsc(Long participantId);
    List<HeatLane> findAllByJudgeIdOrderByHeatScheduledStartTimeAsc(Long judgeId);
    List<HeatLane> findAllByHeatIdOrderByLaneNumberAsc(Long heatId);

    @Query("select distinct l.participant.id from HeatLane l where l.heat.workout.id = :workoutId and l.participant is not null")
    List<Long> findParticipantIdsByWorkoutId(@Param("workoutId") Long workoutId);

    @Query("""
        select count(l) > 0 from HeatLane l
        where l.heat.arena.id = :arenaId
          and l.laneNumber > :maxLaneNumber
          and (l.participant is not null or l.judge is not null)
        """)
    boolean existsOccupiedLaneAbove(@Param("arenaId") Long arenaId, @Param("maxLaneNumber") int maxLaneNumber);

    @Query("""
        select count(l) > 0 from HeatLane l
        where l.heat.workout.id = :workoutId
          and l.participant.id = :participantId
          and not (l.heat.id = :excludeHeatId and l.laneNumber = :excludeLaneNumber)
        """)
    boolean existsOtherLaneWithParticipantInWorkout(
            @Param("workoutId") Long workoutId,
            @Param("participantId") Long participantId,
            @Param("excludeHeatId") Long excludeHeatId,
            @Param("excludeLaneNumber") int excludeLaneNumber
    );
}
