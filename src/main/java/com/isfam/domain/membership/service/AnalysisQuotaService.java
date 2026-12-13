package com.isfam.domain.membership.service;

import com.isfam.common.error.BusinessException;
import com.isfam.common.error.ErrorCode;
import com.isfam.domain.analysis.entity.SpoofCheck;
import com.isfam.domain.analysis.repository.SpoofCheckRepository;
import com.isfam.domain.auth.entity.User;
import com.isfam.domain.auth.repository.UserRepository;
import com.isfam.domain.family.entity.Family;
import com.isfam.domain.family.entity.FamilyMembership;
import com.isfam.domain.family.repository.FamilyMembershipRepository;
import com.isfam.domain.family.repository.FamilyRepository;
import com.isfam.domain.membership.config.PlanProperties;
import com.isfam.domain.membership.entity.AnalysisUsage;
import com.isfam.domain.membership.repository.AnalysisUsageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;

/**
 * 공간 단위 분석 횟수 (멤버십 기능명세 261212, 5장).
 *
 * <p><b>1회로 세는 기준은 "서버 딥보이스 판별이 성공한 통화"</b>입니다(명세 5-2).
 * 6초 초과·WAV 오류로 거부된 건, 분석 서버 장애로 실패한 건, 단말 화자 대조는 세지 않습니다.
 * 같은 통화에서 판별이 여러 번 성공해도 1회입니다.
 *
 * <p><b>검사와 차감이 따로입니다.</b>
 * <ul>
 *   <li>{@link #requireAvailable} — 분석을 시작하기 전(POST /call-events, spoof-check 수신 전). 다 썼으면 PLAN_002</li>
 *   <li>{@link #consume} — 판별이 성공한 뒤. 한도 안에서만 원자적으로 +1</li>
 * </ul>
 * 판별 전에 차감하면 서버 장애로 실패한 통화까지 횟수가 빠집니다.
 *
 * <p><b>주기</b> — FREE 는 owner 가입일 기준 매월({@link UsagePeriod}). 유료는 6단계에서 Google 결제
 * 주기(current_period_start ~ expiryTime)로 바뀝니다. 결제가 붙기 전에는 유료 플랜(개발용 API로만 생김)도
 * FREE 와 같은 주기를 씁니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnalysisQuotaService {

    /** 판별 성공으로 치는 상태 (명세 5-2 구현 규칙). REJECTED · FAILED 는 세지 않습니다 */
    static final Set<SpoofCheck.AnalysisStatus> COUNTED_STATUSES = EnumSet.of(
            SpoofCheck.AnalysisStatus.COMPLETE,
            SpoofCheck.AnalysisStatus.ADDITIONAL_CONFIRMATION,
            SpoofCheck.AnalysisStatus.MORE_VOICE_REQUIRED);

    private static final FamilyMembership.Status ACTIVE = FamilyMembership.Status.ACTIVE;

    private final FamilyMembershipRepository membershipRepository;
    private final FamilyRepository familyRepository;
    private final UserRepository userRepository;
    private final AnalysisUsageRepository usageRepository;
    private final SpoofCheckRepository spoofCheckRepository;
    private final PlanProperties planProperties;
    private final Clock clock;

    // ── 검사 ────────────────────────────────────────────────

    /**
     * 분석을 시작해도 되는지. 잠긴 공간이면 PLAN_003, 다 썼으면 PLAN_002 (둘 다 재시도 금지).
     *
     * <p>잠금 검사가 먼저입니다 — 잠긴 공간은 횟수가 남아 있어도 막히고, 그때 앱이 보여줄 안내가
     * "결제가 확인되지 않아요"여야 하기 때문입니다(명세 7-2).
     */
    @Transactional(readOnly = true)
    public void requireAvailable(Long userId) {
        Family family = currentFamily(userId);

        if (family.isLocked()) {
            throw new BusinessException(ErrorCode.PLAN_003);
        }

        Usage usage = usageOf(family, clock.instant());
        if (usage.used() >= usage.limit()) {
            throw new BusinessException(ErrorCode.PLAN_002);
        }
    }

    // ── 차감 ────────────────────────────────────────────────

    /**
     * 판별이 성공한 spoof_check 1건을 반영합니다.
     *
     * <p><b>자체 트랜잭션입니다.</b> {@code SpoofCheckService.check} 에는 트랜잭션이 없고(FastAPI 왕복을
     * DB 트랜잭션 밖에 두려는 의도), 이 차감은 spoof_check 저장이 끝난 뒤 따로 커밋됩니다.
     *
     * <p>같은 통화에 이미 센 판별이 있으면 건너뜁니다(통화 1건 = 1회). 더 앞선 id 만 보므로 같은 통화의
     * 두 요청이 동시에 성공하면 둘 다 셀 수 있는데, 앱이 같은 통화를 동시에 두 번 올리는 경우는 없습니다.
     */
    @Transactional
    public void consume(Long userId, Long spoofCheckId, Long callEventId) {
        if (spoofCheckRepository.existsByCallEventIdAndIdLessThanAndAnalysisStatusIn(
                callEventId, spoofCheckId, COUNTED_STATUSES)) {
            log.debug("같은 통화의 판별이 이미 반영됨 — callEventId={}, spoofCheckId={}", callEventId, spoofCheckId);
            return;
        }

        Instant now = clock.instant();
        Family family = currentFamily(userId);
        UsagePeriod period = periodOf(family, now);
        int limit = planProperties.monthlyQuota(family.getPlanTier());

        usageRepository.insertIfAbsent(family.getId(), period.start(), period.end(), 0, now);
        int updated = usageRepository.incrementWithinLimit(family.getId(), period.start(), limit, now);

        if (updated == 0) {
            // 검사(requireAvailable)를 통과한 동시 요청들이 한도를 넘긴 경우입니다(명세 5-6).
            log.info("분석 횟수 한도 도달 후 판별 완료 — familyId={}, limit={}, spoofCheckId={}",
                    family.getId(), limit, spoofCheckId);
        }
    }

    /**
     * 새로 만든 공간의 이번 주기를 <b>0회</b>로 시작하게 합니다(명세 2-4).
     *
     * <p>FREE 공간에서 스스로 빠져나와 받은 공간이 한 주기에 두 번째일 때 {@code FreeSpaceProvisioner} 가
     * 부릅니다. 사용량 행을 한도만큼 채운 상태로 만들어 두면, 다음 초기화일에 새 행이 생기면서 자연히 10회가 됩니다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void exhaustCurrentPeriod(Family family, Instant now) {
        UsagePeriod period = periodOf(family, now);
        int limit = planProperties.monthlyQuota(family.getPlanTier());
        usageRepository.insertIfAbsent(family.getId(), period.start(), period.end(), limit, now);
    }

    // ── 조회 ────────────────────────────────────────────────

    /** GET /membership · 검사용. 이번 주기 행이 없으면 0회 사용입니다 */
    @Transactional(readOnly = true)
    public Usage usageOf(Family family, Instant now) {
        UsagePeriod period = periodOf(family, now);
        int used = usageRepository.findByFamilyIdAndPeriodStart(family.getId(), period.start())
                .map(AnalysisUsage::getUsedCount)
                .orElse(0);
        return new Usage(used, planProperties.monthlyQuota(family.getPlanTier()), period);
    }

    /**
     * 이 사람이 owner 인 FREE 공간의 이번 주기. 공간 생성 제한(명세 2-4)이 "이번 주기"를 셀 때 씁니다.
     */
    public UsagePeriod freePeriodOf(User owner, Instant now) {
        return UsagePeriod.monthlyFrom(owner.getCreatedAt(), now);
    }

    /**
     * 공간의 이번 주기.
     *
     * <p>기준은 owner(= {@code created_by_user_id}) 가입일입니다. 위임이 없어 owner 가 바뀌지 않으므로
     * 기준일도 바뀌지 않습니다(명세 5-3).
     *
     * <p>[6단계] 유료 공간은 여기서 family_subscriptions 의 current_period_start ~ expiry_time 을 쓰도록 바꿉니다.
     */
    UsagePeriod periodOf(Family family, Instant now) {
        User owner = userRepository.findById(family.getCreatedByUserId())
                .orElseThrow(() -> new IllegalStateException(
                        "공간 owner 를 찾을 수 없습니다 — familyId=" + family.getId()));
        return freePeriodOf(owner, now);
    }

    private Family currentFamily(Long userId) {
        FamilyMembership membership = membershipRepository.findByUserIdAndStatus(userId, ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_002));
        // 정상 흐름에서는 걸리지 않습니다 — 모든 사용자가 항상 공간을 가집니다(명세 2-4 방어 검사)
        return familyRepository.findByIdAndDeletedAtIsNull(membership.getFamilyId())
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_002));
    }

    /** 이번 주기 사용량. {@code remaining} 은 음수가 되지 않습니다(동시 요청 초과분) */
    public record Usage(int used, int limit, UsagePeriod period) {
        public int remaining() {
            return Math.max(0, limit - used);
        }
    }
}