package org.demarzo.f2livescoring.repository;

import jakarta.persistence.LockModeType;
import org.demarzo.f2livescoring.model.Heat;
import org.demarzo.f2livescoring.model.HeatStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface HeatRepository extends JpaRepository<Heat, Long> {
    List<Heat> findAllByOrderByScheduledStartTimeAscHeatNumberAsc();
    List<Heat> findAllByWorkoutIdOrderByHeatNumberAsc(Long workoutId);
    List<Heat> findAllByArenaIdOrderByScheduledStartTimeAscHeatNumberAsc(Long arenaId);
    List<Heat> findAllByWorkoutDivisionIdOrderByScheduledStartTimeAscHeatNumberAsc(Long divisionId);
    List<Heat> findAllByStatusInOrderByScheduledStartTimeAscHeatNumberAsc(List<HeatStatus> statuses);

    @Query("select coalesce(max(h.heatNumber), 0) from Heat h where h.workout.id = :workoutId")
    int findMaxHeatNumberByWorkoutId(@Param("workoutId") Long workoutId);

    boolean existsByWorkoutIdAndHeatNumber(Long workoutId, int heatNumber);

    boolean existsByWorkoutIdAndHeatNumberAndIdNot(Long workoutId, int heatNumber, Long id);

    @Query("""
        select distinct h from Heat h
        left join fetch h.lanes l
        left join fetch l.judge j
        where h.scheduledStartTime is not null
        """)
    List<Heat> findAllWithScheduledTimeAndLanes();

    @Query("select h.workout.id from Heat h where h.id = :id")
    Optional<Long> findWorkoutIdById(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select h from Heat h where h.id = :id")
    Optional<Heat> findByIdForUpdate(@Param("id") Long id);

    @Query("""
        select distinct h from Heat h
        left join fetch h.lanes l
        left join fetch l.participant p
        left join fetch l.judge j
        join fetch h.workout w
        join fetch w.division d
        join fetch h.arena a
        where h.id = :id
        """)
    Optional<Heat> findByIdDetailed(@Param("id") Long id);
}
