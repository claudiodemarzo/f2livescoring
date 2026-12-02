package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "score_audit_log")
public class ScoreAuditLog {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "score_id", nullable = false)
    private Score score;

    @Column(nullable = false, length = 64)
    private String action;

    @Column(nullable = false, length = 150)
    private String actor;

    @Column(name = "actor_role", nullable = false, length = 32)
    private String actorRole;

    @Column(name = "previous_snapshot_json", columnDefinition = "TEXT")
    private String previousSnapshotJson;

    @Column(name = "new_snapshot_json", columnDefinition = "TEXT")
    private String newSnapshotJson;

    @Column(columnDefinition = "TEXT")
    private String reason;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();
}
