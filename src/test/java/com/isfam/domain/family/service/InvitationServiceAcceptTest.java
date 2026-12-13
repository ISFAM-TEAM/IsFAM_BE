package com.isfam.domain.family.service;

import com.isfam.common.error.BusinessException;
import com.isfam.common.error.ErrorCode;
import com.isfam.domain.auth.entity.User;
import com.isfam.domain.auth.entity.UserAgreement;
import com.isfam.domain.auth.repository.UserAgreementRepository;
import com.isfam.domain.auth.repository.UserRepository;
import com.isfam.domain.family.entity.Family;
import com.isfam.domain.family.entity.FamilyMembership;
import com.isfam.domain.family.repository.FamilyMemberAliasRepository;
import com.isfam.domain.family.repository.FamilyMembershipRepository;
import com.isfam.domain.family.repository.FamilyRepository;
import com.isfam.domain.membership.config.PlanProperties;
import com.isfam.domain.membership.entity.PlanTier;
import com.isfam.domain.notification.entity.Notification;
import com.isfam.domain.notification.service.NotificationService;
import com.isfam.infra.push.event.FamilySyncEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 초대 수락 — 내 현재 상태별 처리 (명세 2-5 표).
 *
 * <p>정원 검사에 걸리면 내 공간이 지워지지 않아야 한다는 점(검사 → 정리 순서)을 함께 고정합니다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class InvitationServiceAcceptTest {

    private static final Instant NOW = Instant.parse("2027-03-10T03:00:00Z");
    private static final Long USER_ID = 10L;
    private static final Long OTHER_USER_ID = 11L;
    private static final Long TARGET_FAMILY_ID = 100L;
    private static final Long MY_FAMILY_ID = 200L;

    @Mock FamilyRepository familyRepository;
    @Mock FamilyMembershipRepository membershipRepository;
    @Mock UserRepository userRepository;
    @Mock UserAgreementRepository userAgreementRepository;
    @Mock InviteCodeGenerator inviteCodeGenerator;
    @Mock NotificationService notificationService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock FamilyMemberAliasRepository aliasRepository;
    @Mock FamilySpaceCloser spaceCloser;

    private InvitationService service;
    private Family target;

    @BeforeEach
    void setUp() {
        service = new InvitationService(familyRepository, membershipRepository, userRepository,
                userAgreementRepository, inviteCodeGenerator, notificationService, eventPublisher,
                aliasRepository, spaceCloser, new PlanProperties(null, null, null, null),
                Clock.fixed(NOW, ZoneOffset.UTC));

        // 대상 공간 — Family(4명), 코드 유효
        target = family(TARGET_FAMILY_ID, PlanTier.FAMILY, OTHER_USER_ID);
        target.rotateInviteCode("ABCD2345", NOW.minusSeconds(60), Duration.ofHours(72));
        given(familyRepository.findAliveIdByInviteCode(anyString())).willReturn(Optional.of(TARGET_FAMILY_ID));
        given(familyRepository.findAliveByIdForUpdate(TARGET_FAMILY_ID)).willReturn(Optional.of(target));
        givenActiveCount(TARGET_FAMILY_ID, 1);

        given(membershipRepository.findByFamilyIdAndUserId(TARGET_FAMILY_ID, USER_ID))
                .willReturn(Optional.empty());

        User user = mock(User.class);
        given(user.getDisplayName()).willReturn("김상호");
        given(userRepository.findById(USER_ID)).willReturn(Optional.of(user));

        given(userAgreementRepository.existsByUserIdAndAgreementTypeAndAgreedTrue(
                USER_ID, UserAgreement.Type.VOICE_SHARING)).willReturn(true);
        given(membershipRepository.saveAndFlush(any(FamilyMembership.class)))
                .willAnswer(invocation -> invocation.getArgument(0));
        given(membershipRepository.findByFamilyIdAndStatusOrderByJoinedAtAsc(any(), any()))
                .willReturn(List.of());
    }

    @Test
    void soloFreeOwnerClosesOwnSpaceAndJoins() {
        FamilyMembership current = givenCurrent(PlanTier.FREE, true, 1);

        service.accept(USER_ID, "ABCD2345");

        verify(spaceCloser).close(any(Family.class), org.mockito.ArgumentMatchers.eq(current), any());
        // 정리 결과를 반영한 뒤 새 멤버십을 저장합니다 (uq_membership_active_user)
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(spaceCloser, membershipRepository);
        order.verify(spaceCloser).close(any(), any(), any());
        order.verify(membershipRepository).flush();
        order.verify(membershipRepository).saveAndFlush(any(FamilyMembership.class));
        assertThat(savedMembership().getFamilyId()).isEqualTo(TARGET_FAMILY_ID);
    }

    @Test
    void freeMemberLeavesWithoutClosingAndOwnerIsNotified() {
        FamilyMembership current = givenCurrent(PlanTier.FREE, false, 2);
        // 예전 공간 동기화 대상 — 상태 변경 전에 모읍니다
        FamilyMembership oldOwner = FamilyMembership.createOwner(MY_FAMILY_ID, OTHER_USER_ID, NOW, NOW);
        given(membershipRepository.findByFamilyIdAndStatusOrderByJoinedAtAsc(
                MY_FAMILY_ID, FamilyMembership.Status.ACTIVE)).willReturn(List.of(oldOwner, current));

        service.accept(USER_ID, "ABCD2345");

        assertThat(current.getStatus()).isEqualTo(FamilyMembership.Status.LEFT);
        verify(spaceCloser, never()).close(any(), any(), any());
        verify(aliasRepository).deleteAllByFamilyIdAndUserId(MY_FAMILY_ID, USER_ID);
        verify(notificationService, org.mockito.Mockito.atLeastOnce()).create(any(Notification.class));

        ArgumentCaptor<FamilySyncEvent> events = ArgumentCaptor.forClass(FamilySyncEvent.class);
        verify(eventPublisher, org.mockito.Mockito.times(2)).publishEvent(events.capture());
        assertThat(events.getAllValues()).anySatisfy(event -> {
            assertThat(event.familyId()).isEqualTo(MY_FAMILY_ID);
            assertThat(event.targetUserIds()).contains(OTHER_USER_ID);
        });
        assertThat(savedMembership().getFamilyId()).isEqualTo(TARGET_FAMILY_ID);
    }

    @Test
    void freeOwnerWithMembersIsBlocked() {
        givenCurrent(PlanTier.FREE, true, 2);

        assertThatThrownBy(() -> service.accept(USER_ID, "ABCD2345"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FAMILY_004));
        verify(spaceCloser, never()).close(any(), any(), any());
    }

    @Test
    void paidSpaceMemberIsBlocked() {
        givenCurrent(PlanTier.BASIC, false, 2);

        assertThatThrownBy(() -> service.accept(USER_ID, "ABCD2345"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FAMILY_004));
    }

    /** 정원에 걸리면 내 공간은 손대지 않습니다 — 검사 뒤에 정리합니다 */
    @Test
    void fullTargetDoesNotTouchMySpace() {
        FamilyMembership current = givenCurrent(PlanTier.FREE, false, 2);
        givenActiveCount(TARGET_FAMILY_ID, 4); // Family 정원 4명

        assertThatThrownBy(() -> service.accept(USER_ID, "ABCD2345"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FAMILY_006));
        assertThat(current.isActive()).isTrue();
        verify(spaceCloser, never()).close(any(), any(), any());
        verify(aliasRepository, never()).deleteAllByFamilyIdAndUserId(any(), any());
    }

    /** 정원은 대상 공간의 "현재 플랜" 기준 — FREE 는 2명 */
    @Test
    void freeTargetCapacityIsTwo() {
        target.changePlan(PlanTier.FREE);
        givenCurrent(PlanTier.FREE, true, 1);
        givenActiveCount(TARGET_FAMILY_ID, 2);

        assertThatThrownBy(() -> service.accept(USER_ID, "ABCD2345"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.FAMILY_006));
    }

    @Test
    void lockedTargetIsBlocked() {
        ReflectionTestUtils.setField(target, "lockedAt", NOW.minusSeconds(3600));
        givenCurrent(PlanTier.FREE, true, 1);

        assertThatThrownBy(() -> service.accept(USER_ID, "ABCD2345"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PLAN_003));
    }

    /** 이미 이 공간 멤버면 "공간을 정리하라"가 아니라 INVITE_002 */
    @Test
    void alreadyMemberComesBeforeDeparture() {
        FamilyMembership mine = FamilyMembership.join(TARGET_FAMILY_ID, USER_ID, NOW, NOW);
        given(membershipRepository.findByFamilyIdAndUserId(TARGET_FAMILY_ID, USER_ID))
                .willReturn(Optional.of(mine));

        assertThatThrownBy(() -> service.accept(USER_ID, "ABCD2345"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVITE_002));
    }

    // ── 잠금 순서 (데드락 방지) ────────────────────────────

    /** 내 공간 id(200)가 대상(100)보다 크면 대상부터 잠급니다 */
    @Test
    void locksSmallerIdFirstWhenTargetIsSmaller() {
        givenCurrent(PlanTier.FREE, true, 1);

        service.accept(USER_ID, "ABCD2345");

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(familyRepository);
        order.verify(familyRepository).findAliveByIdForUpdate(TARGET_FAMILY_ID);
        order.verify(familyRepository).findAliveByIdForUpdate(MY_FAMILY_ID);
    }

    /** 내 공간 id 가 더 작으면 내 공간부터 — 서로의 초대를 동시에 수락해도 같은 순서로 잠급니다 */
    @Test
    void locksSmallerIdFirstWhenMineIsSmaller() {
        Long smallerId = 50L;
        Family mine = family(smallerId, PlanTier.FREE, USER_ID);
        FamilyMembership current = FamilyMembership.createOwner(smallerId, USER_ID, NOW, NOW);
        given(membershipRepository.findByUserIdAndStatus(USER_ID, FamilyMembership.Status.ACTIVE))
                .willReturn(Optional.of(current));
        given(familyRepository.findAliveByIdForUpdate(smallerId)).willReturn(Optional.of(mine));
        givenActiveCount(smallerId, 1);

        service.accept(USER_ID, "ABCD2345");

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(familyRepository);
        order.verify(familyRepository).findAliveByIdForUpdate(smallerId);
        order.verify(familyRepository).findAliveByIdForUpdate(TARGET_FAMILY_ID);
    }

    /** 잠그기 전에 코드가 회전됐으면 잠근 뒤 값으로 다시 확인해 INVITE_001 */
    @Test
    void rotatedCodeAfterLookupIsRejected() {
        target.rotateInviteCode("ZZZZ9999", NOW.minusSeconds(1), Duration.ofHours(72));
        givenCurrent(PlanTier.FREE, true, 1);

        assertThatThrownBy(() -> service.accept(USER_ID, "ABCD2345"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.INVITE_001));
        verify(spaceCloser, never()).close(any(), any(), any());
    }

    // ── 내부 ──────────────────────────────────────────────

    private FamilyMembership givenCurrent(PlanTier planTier, boolean owner, long memberCount) {
        Family mine = family(MY_FAMILY_ID, planTier, owner ? USER_ID : OTHER_USER_ID);
        FamilyMembership current = owner
                ? FamilyMembership.createOwner(MY_FAMILY_ID, USER_ID, NOW, NOW)
                : FamilyMembership.join(MY_FAMILY_ID, USER_ID, NOW, NOW);

        given(membershipRepository.findByUserIdAndStatus(USER_ID, FamilyMembership.Status.ACTIVE))
                .willReturn(Optional.of(current));
        given(familyRepository.findAliveByIdForUpdate(MY_FAMILY_ID)).willReturn(Optional.of(mine));
        givenActiveCount(MY_FAMILY_ID, memberCount);
        return current;
    }

    private void givenActiveCount(Long familyId, long count) {
        given(membershipRepository.countByFamilyIdAndStatus(familyId, FamilyMembership.Status.ACTIVE))
                .willReturn(count);
    }

    private static Family family(Long id, PlanTier planTier, Long ownerUserId) {
        Family family = Family.createDefault("가족", ownerUserId, Family.CreatedReason.SIGNUP);
        family.changePlan(planTier);
        ReflectionTestUtils.setField(family, "id", id);
        return family;
    }

    private FamilyMembership savedMembership() {
        ArgumentCaptor<FamilyMembership> captor = ArgumentCaptor.forClass(FamilyMembership.class);
        verify(membershipRepository).saveAndFlush(captor.capture());
        return captor.getValue();
    }
}