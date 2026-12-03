package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.JudgeNote;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface JudgeNoteRepository extends JpaRepository<JudgeNote, Long> {
    List<JudgeNote> findAllByOrderByPinnedDescCreatedAtDesc();
    List<JudgeNote> findAllByWorkoutIdOrderByPinnedDescCreatedAtDesc(Long workoutId);
    List<JudgeNote> findAllByHeatIdOrderByPinnedDescCreatedAtDesc(Long heatId);

    @Query("""
        select n from JudgeNote n
        left join n.workout w
        left join n.heat h
        left join h.workout hw
        where w.id = :workoutId or hw.id = :workoutId
        order by n.pinned desc, n.createdAt desc
        """)
    List<JudgeNote> findAllByWorkoutOrHeatWorkoutOrderByPinnedDescCreatedAtDesc(@Param("workoutId") Long workoutId);
}
