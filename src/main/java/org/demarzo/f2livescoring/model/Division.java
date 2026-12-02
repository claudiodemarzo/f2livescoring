package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "division", uniqueConstraints = @UniqueConstraint(columnNames = "name"))
public class Division {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 150)
    private String name;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(name = "team_size", nullable = false)
    private int teamSize = 1;

    @Enumerated(EnumType.STRING)
    @Column(name = "gender_rule", nullable = false, length = 32)
    private GenderRule genderRule = GenderRule.ANY;

    @Column(name = "min_age")
    private Integer minAge;

    @Column(name = "max_age")
    private Integer maxAge;

    @Column(name = "max_participants")
    private Integer maxParticipants;

    @Enumerated(EnumType.STRING)
    @Column(name = "scoring_system_override", length = 32)
    private ScoringSystem scoringSystemOverride;

    @Column(name = "display_order", nullable = false)
    private int displayOrder = 0;

    @Column(nullable = false)
    private boolean active = true;

    public Division(String name) {
        this.name = name;
    }
}
