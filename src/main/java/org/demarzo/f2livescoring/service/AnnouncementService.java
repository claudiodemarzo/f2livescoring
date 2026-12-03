package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.AnnouncementDtos.AnnouncementRequest;
import org.demarzo.f2livescoring.dto.AnnouncementDtos.AnnouncementResponse;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Announcement;
import org.demarzo.f2livescoring.model.AnnouncementPriority;
import org.demarzo.f2livescoring.model.Division;
import org.demarzo.f2livescoring.repository.AnnouncementRepository;
import org.demarzo.f2livescoring.repository.DivisionRepository;
import org.demarzo.f2livescoring.security.AuthContext;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class AnnouncementService {

    private final AnnouncementRepository announcementRepository;
    private final DivisionRepository divisionRepository;
    private final SimpMessagingTemplate messagingTemplate;

    @Transactional(readOnly = true)
    public List<AnnouncementResponse> findAll(Long divisionId) {
        List<Announcement> list = divisionId != null
                ? announcementRepository.findAllVisibleForDivision(divisionId)
                : announcementRepository.findAllByOrderByPinnedDescCreatedAtDesc();
        return list.stream().map(this::toResponse).toList();
    }

    @Transactional
    public AnnouncementResponse create(AnnouncementRequest req) {
        Announcement a = new Announcement();
        applyRequest(a, req);
        a.setCreatedBy(AuthContext.current().actor());
        a.setCreatedAt(Instant.now());
        AnnouncementResponse response = toResponse(announcementRepository.saveAndFlush(a));
        sendAfterCommit("/topic/announcements", response);
        return response;
    }

    @Transactional
    public AnnouncementResponse update(Long id, AnnouncementRequest req) {
        Announcement a = announcementRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Announcement not found: " + id));
        applyRequest(a, req);
        AnnouncementResponse response = toResponse(announcementRepository.saveAndFlush(a));
        sendAfterCommit("/topic/announcements", response);
        return response;
    }

    private void sendAfterCommit(String destination, Object payload) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    messagingTemplate.convertAndSend(destination, payload);
                }
            });
        } else {
            messagingTemplate.convertAndSend(destination, payload);
        }
    }

    @Transactional
    public void delete(Long id) {
        if (!announcementRepository.existsById(id)) {
            throw new ResourceNotFoundException("Announcement not found: " + id);
        }
        announcementRepository.deleteById(id);
    }

    private void applyRequest(Announcement a, AnnouncementRequest req) {
        a.setTitle(req.title().trim());
        a.setMessage(req.message().trim());
        a.setPriority(req.priority() != null ? req.priority() : AnnouncementPriority.INFO);
        a.setPinned(Boolean.TRUE.equals(req.pinned()));
        if (req.targetDivisionId() != null) {
            Division div = divisionRepository.findById(req.targetDivisionId())
                    .orElseThrow(() -> new ResourceNotFoundException("Division not found: " + req.targetDivisionId()));
            a.setTargetDivision(div);
        } else {
            a.setTargetDivision(null);
        }
    }

    private AnnouncementResponse toResponse(Announcement a) {
        return new AnnouncementResponse(
                a.getId(),
                a.getTitle(),
                a.getMessage(),
                a.getPriority(),
                a.getTargetDivision() != null ? a.getTargetDivision().getId() : null,
                a.getTargetDivision() != null ? a.getTargetDivision().getName() : null,
                a.isPinned(),
                a.getCreatedBy(),
                a.getCreatedAt()
        );
    }
}
