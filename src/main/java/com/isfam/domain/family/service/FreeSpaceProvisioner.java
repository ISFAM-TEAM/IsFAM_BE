package com.isfam.domain.family.service;

import com.isfam.common.error.BusinessException;
import com.isfam.common.error.ErrorCode;
import com.isfam.domain.auth.entity.User;
import com.isfam.domain.auth.entity.UserAgreement;
import com.isfam.domain.auth.repository.UserAgreementRepository;
import com.isfam.domain.auth.repository.UserRepository;
import com.isfam.domain.family.entity.Family;
import com.isfam.domain.family.entity.FamilyMembership;
import com.isfam.domain.family.repository.FamilyMembershipRepository;
import com.isfam.domain.family.repository.FamilyRepository;
import com.isfam.domain.membership.service.AnalysisQuotaService;
import com.isfam.domain.membership.service.UsagePeriod;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * FREE 기본 공간 생성 (멤버십 기능명세 261212, 2-2 · 2-4).
 *
 * <p><b>모든 사용자는 항상 공간 하나에 속합니다.</b> 공간이 없는 동안에는 통화가 끝난 뒤 백그라운드에서 도는
 * 분석이 조용히 거부돼 보호가 끊기는데, 앱의 화면 진입 체크로는 그걸 막을 수 없습니다.
 * 그래서 공간을 잃는 순간 서버가 그 자리에서 다시 만들어 줍니다.
 *
 * <p><b>호출 지점이 정해져 있습니다 — 명시적으로만 부르세요.</b>
 * <ul>
 *   <li>회원가입 (AuthService.signup) — SIGNUP</li>
 *   <li>나가기·강퇴 (FamilyService.removeMember) — LEFT_FREE / LEFT_PAID</li>
 *   <li>유료 공간 삭제 (FamilyService.delete) — PAID_SPACE_DELETED</li>
 *   <li>[7단계] 잠금 6개월 정리 — CLEANUP / [8단계] 다운그레이드 내보내기 — REMOVED_BY_DOWNGRADE</li>
 * </ul>
 * 이벤트 리스너 같은 공통 훅으로 만들면 <b>회원 탈퇴</b>와 <b>초대 수락</b> 경로에서도 실행됩니다.
 * 탈퇴 중에 공간이 다시 생기면 탈퇴가 깨지고, 초대 수락 중에 생기면 1인 1공간 제약에 걸립니다.
 *
 * <p><b>호출 전 조건</b> — 그 사람의 이전 멤버십이 ACTIVE 가 아닌 상태로 <b>flush 돼 있어야</b> 합니다.
 * 아니면 새 owner 멤버십 INSERT 가 부분 유니크 인덱스(uq_membership_active_user)에 걸립니다.
 * 별명 벌크 삭제({@code flushAutomatically})가 앞에 있으면 그게 flush 해 줍니다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FreeSpaceProvisioner {

    private final FamilyRepository familyRepository;
    private final FamilyMembershipRepository membershipRepository;
    private final UserRepository userRepository;
    private final UserAgreementRepository userAgreementRepository;
    private final AnalysisQuotaService quotaService;

    /**
     * @return 새로 만든 FREE 공간
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Family provision(Long userId, Family.CreatedReason reason, Instant now) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AUTH_009));

        // 저장하기 전에 셉니다 — 지금 만드는 공간이 세어지면 첫 번째도 0회가 됩니다
        boolean secondLeaveInPeriod = reason == Family.CreatedReason.LEFT_FREE
                && hasLeftFreeThisPeriod(user, now);

        Family family = familyRepository.save(
                Family.createDefault(Family.defaultNameOf(user.getDisplayName()), userId, reason));

        // 가입 때 받은 음성 공유 동의로 공유를 켭니다(FamilyMembership.voiceSharingConsentedAt 주석).
        // 회원가입에서는 동의 행 저장 "후에" 불려야 이 값이 채워집니다(명세 2-2 구현 규칙).
        Instant voiceSharingConsentedAt = userAgreementRepository
                .existsByUserIdAndAgreementTypeAndAgreedTrue(userId, UserAgreement.Type.VOICE_SHARING)
                ? now : null;

        try {
            membershipRepository.saveAndFlush(FamilyMembership.createOwner(
                    family.getId(), userId, voiceSharingConsentedAt, now));
        } catch (DataIntegrityViolationException e) {
            // 이전 멤버십이 아직 ACTIVE 로 남아 있다는 뜻입니다 — 호출 순서 버그입니다
            throw new IllegalStateException(
                    "FREE 공간 생성 전에 이전 멤버십이 정리되지 않았습니다 — userId=" + userId, e);
        }

        if (secondLeaveInPeriod) {
            quotaService.exhaustCurrentPeriod(family, now);
        }

        log.debug("FREE 공간 생성 — userId={}, familyId={}, reason={}, 이번 주기 0회={}",
                userId, family.getId(), reason, secondLeaveInPeriod);
        return family;
    }

    /**
     * 이번 주기(본인 가입일 기준)에 FREE 공간에서 빠져나와 받은 공간이 이미 있는지.
     * 새 공간의 owner 가 본인이라 그 공간의 주기도 본인 가입일 기준이고, 둘이 같은 주기입니다.
     */
    private boolean hasLeftFreeThisPeriod(User user, Instant now) {
        UsagePeriod period = quotaService.freePeriodOf(user, now);
        return familyRepository.countByCreatedByUserIdAndCreatedReasonAndCreatedAtGreaterThanEqual(
                user.getId(), Family.CreatedReason.LEFT_FREE, period.start()) > 0;
    }
}