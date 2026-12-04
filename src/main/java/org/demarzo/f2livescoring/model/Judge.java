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
@Table(name = "judge", uniqueConstraints = {
        @UniqueConstraint(columnNames = "code"),
        @UniqueConstraint(name = "uq_judge_normalized_code", columnNames = "normalized_code")
})
public class Judge {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 120)
    private String name;

    @Column(nullable = false, length = 120)
    private String surname;

    @Column(nullable = false, length = 64)
    private String code;

    @Setter(AccessLevel.NONE)
    @Column(name = "normalized_code", nullable = false, length = 64)
    private String normalizedCode;

    @Column(name = "head_judge", nullable = false)
    private boolean headJudge = false;

    @Column(nullable = false)
    private boolean active = true;

    @Column(columnDefinition = "TEXT")
    private String notes;

    public String getFullName() {
        return name + " " + surname;
    }

    public void setCode(String code) {
        this.code = code;
        this.normalizedCode = code != null ? code.trim().toLowerCase(Locale.ROOT) : null;
    }

    @PrePersist
    @PreUpdate
    private void syncNormalizedCode() {
        this.normalizedCode = this.code != null ? this.code.trim().toLowerCase(Locale.ROOT) : null;
    }
}
