package com.isfam.domain.membership.controller;

import com.isfam.common.error.BusinessException;
import com.isfam.common.error.ErrorCode;
import com.isfam.common.security.CurrentUser;
import com.isfam.domain.membership.dto.MembershipDto;
import com.isfam.domain.membership.entity.PlanTier;
import com.isfam.domain.membership.service.MembershipService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * <b>개발용</b> — 결제 없이 플랜을 바꿉니다.
 *
 * <p>결제(6단계)가 붙기 전에 앱이 Basic·Family·Plus 의 정원·한도 동작을 기기에서 확인할 수 있게 합니다.
 *
 * <p><b>{@code isfam.membership.dev-plan-api=true} 일 때만 빈이 등록됩니다.</b> 기본값은 꺼짐이라
 * 설정을 안 넣으면 엔드포인트 자체가 없습니다(404). 운영 설정에는 절대 넣지 마세요 —
 * 켜져 있으면 누구나 돈을 내지 않고 유료 플랜을 쓸 수 있습니다.
 */
@Tag(name = "dev", description = "개발용 — 운영 비활성")
@RestController
@RequestMapping("/dev/membership")
@RequiredArgsConstructor
@ConditionalOnProperty(name = "isfam.membership.dev-plan-api", havingValue = "true")
public class DevMembershipController {

    private final MembershipService membershipService;

    /** owner 전용. plan_tier = free · basic · family · plus */
    @Operation(summary = "[개발용] 플랜 변경")
    @PutMapping("/plan")
    public MembershipDto.MembershipResponse changePlan(
            @CurrentUser Long userId,
            @Valid @RequestBody MembershipDto.DevChangePlanRequest request) {
        PlanTier planTier;
        try {
            planTier = PlanTier.from(request.planTier());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.COMMON_002,
                    "plan_tier 는 free, basic, family, plus 중 하나여야 해요");
        }
        return membershipService.changePlanForDev(userId, planTier);
    }
}