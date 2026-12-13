package com.isfam.domain.membership.dto;

import com.isfam.domain.membership.entity.PlanTier;
import jakarta.validation.constraints.NotBlank;

import java.time.Instant;

/** /membership · /dev/membership 의 요청·응답 */
public final class MembershipDto {

    private MembershipDto() {
    }

    /**
     * GET /membership — 내 공간의 플랜·사용량 (명세 8-2).
     *
     * <p>결제 관련 필드(구독 상태·만료일·자동갱신·결제자 여부·다운그레이드 예약)는 6단계에서 붙습니다.
     * 지금은 플랜·정원·잠금·사용량만 내려갑니다.
     *
     * @param memberCount 현재 active 멤버 수 (본인 포함)
     * @param locked      결제가 확인되지 않아 잠긴 상태(7단계)
     */
    public record MembershipResponse(
            Long familyId,
            PlanTier planTier,
            int maxMembers,
            int memberCount,
            boolean locked,
            Usage usage
    ) {
    }

    /**
     * 이번 주기 분석 횟수. 공간 합산입니다.
     *
     * @param used        이번 주기에 쓴 횟수
     * @param limit       현재 플랜의 월 한도
     * @param remaining   max(0, limit - used)
     * @param periodStart 이번 주기 시작 (FREE = owner 가입일 기준, 한국 시각 자정)
     * @param periodEnd   다음 초기화 시각
     */
    public record Usage(
            int used,
            int limit,
            int remaining,
            Instant periodStart,
            Instant periodEnd
    ) {
    }

    /** PUT /dev/membership/plan — 개발용. 결제 없이 플랜을 바꿔 정원·한도를 테스트합니다 */
    public record DevChangePlanRequest(
            @NotBlank(message = "plan_tier 를 입력해 주세요")
            String planTier
    ) {
    }
}