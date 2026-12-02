package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.WorkoutBlock;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface WorkoutBlockRepository extends JpaRepository<WorkoutBlock, Long> {
    List<WorkoutBlock> findAllByWorkoutIdOrderByOrderIndexAsc(Long workoutId);
    List<WorkoutBlock> findAllByWorkoutIdAndScoredTrueOrderByOrderIndexAsc(Long workoutId);
}
