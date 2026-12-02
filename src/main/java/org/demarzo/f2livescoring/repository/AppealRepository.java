package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.Appeal;
import org.demarzo.f2livescoring.model.AppealStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface AppealRepository extends JpaRepository<Appeal, Long> {
    List<Appeal> findAllByOrderBySubmittedAtDesc();
    List<Appeal> findAllByStatusOrderBySubmittedAtDesc(AppealStatus status);
    List<Appeal> findAllByParticipantIdOrderBySubmittedAtDesc(Long participantId);
    List<Appeal> findAllByScoreIdOrderBySubmittedAtDesc(Long scoreId);
}
