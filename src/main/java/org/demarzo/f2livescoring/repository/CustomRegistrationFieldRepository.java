package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.CustomRegistrationField;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface CustomRegistrationFieldRepository extends JpaRepository<CustomRegistrationField, Long> {
    List<CustomRegistrationField> findAllByOrderByDisplayOrderAscIdAsc();
    List<CustomRegistrationField> findAllByActiveTrueOrderByDisplayOrderAscIdAsc();
    Optional<CustomRegistrationField> findByFieldKeyIgnoreCase(String fieldKey);
}
