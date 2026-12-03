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
@Table(name = "custom_registration_field", uniqueConstraints = {
        @UniqueConstraint(name = "uq_custom_field_normalized_key", columnNames = "normalized_field_key")
})
public class CustomRegistrationField {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "field_key", nullable = false, unique = true, length = 100)
    private String fieldKey;

    @Setter(AccessLevel.NONE)
    @Column(name = "normalized_field_key", nullable = false, length = 100)
    private String normalizedFieldKey;

    @Column(nullable = false, length = 200)
    private String label;

    @Enumerated(EnumType.STRING)
    @Column(name = "field_type", nullable = false, length = 32)
    private CustomFieldType fieldType = CustomFieldType.TEXT;

    @Column(nullable = false)
    private boolean required = false;

    @Column(name = "options_json", columnDefinition = "TEXT")
    private String optionsJson;

    @Column(name = "display_order", nullable = false)
    private int displayOrder = 0;

    @Column(nullable = false)
    private boolean active = true;

    public void setFieldKey(String fieldKey) {
        this.fieldKey = fieldKey;
        this.normalizedFieldKey = fieldKey != null ? fieldKey.trim().toLowerCase(Locale.ROOT) : null;
    }

    @PrePersist
    @PreUpdate
    private void syncNormalizedFieldKey() {
        this.normalizedFieldKey = this.fieldKey != null ? this.fieldKey.trim().toLowerCase(Locale.ROOT) : null;
    }
}
