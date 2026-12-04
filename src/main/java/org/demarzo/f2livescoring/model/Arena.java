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
@Table(name = "arena", uniqueConstraints = {
        @UniqueConstraint(columnNames = "name"),
        @UniqueConstraint(name = "uq_arena_normalized_name", columnNames = "normalized_name")
})
public class Arena {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 150)
    private String name;

    @Setter(AccessLevel.NONE)
    @Column(name = "normalized_name", nullable = false, length = 150)
    private String normalizedName;

    @Column(name = "lane_count", nullable = false)
    private int laneCount = 10;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(nullable = false)
    private boolean active = true;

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
