package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.Workout;
import org.demarzo.f2livescoring.model.WorkoutStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface WorkoutRepository extends JpaRepository<Workout, Long> {
    List<Workout> findAllByOrderByDivisionIdAscEventNumberAsc();
    List<Workout> findAllByDivisionIdOrderByEventNumberAsc(Long divisionId);
    List<Workout> findAllByDivisionIdAndStatusOrderByEventNumberAsc(Long divisionId, WorkoutStatus status);
    boolean existsByDivisionIdAndEventNumber(Long divisionId, Integer eventNumber);
    boolean existsByDivisionIdAndEventNumberAndIdNot(Long divisionId, Integer eventNumber, Long id);

    @Query("select distinct w from Workout w left join fetch w.blocks b where w.id = :id")
    Optional<Workout> findByIdWithBlocks(@Param("id") Long id);
}
