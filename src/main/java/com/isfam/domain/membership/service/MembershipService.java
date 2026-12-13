package com.isfam.domain.membership.service;

import com.isfam.common.error.BusinessException;
import com.isfam.common.error.ErrorCode;
import com.isfam.domain.family.entity.Family;
import com.isfam.domain.family.entity.FamilyMembership;
import com.isfam.domain.family.repository.FamilyMembershipRepository;
import com.isfam.domain.family.repository.FamilyRepository;
import com.isfam.domain.membership.config.PlanProperties;
import com.isfam.domain.membership.dto.MembershipDto;
import com.isfam.domain.membership.entity.PlanTier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;

/**
 * 멤버십 조회 · 개발용 플랜 변경.
 *
 * <p>결제(구매 검증·RTDN·해지·복원)는 6단계에서 이 패키지에 붙습니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipService {

    private static final FamilyMembership.Status ACTIVE = FamilyMembership.Status.ACTIVE;

    private final FamilyRepository familyRepository;
    private final FamilyMembershipRepository membershipRepository;
    private final AnalysisQuotaService quotaService;
    private final PlanProperties planProperties;
    private final Clock clock;

    /** GET /membership. active 멤버 누구나 */
    @Transactional(readOnly = true)
    public MembershipDto.MembershipResponse getMine(Long userId) {
        Family family = findMyFamily(userId).family();
        return toResponse(family, clock.instant());
    }

    /**
     * <b>개발용</b> — 결제 없이 플랜을 바꿉니다. {@code isfam.membership.dev-plan-api=true} 일 때만
     * 컨트롤러가 뜹니다({@code DevMembershipController}). 운영에서는 절대 켜지 마세요.
     *
     * <p>owner 만 바꿀 수 있습니다 — 실제 결제도 owner 만 하므로 같은 조건으로 둡니다(명세 3-1).
     * 정원보다 멤버가 많아지는 변경도 막지 않습니다. 기존 멤버는 그대로 두고 새 초대만 막히는 동작을
     * 확인하는 용도로도 씁니다(명세 1-3).
     */
    @Transactional
    public MembershipDto.MembershipResponse changePlanForDev(Long userId, PlanTier planTier) {
        MyFamily mine = findMyFamily(userId);
        if (!mine.membership().isOwner()) {
            throw new BusinessException(ErrorCode.FAMILY_003);
        }

        Family family = mine.family();
        PlanTier before = family.getPlanTier();
        family.changePlan(planTier);
        familyRepository.saveAndFlush(family);

        log.warn("[개발용] 플랜 변경 — familyId={}, {} → {}", family.getId(), before, planTier);
        return toResponse(family, clock.instant());
    }

    private MembershipDto.MembershipResponse toResponse(Family family, Instant now) {
        AnalysisQuotaService.Usage usage = quotaService.usageOf(family, now);
        int memberCount = (int) membershipRepository.countByFamilyIdAndStatus(family.getId(), ACTIVE);

        return new MembershipDto.MembershipResponse(
                family.getId(),
                family.getPlanTier(),
                planProperties.maxMembers(family.getPlanTier()),
                memberCount,
                family.isLocked(),
                new MembershipDto.Usage(
                        usage.used(),
                        usage.limit(),
                        usage.remaining(),
                        usage.period().start(),
                        usage.period().end()));
    }

    private MyFamily findMyFamily(Long userId) {
        FamilyMembership membership = membershipRepository.findByUserIdAndStatus(userId, ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_002));
        Family family = familyRepository.findByIdAndDeletedAtIsNull(membership.getFamilyId())
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_002));
        return new MyFamily(membership, family);
    }

    private record MyFamily(FamilyMembership membership, Family family) {
    }
}