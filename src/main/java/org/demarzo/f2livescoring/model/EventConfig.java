package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.time.LocalDateTime;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "event_config")
public class EventConfig {

    @Id
    private Long id = 1L;

    @Column(nullable = false, length = 200)
    private String name = "F2 Live Competition";

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(length = 255)
    private String location;

    @Column(name = "start_date")
    private LocalDateTime startDate;

    @Column(name = "end_date")
    private LocalDateTime endDate;

    @Column(name = "registration_open", nullable = false)
    private boolean registrationOpen = true;

    @Column(name = "registration_start_date")
    private LocalDateTime registrationStartDate;

    @Column(name = "registration_end_date")
    private LocalDateTime registrationEndDate;

    @Column(name = "waiver_text", columnDefinition = "TEXT")
    private String waiverText;

    @Column(name = "rulebook_url", length = 500)
    private String rulebookUrl;

    @Column(name = "rulebook_text", columnDefinition = "TEXT")
    private String rulebookText;

    @Enumerated(EnumType.STRING)
    @Column(name = "scoring_system", nullable = false, length = 32)
    private ScoringSystem scoringSystem = ScoringSystem.LOW_POINT;

    @Column(name = "high_point_table_json", columnDefinition = "TEXT")
    private String highPointTableJson;

    @Column(name = "high_point_max", nullable = false)
    private Integer highPointMax = 100;

    @Column(name = "high_point_step", nullable = false)
    private Integer highPointStep = 5;

    @Enumerated(EnumType.STRING)
    @Column(name = "tiebreak_strategy", nullable = false, length = 64)
    private TiebreakStrategy tiebreakStrategy = TiebreakStrategy.COUNTBACK_THEN_LAST_WORKOUT;

    @Column(name = "auto_validate_scores", nullable = false)
    private boolean autoValidateScores = true;

    @Column(name = "require_athlete_confirmation", nullable = false)
    private boolean requireAthleteConfirmation = false;

    @Column(name = "leaderboard_frozen", nullable = false)
    private boolean leaderboardFrozen = false;

    @Column(name = "frozen_after_event_number")
    private Integer frozenAfterEventNumber;

    @Column(name = "brand_primary_color", length = 32)
    private String brandPrimaryColor = "#FF5722";

    @Column(name = "brand_secondary_color", length = 32)
    private String brandSecondaryColor = "#111827";

    @Column(name = "logo_url", length = 500)
    private String logoUrl;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();
}
