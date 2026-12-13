package com.isfam.domain.membership.controller;

import com.isfam.common.security.CurrentUser;
import com.isfam.domain.membership.dto.MembershipDto;
import com.isfam.domain.membership.service.MembershipService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 멤버십 (멤버십 기능명세 261212, 8-2).
 *
 * <p>지금은 조회만 있습니다. 구매 검증(POST /membership/purchases)·다운그레이드 예약은 6단계에서 붙습니다.
 */
@Tag(name = "membership", description = "요금제 · 분석 횟수")
@RestController
@RequestMapping("/membership")
@RequiredArgsConstructor
public class MembershipController {

    private final MembershipService membershipService;

    /** 내 공간의 플랜 · 정원 · 잠금 · 이번 주기 분석 횟수. active 멤버 누구나 */
    @Operation(summary = "내 멤버십 조회")
    @GetMapping
    public MembershipDto.MembershipResponse getMine(@CurrentUser Long userId) {
        return membershipService.getMine(userId);
    }
}