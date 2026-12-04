package org.demarzo.f2livescoring.service;

import lombok.RequiredArgsConstructor;
import org.demarzo.f2livescoring.dto.JudgeDtos.JudgeRequest;
import org.demarzo.f2livescoring.dto.JudgeDtos.JudgeResponse;
import org.demarzo.f2livescoring.exception.ConflictException;
import org.demarzo.f2livescoring.exception.ResourceNotFoundException;
import org.demarzo.f2livescoring.model.Judge;
import org.demarzo.f2livescoring.repository.JudgeRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class JudgeService {

    private final JudgeRepository judgeRepository;

    @Transactional(readOnly = true)
    public List<JudgeResponse> findAll(boolean activeOnly) {
        List<Judge> judges = activeOnly
                ? judgeRepository.findAllByActiveTrueOrderBySurnameAscNameAsc()
                : judgeRepository.findAllByOrderBySurnameAscNameAsc();
        return judges.stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public JudgeResponse findById(Long id) {
        return toResponse(getEntity(id));
    }

    @Transactional(readOnly = true)
    public JudgeResponse findByCode(String code) {
        Judge judge = judgeRepository.findByCodeIgnoreCase(code.trim())
                .orElseThrow(() -> new ResourceNotFoundException("Judge not found for code: " + code));
        return toResponse(judge);
    }

    @Transactional
    public JudgeResponse create(JudgeRequest req) {
        String code = (req.code() != null && !req.code().isBlank())
                ? req.code().trim().toUpperCase(Locale.ROOT)
                : generateUniqueCode();
        if (judgeRepository.findByCodeIgnoreCase(code).isPresent()) {
            throw new ConflictException("Judge code already exists: " + code);
        }
        Judge judge = new Judge();
        applyRequest(judge, req, code);
        return toResponse(judgeRepository.saveAndFlush(judge));
    }

    @Transactional
    public JudgeResponse update(Long id, JudgeRequest req) {
        Judge judge = getEntity(id);
        String code = (req.code() != null && !req.code().isBlank())
                ? req.code().trim().toUpperCase(Locale.ROOT)
                : judge.getCode();
        judgeRepository.findByCodeIgnoreCase(code)
                .filter(existing -> !existing.getId().equals(id))
                .ifPresent(existing -> {
                    throw new ConflictException("Judge code already exists: " + code);
                });
        applyRequest(judge, req, code);
        return toResponse(judgeRepository.saveAndFlush(judge));
    }

    @Transactional
    public void delete(Long id) {
        Judge judge = getEntity(id);
        judgeRepository.delete(judge);
    }

    public Judge getEntity(Long id) {
        return judgeRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Judge not found: " + id));
    }

    private String generateUniqueCode() {
        String code;
        do {
            code = "JDG-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(Locale.ROOT);
        } while (judgeRepository.findByCodeIgnoreCase(code).isPresent());
        return code;
    }

    private void applyRequest(Judge judge, JudgeRequest req, String code) {
        judge.setName(req.name().trim());
        judge.setSurname(req.surname().trim());
        judge.setCode(code);
        judge.setHeadJudge(Boolean.TRUE.equals(req.headJudge()));
        judge.setActive(req.active() == null || req.active());
        judge.setNotes(req.notes());
    }

    public JudgeResponse toResponse(Judge judge) {
        return new JudgeResponse(
                judge.getId(),
                judge.getName(),
                judge.getSurname(),
                judge.getFullName(),
                judge.getCode(),
                judge.isHeadJudge(),
                judge.isActive(),
                judge.getNotes()
        );
    }
}
