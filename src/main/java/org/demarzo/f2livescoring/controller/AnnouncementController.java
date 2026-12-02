package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.AnnouncementDtos.AnnouncementRequest;
import org.demarzo.f2livescoring.dto.AnnouncementDtos.AnnouncementResponse;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.AnnouncementService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/announcements")
@RequiredArgsConstructor
@Tag(name = "Announcements", description = "Real-time event announcements pushed to athletes and spectators via WebSocket")
public class AnnouncementController {

    private final AnnouncementService announcementService;

    @GetMapping
    @Operation(summary = "List event announcements (optionally filtered for a specific division)")
    public ResponseEntity<List<AnnouncementResponse>> findAll(@RequestParam(required = false) Long divisionId) {
        return ResponseEntity.ok(announcementService.findAll(divisionId));
    }

    @PostMapping
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Publish a new real-time announcement")
    public ResponseEntity<AnnouncementResponse> create(@Valid @RequestBody AnnouncementRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(announcementService.create(request));
    }

    @PutMapping("/{id}")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Update an announcement")
    public ResponseEntity<AnnouncementResponse> update(
            @PathVariable Long id,
            @Valid @RequestBody AnnouncementRequest request
    ) {
        return ResponseEntity.ok(announcementService.update(id, request));
    }

    @DeleteMapping("/{id}")
    @RequireRole(Role.ADMIN)
    @Operation(summary = "Delete an announcement")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        announcementService.delete(id);
        return ResponseEntity.noContent().build();
    }
}
