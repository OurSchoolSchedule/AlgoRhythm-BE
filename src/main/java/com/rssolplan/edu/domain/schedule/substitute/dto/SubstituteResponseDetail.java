package com.rssolplan.edu.domain.schedule.substitute.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.rssolplan.edu.domain.schedule.operations.CoverHistory;
import com.rssolplan.edu.domain.schedule.substitute.entity.SubstituteResponse;

import java.time.LocalDateTime;

public record SubstituteResponseDetail(
        Long requestId,
        Long responseId,
        Long candidateSchoolUserId,
        String teacherName,
        String teacherAction,
        String managerApproval,
        LocalDateTime createdAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) CoverHistory.Counts coverCounts
) {
    public static SubstituteResponseDetail from(SubstituteResponse resp) {
        return from(resp, null);
    }

    public static SubstituteResponseDetail from(SubstituteResponse resp, CoverHistory.Counts counts) {
        return new SubstituteResponseDetail(
                resp.getSubstituteRequest().getId(),
                resp.getId(),
                resp.getCandidate().getId(),
                resp.getCandidate().getSchoolDisplayName(),
                resp.getWorkerAction().name(),
                resp.getManagerApproval().name(),
                resp.getCreatedAt(), counts
        );
    }
}
