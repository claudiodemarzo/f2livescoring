package org.demarzo.f2livescoring.model;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.Locale;

@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "movement", uniqueConstraints = {
        @UniqueConstraint(columnNames = "name"),
        @UniqueConstraint(name = "uq_movement_normalized_name", columnNames = "normalized_name")
})
public class Movement {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 150)
    private String name;

    @Setter(AccessLevel.NONE)
    @Column(name = "normalized_name", nullable = false, length = 150)
    private String normalizedName;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private MovementCategory category = MovementCategory.OTHER;

    @Column(name = "standard_description", columnDefinition = "TEXT")
    private String standardDescription;

    @Enumerated(EnumType.STRING)
    @Column(name = "default_unit", nullable = false, length = 32)
    private Unit defaultUnit = Unit.REPS;

    public Movement(String name) {
        setName(name);
    }

    public void setName(String name) {
        this.name = name;
        this.normalizedName = name != null ? name.trim().toLowerCase(Locale.ROOT) : null;
    }

    @PrePersist
    @PreUpdate
    private void syncNormalizedName() {
        this.normalizedName = this.name != null ? this.name.trim().toLowerCase(Locale.ROOT) : null;
    }
}
