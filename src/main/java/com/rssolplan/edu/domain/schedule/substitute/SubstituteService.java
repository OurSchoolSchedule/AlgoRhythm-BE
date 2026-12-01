package com.rssolplan.edu.domain.schedule.substitute;

import com.rssolplan.edu.domain.notification.Notification;
import com.rssolplan.edu.domain.notification.NotificationRepository;
import com.rssolplan.edu.domain.schedule.generation.TimetableRepository;
import com.rssolplan.edu.domain.schedule.generation.entity.Timetable;
import com.rssolplan.edu.domain.schedule.operations.*;
import com.rssolplan.edu.domain.schedule.operations.LegacyApprovalGuard.Target;
import com.rssolplan.edu.domain.schedule.substitute.dto.*;
import com.rssolplan.edu.domain.schedule.substitute.entity.SubstituteRequest;
import com.rssolplan.edu.domain.schedule.substitute.entity.SubstituteRequest.SubstituteStatus;
import com.rssolplan.edu.domain.schedule.substitute.entity.SubstituteResponse;
import com.rssolplan.edu.domain.school.School;
import com.rssolplan.edu.domain.school.SchoolRepository;
import com.rssolplan.edu.domain.school.SchoolUser;
import com.rssolplan.edu.domain.school.SchoolUserRepository;
import com.rssolplan.edu.domain.user.User;
import com.rssolplan.edu.domain.user.UserRepository;
import com.rssolplan.edu.global.exception.BadRequestException;
import com.rssolplan.edu.global.exception.ForbiddenException;
import org.springframework.jdbc.core.JdbcTemplate;
import com.rssolplan.edu.global.exception.NotFoundException;
import com.rssolplan.edu.global.security.AuthorizationService;

