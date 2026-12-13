package com.isfam.domain.membership.service;

import com.isfam.common.error.BusinessException;
import com.isfam.common.error.ErrorCode;
import com.isfam.domain.analysis.repository.SpoofCheckRepository;
import com.isfam.domain.auth.entity.User;
import com.isfam.domain.auth.repository.UserRepository;
import com.isfam.domain.family.entity.Family;
import com.isfam.domain.family.entity.FamilyMembership;
import com.isfam.domain.family.repository.FamilyMembershipRepository;
import com.isfam.domain.family.repository.FamilyRepository;
import com.isfam.domain.membership.config.PlanProperties;
import com.isfam.domain.membership.entity.AnalysisUsage;
import com.isfam.domain.membership.entity.PlanTier;
import com.isfam.domain.membership.repository.AnalysisUsageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 공간 단위 분석 횟수 (명세 5장).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AnalysisQuotaServiceTest {

    private static final Instant NOW = Instant.parse("2027-03-10T03:00:00Z");
    private static final Instant SIGNUP = Instant.parse("2027-01-15T03:00:00Z");
    private static final Long USER_ID = 10L;
    private static final Long FAMILY_ID = 1L;

    @Mock FamilyMembershipRepository membershipRepository;
    @Mock FamilyRepository familyRepository;
    @Mock UserRepository userRepository;
    @Mock AnalysisUsageRepository usageRepository;
    @Mock SpoofCheckRepository spoofCheckRepository;

    private AnalysisQuotaService service;
    private Family family;
    private UsagePeriod period;

    @BeforeEach
    void setUp() {
        service = new AnalysisQuotaService(membershipRepository, familyRepository, userRepository,
                usageRepository, spoofCheckRepository, new PlanProperties(null, null, null, null),
                Clock.fixed(NOW, ZoneOffset.UTC));

        family = Family.createDefault("가족", USER_ID, Family.CreatedReason.SIGNUP);
        ReflectionTestUtils.setField(family, "id", FAMILY_ID);

        FamilyMembership membership = FamilyMembership.createOwner(FAMILY_ID, USER_ID, NOW, NOW);
        given(membershipRepository.findByUserIdAndStatus(USER_ID, FamilyMembership.Status.ACTIVE))
                .willReturn(Optional.of(membership));
        given(familyRepository.findByIdAndDeletedAtIsNull(FAMILY_ID)).willReturn(Optional.of(family));

        User owner = mock(User.class);
        given(owner.getCreatedAt()).willReturn(SIGNUP);
        given(userRepository.findById(USER_ID)).willReturn(Optional.of(owner));

        period = UsagePeriod.monthlyFrom(SIGNUP, NOW);
    }

    @Test
    void availableWhenUnderLimit() {
        givenUsed(9);

        assertThatCode(() -> service.requireAvailable(USER_ID)).doesNotThrowAnyException();
    }

    /** FREE 2인 공간이면 둘이 합쳐 10회 */
    @Test
    void blockedAtLimit() {
        givenUsed(10);

        assertThatThrownBy(() -> service.requireAvailable(USER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PLAN_002));
    }

    /** 업그레이드하면 쓴 횟수는 그대로, 한도만 늘어납니다(명세 3-3) */
    @Test
    void upgradeRaisesLimitOnly() {
        givenUsed(10);
        family.changePlan(PlanTier.BASIC);

        assertThatCode(() -> service.requireAvailable(USER_ID)).doesNotThrowAnyException();
    }

    /** 잠긴 공간은 횟수가 남아 있어도 PLAN_003 이 먼저입니다(명세 7-2) */
    @Test
    void lockedBeforeQuota() {
        givenUsed(0);
        ReflectionTestUtils.setField(family, "lockedAt", NOW.minusSeconds(60));

        assertThatThrownBy(() -> service.requireAvailable(USER_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PLAN_003));
    }

    @Test
    void consumeIncrementsWithinLimit() {
        given(spoofCheckRepository.existsByCallEventIdAndIdLessThanAndAnalysisStatusIn(
                eq(5L), eq(50L), any())).willReturn(false);

        service.consume(USER_ID, 50L, 5L);

        verify(usageRepository).insertIfAbsent(FAMILY_ID, period.start(), period.end(), 0, NOW);
        verify(usageRepository).incrementWithinLimit(FAMILY_ID, period.start(), 10, NOW);
    }

    /** 같은 통화에서 판별이 여러 번 성공해도 1회 (명세 5-2) */
    @Test
    void sameCallCountsOnce() {
        given(spoofCheckRepository.existsByCallEventIdAndIdLessThanAndAnalysisStatusIn(
                eq(5L), eq(51L), any())).willReturn(true);

        service.consume(USER_ID, 51L, 5L);

        verify(usageRepository, never()).incrementWithinLimit(any(), any(), anyInt(), any());
    }

    private void givenUsed(int used) {
        AnalysisUsage usage = mock(AnalysisUsage.class);
        given(usage.getUsedCount()).willReturn(used);
        given(usageRepository.findByFamilyIdAndPeriodStart(FAMILY_ID, period.start()))
                .willReturn(Optional.of(usage));
    }
}