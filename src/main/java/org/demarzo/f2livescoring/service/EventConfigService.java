package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.EventConfigDtos.*;
import org.demarzo.f2livescoring.exception.BadRequestException;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.CustomFieldType;
import org.demarzo.f2livescoring.model.CustomRegistrationField;
import org.demarzo.f2livescoring.model.EventConfig;
import org.demarzo.f2livescoring.repository.CustomRegistrationFieldRepository;
import org.demarzo.f2livescoring.repository.EventConfigRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class EventConfigService {

    private static final long SINGLETON_ID = 1L;

    private final EventConfigRepository eventConfigRepository;
    private final CustomRegistrationFieldRepository customFieldRepository;
    private final JsonHelper jsonHelper;

    @Transactional
    public EventConfig getOrCreateEntity() {
        return eventConfigRepository.findById(SINGLETON_ID)
                .orElseGet(() -> {
                    EventConfig config = new EventConfig();
                    config.setId(SINGLETON_ID);
                    config.setUpdatedAt(Instant.now());
                    return eventConfigRepository.save(config);
                });
    }

    @Transactional(readOnly = true)
    public EventConfigResponse getConfig() {
        return toResponse(eventConfigRepository.findById(SINGLETON_ID).orElseGet(EventConfig::new));
    }

    @Transactional
    public EventConfigResponse updateConfig(UpdateEventConfigRequest req) {
        if (req.startDate() != null && req.endDate() != null && req.startDate().isAfter(req.endDate())) {
            throw new BadRequestException("startDate cannot be after endDate");
        }
        if (req.registrationStartDate() != null && req.registrationEndDate() != null
                && req.registrationStartDate().isAfter(req.registrationEndDate())) {
            throw new BadRequestException("registrationStartDate cannot be after registrationEndDate");
        }
        EventConfig config = getOrCreateEntity();
        config.setName(req.name().trim());
        config.setDescription(req.description());
        config.setLocation(req.location());
        config.setStartDate(req.startDate());
        config.setEndDate(req.endDate());
        if (req.registrationOpen() != null) {
            config.setRegistrationOpen(req.registrationOpen());
        }
        config.setRegistrationStartDate(req.registrationStartDate());
        config.setRegistrationEndDate(req.registrationEndDate());
        config.setWaiverText(req.waiverText());
        config.setRulebookUrl(req.rulebookUrl());
        config.setRulebookText(req.rulebookText());
        if (req.scoringSystem() != null) {
            config.setScoringSystem(req.scoringSystem());
        }
        if (req.highPointTable() != null) {
            if (req.highPointTable().stream().anyMatch(v -> v == null || v < 0)) {
                throw new BadRequestException("highPointTable must not contain null or negative values");
            }
            config.setHighPointTableJson(req.highPointTable().isEmpty() ? null : jsonHelper.toJson(req.highPointTable()));
        }
        if (req.highPointMax() != null) {
            config.setHighPointMax(req.highPointMax());
        }
        if (req.highPointStep() != null) {
            config.setHighPointStep(req.highPointStep());
        }
        if (req.tiebreakStrategy() != null) {
            config.setTiebreakStrategy(req.tiebreakStrategy());
        }
        if (req.autoValidateScores() != null) {
            config.setAutoValidateScores(req.autoValidateScores());
        }
        if (req.requireAthleteConfirmation() != null) {
            config.setRequireAthleteConfirmation(req.requireAthleteConfirmation());
        }
        if (req.brandPrimaryColor() != null) {
            config.setBrandPrimaryColor(req.brandPrimaryColor());
        }
        if (req.brandSecondaryColor() != null) {
            config.setBrandSecondaryColor(req.brandSecondaryColor());
        }
        config.setLogoUrl(req.logoUrl());
        config.setUpdatedAt(Instant.now());
        return toResponse(eventConfigRepository.save(config));
    }

    @Transactional
    public EventConfigResponse setLeaderboardFreeze(LeaderboardFreezeRequest req) {
        EventConfig config = getOrCreateEntity();
        config.setLeaderboardFrozen(Boolean.TRUE.equals(req.frozen()));
        config.setFrozenAfterEventNumber(Boolean.TRUE.equals(req.frozen()) ? req.frozenAfterEventNumber() : null);
        config.setUpdatedAt(Instant.now());
        return toResponse(eventConfigRepository.save(config));
    }

    @Transactional(readOnly = true)
    public List<CustomFieldResponse> getCustomFields(boolean activeOnly) {
        List<CustomRegistrationField> fields = activeOnly
                ? customFieldRepository.findAllByActiveTrueOrderByDisplayOrderAscIdAsc()
                : customFieldRepository.findAllByOrderByDisplayOrderAscIdAsc();
        return fields.stream().map(this::toFieldResponse).toList();
    }

    @Transactional(readOnly = true)
    public List<CustomRegistrationField> getActiveCustomFieldEntities() {
        return customFieldRepository.findAllByActiveTrueOrderByDisplayOrderAscIdAsc();
    }

    @Transactional
    public CustomFieldResponse createCustomField(CustomFieldRequest req) {
        String key = req.fieldKey().trim();
        if (customFieldRepository.findByFieldKeyIgnoreCase(key).isPresent()) {
            throw new ConflictException("Custom field key already exists: " + key);
        }
        CustomRegistrationField field = new CustomRegistrationField();
        applyField(field, req);
        return toFieldResponse(customFieldRepository.saveAndFlush(field));
    }

    @Transactional
    public CustomFieldResponse updateCustomField(Long id, CustomFieldRequest req) {
        CustomRegistrationField field = customFieldRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Custom registration field not found: " + id));
        String key = req.fieldKey().trim();
        customFieldRepository.findByFieldKeyIgnoreCase(key)
                .filter(existing -> !existing.getId().equals(id))
                .ifPresent(existing -> {
                    throw new ConflictException("Custom field key already exists: " + key);
                });
        applyField(field, req);
        return toFieldResponse(customFieldRepository.saveAndFlush(field));
    }

    @Transactional
    public void deleteCustomField(Long id) {
        if (!customFieldRepository.existsById(id)) {
            throw new ResourceNotFoundException("Custom registration field not found: " + id);
        }
        customFieldRepository.deleteById(id);
    }

    private void applyField(CustomRegistrationField field, CustomFieldRequest req) {
        List<String> sanitizedOptions = null;
        if (req.options() != null) {
            sanitizedOptions = req.options().stream()
                    .map(o -> o != null ? o.trim() : "")
                    .filter(o -> !o.isEmpty())
                    .toList();
        }
        if (req.fieldType() == CustomFieldType.SELECT
                && (sanitizedOptions == null || sanitizedOptions.isEmpty())) {
            throw new BadRequestException("SELECT custom registration fields must define at least one non-blank option");
        }
        field.setFieldKey(req.fieldKey().trim());
        field.setLabel(req.label().trim());
        field.setFieldType(req.fieldType());
        field.setRequired(Boolean.TRUE.equals(req.required()));
        field.setOptionsJson(sanitizedOptions != null ? jsonHelper.toJson(sanitizedOptions) : null);
        field.setDisplayOrder(req.displayOrder() != null ? req.displayOrder() : 0);
        field.setActive(req.active() == null || req.active());
    }

    public EventConfigResponse toResponse(EventConfig config) {
        return new EventConfigResponse(
                config.getId(),
                config.getName(),
                config.getDescription(),
                config.getLocation(),
                config.getStartDate(),
                config.getEndDate(),
                config.isRegistrationOpen(),
                config.getRegistrationStartDate(),
                config.getRegistrationEndDate(),
                config.getWaiverText(),
                config.getRulebookUrl(),
                config.getRulebookText(),
                config.getScoringSystem(),
                jsonHelper.toIntegerList(config.getHighPointTableJson()),
                config.getHighPointMax(),
                config.getHighPointStep(),
                config.getTiebreakStrategy(),
                config.isAutoValidateScores(),
                config.isRequireAthleteConfirmation(),
                config.isLeaderboardFrozen(),
                config.getFrozenAfterEventNumber(),
                config.getBrandPrimaryColor(),
                config.getBrandSecondaryColor(),
                config.getLogoUrl(),
                config.getUpdatedAt()
        );
    }

    private CustomFieldResponse toFieldResponse(CustomRegistrationField field) {
        return new CustomFieldResponse(
                field.getId(),
                field.getFieldKey(),
                field.getLabel(),
                field.getFieldType(),
                field.isRequired(),
                jsonHelper.toStringList(field.getOptionsJson()),
                field.getDisplayOrder(),
                field.isActive()
        );
    }
}