import lombok.RequiredArgsConstructor;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class SubstituteService {

    private final SubstituteRequestRepository requestRepo;
    private final SubstituteResponseRepository responseRepo;
    private final TimetableRepository timetableRepo;
    private final SchoolRepository schoolRepo;
    private final ScheduleAccess access;
    private final SchoolUserRepository schoolUserRepo;
    private final NotificationRepository notificationRepo;
    private final UserRepository userRepository;
    private final AuthorizationService authService;
    private final LegacyApprovalGuard guard;
    private final ChangeService approvals;
    private final DatedLessons dated;
    private final CoverHistory coverHistory;
    private final JdbcTemplate db;

    // 교감/교장: 보결 요청 생성
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public SubstituteRequestDetail create(Long adminUserId, SubstituteCreateRequest req) {
        Long schoolId = guard.lockMember(adminUserId, true);
        User requester = userRepository.findById(adminUserId)
                .orElseThrow(() -> new NotFoundException("요청자 유저를 찾을 수 없습니다."));

        SchoolUser admin = authService.getSchoolUserOrThrow(adminUserId, schoolId);

        if (admin.getPosition() != SchoolUser.Position.ADMIN) {
            throw new ForbiddenException("보결 요청 생성 권한이 없습니다. 관리자(교감/교장)만 가능합니다.");
        }

        School school = schoolRepo.findById(schoolId)
                .orElseThrow(() -> new NotFoundException("학교를 찾을 수 없습니다."));

        if (!req.isTargetValid()) throw new BadRequestException("보결 모집할 수업을 하나 선택하세요.");
        SubstituteRequest request = SubstituteRequest.builder()
                .school(school).owner(admin).substituteDate(req.substituteDate())
                .status(SubstituteStatus.OPEN).note(req.note()).build();

        List<Long> candidates;
        if (req.datedLessonId() != null) {
            access.schoolOfTerm(adminUserId, req.termId(), true);
            request.setDatedTermId(req.termId());
            request.setDatedLessonId(req.datedLessonId());
            request.setExpectedLessonRev(req.expectedLessonRev());
            var lesson = boundLesson(request);
            if (requestRepo.existsByDatedLessonIdAndExpectedLessonRevAndStatus(lesson.id(), lesson.rev(), SubstituteStatus.OPEN))
                throw new ScheduleConflict("DUPLICATE_REQUEST", lesson.rev(), "이 날짜 수업은 이미 보결을 모집하고 있습니다.");
            request.setDatedPeriodNumber(db.queryForObject("select period_number from period_setting where id=?",
                    Integer.class, lesson.actual().periodId()));
            candidates = dated.candidates(schoolId, lesson, ChangeService.Kind.SUBSTITUTE, lesson.date());
        } else {
            Timetable timetable = timetableRepo.findById(req.timetableId())
                    .orElseThrow(() -> new NotFoundException("시간표를 찾을 수 없습니다."));
            if (!timetable.getSchool().getId().equals(schoolId))
                throw new ForbiddenException("해당 학교의 시간표가 아닙니다.");
            request.setTimetable(timetable);
            candidates = guard.coverCandidates(new Target(timetable, req.substituteDate()), null);
        }
        if (candidates.isEmpty()) throw new ScheduleConflict("SLOT_CONFLICT", null, "이 교시에 보결이 가능한 교사가 없습니다.");
        request.setReceiverUserIds(candidates.stream().map(String::valueOf).collect(Collectors.joining(",")));
        request = requestRepo.save(request);
        if (request.getTimetable() != null)
            guard.capture("COVER", request.getId(), new Target(request.getTimetable(), request.getSubstituteDate()));

        String msg = String.format("%s(%s %d교시) %s 보결 교사를 요청합니다.",
                school.getName(), request.weekday(), request.periodNumber(), req.substituteDate());

        for (long candidate : candidates) {
            notificationRepo.save(Notification.builder()
                    .userId(access.recipientUserId(schoolId, candidate))
                    .school(school)
                    .category(Notification.Category.SUBSTITUTE)
                    .targetType(Notification.TargetType.SUBSTITUTE_REQUEST)
                    .targetId(request.getId())
                    .substituteRequestId(request.getId())
                    .type(Notification.Type.SUBSTITUTE_REQUEST_INVITE)
                    .message(msg)
                    .requester(requester)
                    .build());
        }

        return SubstituteRequestDetail.from(request);
    }

    // 교사: 보결 요청 수락/거절
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public SubstituteResponseDetail respond(
            Long teacherUserId, Long requestId, SubstituteRespondRequest req) {
        guard.lockMember(teacherUserId, false);
        User requester = userRepository.findById(teacherUserId)
                .orElseThrow(() -> new NotFoundException("요청자 유저를 찾을 수 없습니다."));

        Long schoolId = authService.getActiveSchoolIdOrThrow(teacherUserId);
        SchoolUser candidate = authService.getSchoolUserOrThrow(teacherUserId, schoolId);

        SubstituteRequest request = requestRepo.findById(requestId)
                .orElseThrow(() -> new NotFoundException("보결 요청을 찾을 수 없습니다."));

        if (!request.getSchool().getId().equals(schoolId)) {
            throw new ForbiddenException("해당 학교의 보결 요청이 아닙니다.");
        }

        long teachingId = access.teachingId(candidate);
        if (candidate.getPosition() != SchoolUser.Position.TEACHER
                || access.recipientUserId(schoolId, teachingId) != teacherUserId.longValue()
                || !invited(request, candidate, teachingId)) {
            throw new ForbiddenException("해당 보결 요청에 응답할 권한이 없습니다.");
        }

        if (request.getStatus() != SubstituteStatus.OPEN) {
            throw new IllegalStateException("이미 종료된 요청입니다.");
        }
        if (responseRepo.existsBySubstituteRequest_IdAndCandidate_IdIn(requestId, List.of(candidate.getId(), teachingId))) {
            throw new IllegalStateException("이미 응답한 요청입니다.");
        }

        SubstituteResponse.WorkerAction workerAction = parseTeacherAction(req.action());

        if (workerAction == SubstituteResponse.WorkerAction.ACCEPT) requireAvailable(request, teachingId);

        SubstituteResponse response = SubstituteResponse.builder()
                .substituteRequest(request)
                .candidate(schoolUserRepo.getReferenceById(teachingId))
                .workerAction(workerAction)
                .managerApproval(SubstituteResponse.ManagerApproval.PENDING)
                .build();
        response = responseRepo.save(response);
        db.update("""
                update notifications set substitute_response_id=? where school_id=? and user_id=?
                and substitute_request_id=? and type='SUBSTITUTE_REQUEST_INVITE'
                """, response.getId(), schoolId, teacherUserId, requestId);

        String msg = String.format("%s 교사가 보결 요청에 %s했습니다.",
                candidate.getSchoolDisplayName(),
                workerAction == SubstituteResponse.WorkerAction.ACCEPT ? "수락" : "거절");

        notificationRepo.save(Notification.builder()
                .userId(request.getOwner().getUser().getId())
                .school(request.getSchool())
                .category(Notification.Category.SUBSTITUTE)
                .targetType(Notification.TargetType.SUBSTITUTE_RESPONSE)
                .targetId(response.getId())
                .substituteRequestId(request.getId())
                .substituteResponseId(response.getId())
                .type(Notification.Type.SUBSTITUTE_NOTIFY_ADMIN)
                .message(msg)
                .requester(requester)
                .build());

        return SubstituteResponseDetail.from(response);
    }

    // 교감/교장: 교사 응답 최종 승인/거절
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public SubstituteApprovalDetail approve(
            Long adminUserId, Long responseId, SubstituteApprovalRequest req) {
        return approve(adminUserId, responseId, req, null);
    }

    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public SubstituteApprovalDetail approve(
            Long adminUserId, Long responseId, SubstituteApprovalRequest req, UUID key) {
        long school = guard.lockMember(adminUserId, true);
        String ref = "legacy-cover/" + responseId + "/" + req.action();
        var previous =
                approvals.replay(school, adminUserId, key, ref, SubstituteApprovalDetail.class);
        if (previous != null) return previous;
        User requester = userRepository.findById(adminUserId)
                .orElseThrow(() -> new NotFoundException("요청자 유저를 찾을 수 없습니다."));

        SubstituteResponse response = responseRepo.findById(responseId)
                .orElseThrow(() -> new NotFoundException("교사 응답 데이터를 찾을 수 없습니다."));

        SubstituteRequest request = response.getSubstituteRequest();

        if (!request.getSchool().getId().equals(school)
                || !request.getOwner().getUser().getId().equals(adminUserId)) {
            throw new ForbiddenException("승인 권한이 없습니다.");
        }

        if (request.getStatus() != SubstituteStatus.OPEN) {
            throw new IllegalStateException("이미 종료된 요청입니다.");
        }
        if (response.getManagerApproval() != SubstituteResponse.ManagerApproval.PENDING) {
            throw new IllegalStateException("이미 처리된 응답입니다.");
        }

        // APPROVE/REJECT 외 값(오타 포함)이 묵시적으로 거절 처리되는 것을 방지한다.
        if (req.action() == null) {
            throw new IllegalArgumentException("action이 필요합니다. (APPROVE 또는 REJECT)");
        }
        boolean approved =
                switch (req.action().trim().toUpperCase(Locale.ROOT)) {
                    case "APPROVE", "APPROVED" -> true;
                    case "REJECT", "REJECTED" -> false;
                    default ->
                            throw new IllegalArgumentException(
                                    "유효하지 않은 action입니다. APPROVE 또는 REJECT를 사용하세요.");
                };

        if (approved && response.getWorkerAction() != SubstituteResponse.WorkerAction.ACCEPT) {
            throw new IllegalStateException("교사가 수락한 응답만 승인할 수 있습니다.");
        }

        long teachingId = access.teachingId(response.getCandidate());
        if (approved) requireAvailable(request, teachingId);
        List<?> edits = List.of();
        if (approved) {
            edits = request.getDatedLessonId() != null
                    ? dated.apply(school, request.getDatedTermId(), request.getDatedLessonId(),
                                  request.getExpectedLessonRev(), null, null, teachingId)
                    : guard.approve(school, "COVER", request.getId(), teachingId,
                                  new Target(request.getTimetable(), request.getSubstituteDate()));
        }
        response.setManagerApproval(approved
                ? SubstituteResponse.ManagerApproval.APPROVED
                : SubstituteResponse.ManagerApproval.REJECTED);
        responseRepo.save(response);

        if (approved) {
            request.setStatus(SubstituteStatus.FILLED);
            requestRepo.save(request);
        }

        String msg = approved
                ? "교감/교장이 보결 요청을 승인했습니다."
                : "교감/교장이 보결 요청을 거절했습니다.";

        notificationRepo.save(Notification.builder()
                .userId(access.recipientUserId(school, teachingId))
                .school(request.getSchool())
                .category(Notification.Category.SUBSTITUTE)
                .targetType(Notification.TargetType.SUBSTITUTE_RESPONSE)
                .targetId(response.getId())
                .substituteRequestId(request.getId())
                .type(approved
                        ? Notification.Type.SUBSTITUTE_ADMIN_APPROVED_TEACHER
                        : Notification.Type.SUBSTITUTE_ADMIN_REJECTED_TEACHER)
                .message(msg)
                .requester(requester)
                .build());

        var result = SubstituteApprovalDetail.from(request, response);
        approvals.record(school, adminUserId, key, ref, result, edits);
        return result;
    }

    // 교사: 현재 학교 보결 요청 목록 조회
    @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public SubstituteRequestDetail withdraw(long user, long requestId) {
        long school = guard.lockMember(user, true);
        var request = requestRepo.findById(requestId).orElseThrow(() -> new NotFoundException("보결 모집을 찾을 수 없습니다."));
        if (!request.getSchool().getId().equals(school) || !request.getOwner().getUser().getId().equals(user))
            throw new ForbiddenException("모집을 시작한 관리자만 마감할 수 있습니다.");
        if (request.getDatedLessonId() == null) throw new BadRequestException("게시 수업 모집을 선택하세요.");
        if (request.getStatus() == SubstituteStatus.CANCELLED) return SubstituteRequestDetail.from(request);
        if (request.getStatus() != SubstituteStatus.OPEN)
            throw new ScheduleConflict("STALE_REQUEST", null, "이미 마감된 모집입니다.");
        request.setStatus(SubstituteStatus.CANCELLED);
        return SubstituteRequestDetail.from(request);
    }

    @Transactional(readOnly = true)
    public List<SubstituteRequestDetail> getRequests(Long userId, String status) {
        Long schoolId = authService.getActiveSchoolIdOrThrow(userId);
        SubstituteStatus substituteStatus = parseStatus(status);
        var member = access.member(userId, false);
        boolean admin = member.getPosition() == SchoolUser.Position.ADMIN;
        long teachingId = access.teachingId(member);
        if (!admin && access.recipientUserId(schoolId, teachingId) != userId.longValue()) return List.of();
        var visible = requestRepo.findBySchool_IdAndStatus(schoolId, substituteStatus).stream()
                .filter(request -> admin || invited(request, member, teachingId))
                .toList();
        if (visible.isEmpty()) return List.of();
        var visibleResponses = responseRepo.findBySubstituteRequest_IdIn(visible.stream().map(SubstituteRequest::getId).toList())
                .stream().filter(r -> admin ? r.getSubstituteRequest().getOwner().getId().equals(member.getId())
                        : r.getCandidate().getId().equals(teachingId) || r.getCandidate().getId().equals(member.getId()))
                .toList();
        Map<Long, CoverHistory.Counts> counts = admin && substituteStatus == SubstituteStatus.OPEN && !visibleResponses.isEmpty()
                ? coverHistory.publicApplicants(schoolId, member.getId()) : Map.of();
        var responses = visibleResponses.stream().collect(Collectors.groupingBy(r -> r.getSubstituteRequest().getId(),
                Collectors.mapping(r -> SubstituteResponseDetail.from(r, counts.get(r.getId())), Collectors.toList())));
        return visible.stream().map(r -> SubstituteRequestDetail.from(r, responses.getOrDefault(r.getId(), List.of()),
                admin && r.getOwner().getId().equals(member.getId()) && r.getDatedLessonId() != null
                        && r.getStatus() == SubstituteStatus.OPEN)).toList();
    }

    private boolean invited(SubstituteRequest request, SchoolUser member, long teachingId) {
        return request.includesCandidate(teachingId) || request.includesCandidate(member.getId());
    }

    private void requireAvailable(SubstituteRequest request, long teacher) {
        List<Long> candidates;
        if (request.getDatedLessonId() != null) {
            var lesson = boundLesson(request);
            candidates = dated.candidates(request.getSchool().getId(), lesson, ChangeService.Kind.SUBSTITUTE, lesson.date());
        } else {
            candidates = guard.coverCandidates(new Target(request.getTimetable(), request.getSubstituteDate()), request.getId());
        }
        if (!candidates.contains(teacher))
            throw new ScheduleConflict("SLOT_CONFLICT", null, "해당 교시의 담당 수업 또는 불가 교시를 확인하세요.");
    }

    private DatedLessons.Lesson boundLesson(SubstituteRequest request) {
        var lesson = dated.get(request.getDatedTermId(), request.getDatedLessonId());
        DatedLessons.check(lesson, request.getExpectedLessonRev());
        if (!lesson.date().equals(request.getSubstituteDate()))
            throw new BadRequestException("선택한 수업 날짜가 일치하지 않습니다.");
        return lesson;
    }

    private SubstituteResponse.WorkerAction parseTeacherAction(String action) {
        if (action == null) return SubstituteResponse.WorkerAction.NONE;
        return switch (action.toUpperCase(Locale.ROOT)) {
            case "ACCEPT" -> SubstituteResponse.WorkerAction.ACCEPT;
            case "REJECT" -> SubstituteResponse.WorkerAction.REJECT;
            default ->
                    throw new IllegalArgumentException(
                            "유효하지 않은 action입니다. ACCEPT 또는 REJECT를 사용하세요.");
        };
    }

    private SubstituteStatus parseStatus(String status) {
        try {
            return SubstituteStatus.valueOf(status.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return SubstituteStatus.OPEN;
        }
    }
}
