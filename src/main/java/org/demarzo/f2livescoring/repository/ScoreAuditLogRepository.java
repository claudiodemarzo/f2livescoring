package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.ScoreAuditLog;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface ScoreAuditLogRepository extends JpaRepository<ScoreAuditLog, Long> {
    List<ScoreAuditLog> findAllByScoreIdOrderByCreatedAtDesc(Long scoreId);
    List<ScoreAuditLog> findAllByScoreIdOrderByCreatedAtDescIdDesc(Long scoreId);
}
