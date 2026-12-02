package org.demarzo.f2livescoring.repository;

import org.demarzo.f2livescoring.model.EventConfig;
import org.springframework.data.jpa.repository.JpaRepository;

public interface EventConfigRepository extends JpaRepository<EventConfig, Long> {
}
