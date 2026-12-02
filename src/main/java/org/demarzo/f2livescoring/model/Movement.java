package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "movement", uniqueConstraints = @UniqueConstraint(columnNames = "name"))
public class Movement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 150)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private MovementCategory category = MovementCategory.OTHER;

    @Column(name = "standard_description", columnDefinition = "TEXT")
    private String standardDescription;

    @Enumerated(EnumType.STRING)
    @Column(name = "default_unit", nullable = false, length = 32)
    private Unit defaultUnit = Unit.REPS;

    public Movement(String name) {
        this.name = name;
    }
}
