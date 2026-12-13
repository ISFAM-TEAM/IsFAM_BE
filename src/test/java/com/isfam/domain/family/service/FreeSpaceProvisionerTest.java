package com.isfam.domain.family.service;

import com.isfam.domain.auth.entity.User;
import com.isfam.domain.auth.entity.UserAgreement;
import com.isfam.domain.auth.repository.UserAgreementRepository;
import com.isfam.domain.auth.repository.UserRepository;
import com.isfam.domain.family.entity.Family;
import com.isfam.domain.family.entity.FamilyMembership;
import com.isfam.domain.family.repository.FamilyMembershipRepository;
import com.isfam.domain.family.repository.FamilyRepository;
import com.isfam.domain.membership.entity.PlanTier;
import com.isfam.domain.membership.service.AnalysisQuotaService;
import com.isfam.domain.membership.service.UsagePeriod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * FREE 기본 공간 생성 (명세 2-2 · 2-4).
 *
 * <p>두 가지를 고정합니다.
 * <ul>
 *   <li>owner 의 음성 공유가 가입 동의로 켜진다 — 이게 null 이면 가족 폰에서 owner 목소리만 대조가 안 됩니다
 *       (이전 FamilyServiceCreateTest 가 지키던 조건)</li>
 *   <li>FREE 공간에서 빠져나와 받은 공간은 한 주기에 두 번째부터 0회 — 첫 번째는 10회</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class FreeSpaceProvisionerTest {

    private static final Instant NOW = Instant.parse("2027-03-10T03:00:00Z");
    private static final Long USER_ID = 10L;
    private static final Long FAMILY_ID = 1L;
    private static final UsagePeriod PERIOD = new UsagePeriod(
            Instant.parse("2027-02-28T15:00:00Z"), Instant.parse("2027-03-31T15:00:00Z"));

    @Mock FamilyRepository familyRepository;
    @Mock FamilyMembershipRepository membershipRepository;
    @Mock UserRepository userRepository;
    @Mock UserAgreementRepository userAgreementRepository;
    @Mock AnalysisQuotaService quotaService;

    private FreeSpaceProvisioner provisioner;
    private User user;

    @BeforeEach
    void setUp() {
        provisioner = new FreeSpaceProvisioner(familyRepository, membershipRepository,
                userRepository, userAgreementRepository, quotaService);

        user = mock(User.class);
        given(user.getDisplayName()).willReturn("김상호");
        given(userRepository.findById(USER_ID)).willReturn(Optional.of(user));

        given(familyRepository.save(any(Family.class))).willAnswer(invocation -> {
            Family family = invocation.getArgument(0);
            org.springframework.test.util.ReflectionTestUtils.setField(family, "id", FAMILY_ID);
            return family;
        });
        given(membershipRepository.saveAndFlush(any(FamilyMembership.class)))
                .willAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void signupCreatesFreeSpaceWithVoiceSharing() {
        givenVoiceSharingAgreed(true);

        Family family = provisioner.provision(USER_ID, Family.CreatedReason.SIGNUP, NOW);

        assertThat(family.getPlanTier()).isEqualTo(PlanTier.FREE);
        assertThat(family.getCreatedReason()).isEqualTo(Family.CreatedReason.SIGNUP);
        assertThat(family.getName()).isEqualTo("김상호의 가족");

        FamilyMembership owner = capturedOwner();
        assertThat(owner.isOwner()).isTrue();
        assertThat(owner.getVoiceSharingConsentedAt()).isEqualTo(NOW);
        verify(quotaService, never()).exhaustCurrentPeriod(any(), any());
    }

    /** 동의 행이 없으면 받은 적 없는 동의를 시각만 찍어 남기지 않습니다 */
    @Test
    void noAgreementNoSharing() {
        givenVoiceSharingAgreed(false);

        provisioner.provision(USER_ID, Family.CreatedReason.SIGNUP, NOW);

        assertThat(capturedOwner().getVoiceSharingConsentedAt()).isNull();
    }

    @Test
    void firstLeaveFromFreeInPeriodKeepsQuota() {
        givenVoiceSharingAgreed(true);
        givenLeftFreeCountThisPeriod(0);

        provisioner.provision(USER_ID, Family.CreatedReason.LEFT_FREE, NOW);

        verify(quotaService, never()).exhaustCurrentPeriod(any(), any());
    }

    @Test
    void secondLeaveFromFreeInPeriodStartsAtZero() {
        givenVoiceSharingAgreed(true);
        givenLeftFreeCountThisPeriod(1);

        Family family = provisioner.provision(USER_ID, Family.CreatedReason.LEFT_FREE, NOW);

        verify(quotaService).exhaustCurrentPeriod(family, NOW);
    }

    /** 유료·잠금 공간에서 나온 건 FREE 횟수 리셋이 아니라 제한하지 않습니다 */
    @Test
    void leavingPaidSpaceIsNeverLimited() {
        givenVoiceSharingAgreed(true);

        provisioner.provision(USER_ID, Family.CreatedReason.LEFT_PAID, NOW);

        verify(familyRepository, never()).countByCreatedByUserIdAndCreatedReasonAndCreatedAtGreaterThanEqual(
                any(), any(), any());
        verify(quotaService, never()).exhaustCurrentPeriod(any(), any());
    }

    // ── 내부 ──────────────────────────────────────────────

    private void givenVoiceSharingAgreed(boolean agreed) {
        given(userAgreementRepository.existsByUserIdAndAgreementTypeAndAgreedTrue(
                USER_ID, UserAgreement.Type.VOICE_SHARING)).willReturn(agreed);
    }

    private void givenLeftFreeCountThisPeriod(long count) {
        given(user.getId()).willReturn(USER_ID);
        given(quotaService.freePeriodOf(user, NOW)).willReturn(PERIOD);
        given(familyRepository.countByCreatedByUserIdAndCreatedReasonAndCreatedAtGreaterThanEqual(
                eq(USER_ID), eq(Family.CreatedReason.LEFT_FREE), eq(PERIOD.start()))).willReturn(count);
    }

    private FamilyMembership capturedOwner() {
        ArgumentCaptor<FamilyMembership> captor = ArgumentCaptor.forClass(FamilyMembership.class);
        verify(membershipRepository).saveAndFlush(captor.capture());
        return captor.getValue();
    }
}