package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.AthleteDtos.AthleteRequest;
import org.demarzo.f2livescoring.dto.AthleteDtos.AthleteResponse;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.AthleteService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/athletes")
@RequiredArgsConstructor
@Tag(name = "Athletes", description = "Athlete directory and speaker bio/PR profiles")
public class AthleteController {

    private final AthleteService athleteService;

    @GetMapping
    @Operation(summary = "List or search athletes")
    public ResponseEntity<List<AthleteResponse>> findAll(@RequestParam(required = false) String q) {
        return ResponseEntity.ok(q != null ? athleteService.search(q) : athleteService.findAll());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get athlete profile by ID")
    public ResponseEntity<AthleteResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(athleteService.findById(id));
    }

    @PostMapping
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Create a new athlete profile")
    public ResponseEntity<AthleteResponse> create(@Valid @RequestBody AthleteRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(athleteService.create(request));
    }

    @PutMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Update an athlete profile")
    public ResponseEntity<AthleteResponse> update(@PathVariable Long id, @Valid @RequestBody AthleteRequest request) {
        return ResponseEntity.ok(athleteService.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete an athlete profile")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        athleteService.delete(id);
        return ResponseEntity.noContent().build();
    }
}
