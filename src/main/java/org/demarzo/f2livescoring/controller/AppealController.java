package org.demarzo.f2livescoring.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.AppealDtos.AppealResponse;
import org.demarzo.f2livescoring.dto.AppealDtos.CreateAppealRequest;
import org.demarzo.f2livescoring.dto.AppealDtos.ReviewAppealRequest;
import org.demarzo.f2livescoring.model.AppealStatus;
import org.demarzo.f2livescoring.security.RequireRole;
import org.demarzo.f2livescoring.security.Role;
import org.demarzo.f2livescoring.service.AppealService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/appeals")
@RequiredArgsConstructor
@Tag(name = "Appeals & Protests", description = "Athlete score protests and Head Judge review/resolution")
public class AppealController {

    private final AppealService appealService;

    @GetMapping
    @RequireRole(Role.JUDGE)
    @Operation(summary = "List score appeals (filterable by status or participantId)")
    public ResponseEntity<List<AppealResponse>> findAll(
            @RequestParam(required = false) AppealStatus status,
            @RequestParam(required = false) Long participantId
    ) {
        return ResponseEntity.ok(appealService.findAll(status, participantId));
    }

    @GetMapping("/{id}")
    @RequireRole(Role.JUDGE)
    @Operation(summary = "Get appeal details by ID")
    public ResponseEntity<AppealResponse> findById(@PathVariable Long id) {
        return ResponseEntity.ok(appealService.findById(id));
    }

    @PostMapping
    @Operation(summary = "Submit an appeal on a score (athletes authenticate with confirmationPin; staff can submit directly)")
    public ResponseEntity<AppealResponse> create(@Valid @RequestBody CreateAppealRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(appealService.create(request));
    }

    @PostMapping("/{id}/review")
    @RequireRole(Role.HEAD_JUDGE)
    @Operation(summary = "Review and resolve an appeal (optionally applying atomic score adjustment and audit log)")
    public ResponseEntity<AppealResponse> review(
            @PathVariable Long id,
            @Valid @RequestBody ReviewAppealRequest request
    ) {
        return ResponseEntity.ok(appealService.review(id, request));
    }
}
