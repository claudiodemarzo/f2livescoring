package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.EventConfigDtos.*;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.EventConfigService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/event-config")
@RequiredArgsConstructor
@Tag(name = "Event Configuration", description = "Global event metadata, branding, scoring rules, leaderboard freeze, and custom registration fields")
public class EventConfigController {

    private final EventConfigService eventConfigService;

    @GetMapping
    @Operation(summary = "Get event configuration and branding")
    public ResponseEntity<EventConfigResponse> getConfig() {
        return ResponseEntity.ok(eventConfigService.getConfig());
    }

    @PutMapping
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Update event configuration, scoring rules, and branding")
    public ResponseEntity<EventConfigResponse> updateConfig(@Valid @RequestBody UpdateEventConfigRequest request) {
        return ResponseEntity.ok(eventConfigService.updateConfig(request));
    }

    @PostMapping("/leaderboard-freeze")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Freeze or unfreeze the public leaderboard (e.g. before finals or podium ceremony)")
    public ResponseEntity<EventConfigResponse> setLeaderboardFreeze(@Valid @RequestBody LeaderboardFreezeRequest request) {
        return ResponseEntity.ok(eventConfigService.setLeaderboardFreeze(request));
    }

    @GetMapping("/custom-fields")
    @Operation(summary = "List configurable registration form fields")
    public ResponseEntity<List<CustomFieldResponse>> getCustomFields(
            @RequestParam(defaultValue = "true") boolean activeOnly
    ) {
        return ResponseEntity.ok(eventConfigService.getCustomFields(activeOnly));
    }

    @PostMapping("/custom-fields")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Create a custom registration field")
    public ResponseEntity<CustomFieldResponse> createCustomField(@Valid @RequestBody CustomFieldRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(eventConfigService.createCustomField(request));
    }

    @PutMapping("/custom-fields/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Update a custom registration field")
    public ResponseEntity<CustomFieldResponse> updateCustomField(
            @PathVariable Long id,
            @Valid @RequestBody CustomFieldRequest request
    ) {
        return ResponseEntity.ok(eventConfigService.updateCustomField(id, request));
    }

    @DeleteMapping("/custom-fields/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete a custom registration field")
    public ResponseEntity<Void> deleteCustomField(@PathVariable Long id) {
        eventConfigService.deleteCustomField(id);
        return ResponseEntity.noContent().build();
    }
}
