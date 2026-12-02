package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.HeatLane;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface HeatLaneRepository extends JpaRepository<HeatLane, Long> {
    Optional<HeatLane> findByHeatIdAndLaneNumber(Long heatId, int laneNumber);
    List<HeatLane> findAllByParticipantIdOrderByHeatScheduledStartTimeAsc(Long participantId);
    List<HeatLane> findAllByJudgeIdOrderByHeatScheduledStartTimeAsc(Long judgeId);
    List<HeatLane> findAllByHeatIdOrderByLaneNumberAsc(Long heatId);
}
