package com.isfam.domain.family.service;

import com.isfam.common.error.BusinessException;
import com.isfam.common.error.ErrorCode;
import com.isfam.domain.auth.entity.User;
import com.isfam.domain.auth.entity.UserAgreement;
import com.isfam.domain.auth.repository.UserAgreementRepository;
import com.isfam.domain.auth.repository.UserRepository;
import com.isfam.domain.family.dto.FamilyDto;
import com.isfam.domain.family.entity.Family;
import com.isfam.domain.family.entity.FamilyMemberAlias;
import com.isfam.domain.family.entity.FamilyMembership;
import com.isfam.domain.family.repository.FamilyMemberAliasRepository;
import com.isfam.domain.family.repository.FamilyMembershipRepository;
import com.isfam.domain.family.repository.FamilyRepository;
import com.isfam.domain.membership.config.PlanProperties;
import com.isfam.domain.notification.entity.Notification;
import com.isfam.domain.notification.service.NotificationService;
import com.isfam.domain.voice.repository.VoiceprintRepository;
import com.isfam.infra.push.event.FamilySyncEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 가족 공간 · 멤버십.
 *
 * <p><b>owner 권한 검사는 전부 여기서 합니다.</b> DB 를 봐야 판단되는 조건이라
 * SecurityConfig 의 URL 패턴으로는 결정되지 않습니다.
 *
 * <p><b>발송 대상은 반드시 상태 변경 <i>전에</i> 수집합니다.</b> service-flow.md 12장이
 * "삭제 처리 후에 푸시 대상 조회"를 자주 틀리는 지점으로 꼽는데, 그 순서로 짜면 나간 사람이
 * 목록에서 빠져 그 폰에 남의 생체정보가 그대로 남습니다.
 *
 * <p>푸시 자체는 여기서 보내지 않습니다. {@link FamilySyncEvent} 를 발행하면
 * {@code PushDispatcher} 가 <b>커밋 후에</b> 받아 발송합니다 — 롤백된 변경에 대해
 * 푸시가 나가는 걸 막고, FCM 장애로 멤버십 변경이 통째로 롤백되는 것도 막습니다.
 *
 * <p><b>멤버십 기능명세 261212 — 공간을 만드는 API 가 없어졌습니다.</b> 가입할 때 서버가 FREE 공간을 만들고,
 * 나가기·강퇴·유료 공간 삭제로 공간을 잃으면 그 자리에서 다시 만듭니다({@link FreeSpaceProvisioner}).
 * 그래서 GET /family 는 항상 200 입니다. 앱의 "가족 공간 만들기"는 기존 공간의 이름 변경 + 업그레이드입니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FamilyService {

    private static final FamilyMembership.Status ACTIVE = FamilyMembership.Status.ACTIVE;

    private final FamilyRepository familyRepository;
    private final FamilyMembershipRepository membershipRepository;
    private final FamilyMemberAliasRepository aliasRepository;
    private final UserRepository userRepository;
    private final UserAgreementRepository userAgreementRepository;
    private final VoiceprintRepository voiceprintRepository;
    private final NotificationService notificationService;
    private final ApplicationEventPublisher eventPublisher;
    private final FamilySpaceCloser spaceCloser;
    private final FreeSpaceProvisioner freeSpaceProvisioner;
    private final PlanProperties planProperties;
    private final Clock clock;

    // ── 공간 조회 ───────────────────────────────────────────

    /**
     * <b>항상 200 입니다</b>(명세 2-9). 모든 사용자가 공간을 가지므로 FAMILY_002(404)는 방어용으로만 남았습니다.
     * 앱의 "404 → 공간 만들기 / 초대 코드 입력 화면" 분기는 없어집니다.
     */
    @Transactional(readOnly = true)
    public FamilyDto.FamilyResponse getMyFamily(Long userId) {
        FamilyMembership myMembership = findMyActiveMembership(userId);
        Family family = findAliveFamily(myMembership.getFamilyId());
        return buildFamilyResponse(family, userId);
    }

    // ── 공간 이름 수정 ──────────────────────────────────────

    /**
     * owner 만 가능합니다.
     *
     * <p>{@code saveAndFlush} 가 있는 이유는 응답의 updated_at 때문입니다.
     * {@code @LastModifiedDate} 는 flush 시점에 찍혀서, 그냥 반환하면 변경 <i>전</i> 값이 나갑니다.
     */
    @Transactional
    public FamilyDto.UpdateNameResponse rename(Long userId, String name) {
        FamilyMembership myMembership = findMyActiveMembership(userId);
        requireOwner(myMembership);

        Family family = findAliveFamily(myMembership.getFamilyId());
        family.rename(name);
        familyRepository.saveAndFlush(family);

        return new FamilyDto.UpdateNameResponse(
                family.getId(), family.getName(), family.getUpdatedAt());
    }

    // ── 공간 삭제 ───────────────────────────────────────────

    /**
     * owner 전용이고, <b>본인 외 active 멤버가 0명</b>이어야 합니다(FAMILY_007).
     *
     * <p><b>FREE 공간은 삭제할 수 없습니다(PLAN_006, 명세 2-6).</b> 지워도 그 자리에서 다시 생겨
     * "이름·암호 초기화"밖에 되지 않고, 분석 횟수를 리셋하는 통로가 됩니다.
     *
     * <p>유료 공간을 지우면 owner 에게 FREE 공간을 다시 만들어 줍니다(명세 2-7). 이 시점엔 owner 혼자라
     * <b>푸시 대상이 없습니다</b> — 다른 멤버는 각자 추방 시점에 이미 정리됐습니다. owner 본인 폰은 다음
     * GET /family/embeddings 에서 family_id 가 바뀐 걸 보고 로컬 임베딩을 정리합니다(명세 8-1).
     *
     * <p>[6단계] 결제가 붙으면 여기서 <b>구독 해지 API 를 먼저 부르고, 성공해야</b> 삭제합니다(명세 4-1).
     * 지금은 유료 공간이 개발용 API 로만 생기므로 해지할 구독이 없습니다.
     */
    @Transactional
    public void delete(Long userId) {
        Instant now = clock.instant();

        FamilyMembership myMembership = findMyActiveMembership(userId);
        requireOwner(myMembership);

        Family family = findAliveFamily(myMembership.getFamilyId());

        if (family.isFree()) {
            throw new BusinessException(ErrorCode.PLAN_006);
        }

        long activeCount = membershipRepository.countByFamilyIdAndStatus(family.getId(), ACTIVE);
        if (activeCount > 1) {
            throw new BusinessException(ErrorCode.FAMILY_007);
        }

        // 공간·owner 멤버십·별명·우리 집 암호 정리. 이 호출로 영속성 컨텍스트가 비워집니다
        spaceCloser.close(family, myMembership, now);

        freeSpaceProvisioner.provision(userId, Family.CreatedReason.PAID_SPACE_DELETED, now);
    }

    // ── 나가기 / 내보내기 ───────────────────────────────────

    /**
     * 본인을 지정하면 나가기(status='left'), owner 가 타인을 지정하면 내보내기('removed').
     *
     * <p><b>row 는 지우지 않습니다.</b> 남은 멤버에게 removed_user_ids 로 알려야 하므로
     * "예전에 멤버였다"는 사실이 남아 있어야 합니다.
     *
     * <p>owner 는 개별 탈퇴가 불가능합니다(FAMILY_005). 위임이 없으므로(명세 2-1) 전원 내보낸 뒤
     * DELETE /family 로 공간을 삭제하는 게 owner 가 빠져나가는 유일한 경로입니다.
     *
     * <p><b>나간·내보내진 사람에게 FREE 공간을 다시 만들어 줍니다</b>(명세 2-4). 잠긴 공간에서도 됩니다.
     * FREE 공간에서 빠져나온 경우(LEFT_FREE)는 한 주기에 두 번째부터 분석 횟수가 0회입니다 —
     * 강퇴도 같습니다. 강퇴를 빼면 둘이 서로 강퇴하는 것만으로 10회를 계속 다시 받을 수 있습니다.
     */
    @Transactional
    public void removeMember(Long userId, Long targetUserId) {
        Instant now = clock.instant();

        FamilyMembership myMembership = findMyActiveMembership(userId);
        Long familyId = myMembership.getFamilyId();

        FamilyMembership target = membershipRepository
                .findByFamilyIdAndUserIdAndStatus(familyId, targetUserId, ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_001));

        boolean isSelf = userId.equals(targetUserId);

        if (isSelf) {
            if (myMembership.isOwner()) {
                throw new BusinessException(ErrorCode.FAMILY_005);
            }
        } else if (!myMembership.isOwner()) {
            // 명세의 에러 목록엔 없지만, owner 도 본인도 아닌 요청을 통과시킬 수는 없습니다
            throw new BusinessException(ErrorCode.FAMILY_003);
        }

        // 아래 별명 삭제가 영속성 컨텍스트를 비우므로 플랜은 지금 읽어 둡니다
        boolean leavingFreeSpace = findAliveFamily(familyId).isFree();

        // ── 상태를 바꾸기 전에 푸시 대상을 먼저 모읍니다 (Phase 5) ──
        // 바꾼 뒤에 조회하면 나간 사람이 목록에서 빠져, 그 폰에 남의 임베딩이 그대로 남습니다.
        Set<Long> syncTargets = collectSyncTargets(familyId);

        if (isSelf) {
            target.leave();
        } else {
            target.remove();
        }

        // ── 별명 정리 ───────────────────────────────────────
        // 같은 공간 멤버가 아니게 되는 순간 보유 근거가 사라집니다. 양방향입니다 —
        // 그 사람이 붙인 별명도, 그 사람에게 붙은 별명도 함께 지웁니다.
        // membership row 와 달리 여기는 남길 이유가 없습니다(removed_user_ids 와 무관).
        // 이 호출이 위 상태 변경을 먼저 flush 하고(아래 FREE 공간 생성의 전제), 영속성 컨텍스트를 비웁니다.
        // 그래서 아래에서 target·myMembership 을 다시 만지지 않습니다.
        aliasRepository.deleteAllByFamilyIdAndUserId(familyId, targetUserId);

        // ── FREE 공간 재생성 (명세 2-4) ─────────────────────
        // 탈퇴 경로(WithdrawalService)에서는 부르지 않습니다 — 여기서만 명시적으로 부릅니다.
        freeSpaceProvisioner.provision(targetUserId,
                leavingFreeSpace ? Family.CreatedReason.LEFT_FREE : Family.CreatedReason.LEFT_PAID,
                now);

        // ── 알림함 ──────────────────────────────────────────
        // 대상은 "남은 멤버"입니다. 나간 본인은 자기가 나간 걸 알고, 내보낸 owner 도
        // 자기가 누른 버튼이라 알림을 받을 이유가 없습니다.
        // 자진 탈퇴(isSelf)면 userId == targetUserId 라 남은 전원이 받습니다.
        String targetName = userRepository.findById(targetUserId)
                .map(User::getDisplayName)
                .orElse("구성원");

        Set<Long> notifyTargets = new HashSet<>(syncTargets);
        notifyTargets.remove(targetUserId);
        notifyTargets.remove(userId);
        notifyTargets.forEach(memberId ->
                notificationService.create(Notification.memberLeft(memberId, targetName)));

        // ── 동기화 푸시 ─────────────────────────────────────
        // syncTargets 에는 방금 나간/강퇴된 사람이 포함돼 있습니다. 그 폰도 깨워야 합니다 —
        // GET /family/embeddings 의 family_id 가 새 FREE 공간으로 바뀐 걸 보고 로컬 임베딩을 전량 지웁니다(명세 8-1).
        eventPublisher.publishEvent(new FamilySyncEvent(
                syncTargets, FamilySyncEvent.Reason.MEMBER_REMOVED, familyId, now));

        log.debug("가족 구성 변경 — 동기화 대상 {}건, 알림 {}건 (familyId={}, FREE 공간에서 나감={})",
                syncTargets.size(), notifyTargets.size(), familyId, leavingFreeSpace);
    }

    // ── 멤버 별명 ───────────────────────────────────────────

    /**
     * 내 화면에서만 보이는 별명을 지정하거나 해제합니다.
     *
     * <p>owner 권한을 보지 않습니다 — 남의 데이터를 바꾸는 게 아니라 내 화면의 라벨입니다.
     * 대신 <b>대상이 같은 공간의 active 멤버</b>여야 합니다. 이게 없으면 아무 userId 나 넣어
     * 임의의 사용자에게 라벨을 붙일 수 있게 됩니다.
     *
     * <p>본인 지정은 막습니다. 화면에 쓸 자리가 없고, 허용하면 "내가 나를 부르는 이름"이라는
     * 의미 없는 상태가 생깁니다.
     *
     * <p>alias 가 null·공백이면 해제(row 삭제)입니다. <b>row 를 남기지 않는 이유</b>는
     * GET /family 가 유일한 소비처라서입니다. 만약 나중에 GET /family/embeddings 에 별명을
     * 싣게 되면 이 삭제를 <i>반드시</i> "alias = null 로 두고 row 유지"로 바꿔야 합니다 —
     * 그쪽 since 증분은 GREATEST(updated_at) 로 판정하는데, row 가 사라지면 최댓값이
     * 과거로 되돌아가 그 멤버가 영영 안 내려가고 폰에 옛 별명이 남습니다.
     *
     * <p>{@code saveAndFlush} 인 이유는 rename() 과 같습니다 — {@code @LastModifiedDate} 는
     * flush 시점에 찍혀서, 그냥 반환하면 변경 <i>전</i> updated_at 이 나갑니다.
     */
    @Transactional
    public FamilyDto.UpdateAliasResponse updateAlias(Long viewerUserId, Long targetUserId,
                                                     String rawAlias) {
        if (viewerUserId.equals(targetUserId)) {
            throw new BusinessException(ErrorCode.COMMON_002);
        }

        FamilyMembership myMembership = findMyActiveMembership(viewerUserId);
        Long familyId = myMembership.getFamilyId();

        membershipRepository.findByFamilyIdAndUserIdAndStatus(familyId, targetUserId, ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_001));

        String alias = normalizeAlias(rawAlias);

        var existing = aliasRepository
                .findByFamilyIdAndViewerUserIdAndTargetUserId(familyId, viewerUserId, targetUserId);

        if (alias == null) {
            existing.ifPresent(aliasRepository::delete);
            return new FamilyDto.UpdateAliasResponse(targetUserId, null, clock.instant());
        }

        // 조회와 insert 사이에 같은 사용자의 두 번째 요청이 끼어들면
        // uq_alias_family_viewer_target 이 잡습니다. 경합에서 진 쪽만 한 번 실패하고
        // 앱이 재시도하면 update 경로로 붙으므로 별도 재시도 로직을 두지 않았습니다
        // (Device 의 uq_devices_user_push_token 과 같은 판단입니다).
        FamilyMemberAlias row = existing.orElseGet(
                () -> FamilyMemberAlias.of(familyId, viewerUserId, targetUserId, alias));
        row.rename(alias);

        FamilyMemberAlias saved = aliasRepository.saveAndFlush(row);

        return new FamilyDto.UpdateAliasResponse(
                targetUserId, saved.getAlias(), saved.getUpdatedAt());
    }

    /** 앞뒤 공백을 털고, 남은 게 없으면 해제로 봅니다 */
    private String normalizeAlias(String rawAlias) {
        if (rawAlias == null) {
            return null;
        }
        String trimmed = rawAlias.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    // ── 내부 ────────────────────────────────────────────────

    /**
     * 상태 변경 <b>전에</b> 호출해야 합니다. 이 시점의 active 멤버 전원이 대상이고,
     * 여기엔 곧 나갈 본인·강퇴당할 사람도 포함됩니다 — 그 폰들도 로컬 임베딩을 지워야 하므로.
     */
    private Set<Long> collectSyncTargets(Long familyId) {
        return membershipRepository.findByFamilyIdAndStatusOrderByJoinedAtAsc(familyId, ACTIVE)
                .stream()
                .map(FamilyMembership::getUserId)
                .collect(Collectors.toCollection(HashSet::new));
    }

    private FamilyMembership findMyActiveMembership(Long userId) {
        return membershipRepository.findByUserIdAndStatus(userId, ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_002));
    }

    /**
     * 소프트 삭제된 공간은 없는 것으로 취급합니다.
     *
     * <p>삭제 시 owner 멤버십도 removed 로 바뀌므로 정상 흐름에서는 여기 도달하지 않습니다.
     * 둘 중 하나만 처리되는 상황을 대비한 방어입니다.
     */
    private Family findAliveFamily(Long familyId) {
        return familyRepository.findByIdAndDeletedAtIsNull(familyId)
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_002));
    }

    private void requireOwner(FamilyMembership membership) {
        if (!membership.isOwner()) {
            throw new BusinessException(ErrorCode.FAMILY_003);
        }
    }

    /**
     * members[] 조립. 쿼리는 멤버십·유저·보이스프린트·별명·번호 공유 동의 <b>5번으로 고정</b>입니다.
     * 멤버마다 조회하면 정원이 큰 공간에서 30번 넘게 나갑니다.
     *
     * <p>별명 조회에 {@code myUserId} 가 viewer 로 들어가는 게 이 메서드의 핵심 제약입니다.
     * 이 조건이 빠지면 예외 하나 없이 전원의 별명이 응답에 실립니다 —
     * 대상 본인에게 "누가 나를 뭐라고 부르는지"가 노출되는 형태라 테스트로 고정해 두세요.
     *
     * <p><b>전화번호는 PHONE_SHARING 에 동의한 멤버만</b> 채웁니다. 동의 확인 없이
     * {@code user.getPhoneNumber()} 를 그대로 실으면 동의 없는 제3자 제공이 됩니다(법 제17조).
     * 이 조건도 테스트로 고정해 두었습니다(FamilyServicePhoneNumberTest).
     *
     * <p>플랜 요약(plan_tier · max_members · locked)은 멤버십 261212 에서 붙었습니다(명세 8-2).
     */
    private FamilyDto.FamilyResponse buildFamilyResponse(Family family, Long myUserId) {
        List<FamilyMembership> memberships =
                membershipRepository.findByFamilyIdAndStatusOrderByJoinedAtAsc(family.getId(), ACTIVE);

        int maxMembers = planProperties.maxMembers(family.getPlanTier());

        List<Long> userIds = memberships.stream().map(FamilyMembership::getUserId).toList();

        // IN 절에 빈 컬렉션이 들어가면 DB 에 따라 문법 오류가 납니다.
        // 정상 흐름에선 최소 본인 1명이라 비지 않지만, 조립부가 조용히 터지면 원인 찾기가 어렵습니다.
        if (userIds.isEmpty()) {
            return new FamilyDto.FamilyResponse(
                    family.getId(), family.getName(), null, List.of(),
                    family.getPlanTier(), maxMembers, family.isLocked(), family.getCreatedAt());
        }

        Map<Long, User> users = userRepository.findAllById(userIds).stream()
                .collect(Collectors.toMap(User::getId, Function.identity()));

        Set<Long> registered = Set.copyOf(voiceprintRepository.findRegisteredUserIds(userIds));

        // 번호 공유에 동의한 멤버. 동의 기록이 없는 계정은 여기 없고 번호가 null 로 나갑니다.
        Set<Long> phoneSharing = Set.copyOf(userAgreementRepository
                .findAgreedUserIds(userIds, UserAgreement.Type.PHONE_SHARING));

        // viewer = 응답을 받는 사람. 여기가 별명이 단방향으로 유지되는 유일한 지점입니다.
        Map<Long, String> aliases = aliasRepository
                .findByFamilyIdAndViewerUserId(family.getId(), myUserId).stream()
                .collect(Collectors.toMap(
                        FamilyMemberAlias::getTargetUserId, FamilyMemberAlias::getAlias));

        List<FamilyDto.Member> members = memberships.stream()
                .map(membership -> {
                    Long memberId = membership.getUserId();
                    User user = users.get(memberId);
                    return new FamilyDto.Member(
                            memberId,
                            user == null ? null : user.getDisplayName(),
                            aliases.get(memberId),
                            user != null && phoneSharing.contains(memberId)
                                    ? user.getPhoneNumber() : null,
                            membership.getMemberRole(),
                            registered.contains(memberId),
                            membership.getJoinedAt());
                })
                .toList();

        FamilyMembership.Role myRole = memberships.stream()
                .filter(membership -> membership.getUserId().equals(myUserId))
                .findFirst()
                .map(FamilyMembership::getMemberRole)
                .orElse(null);

        return new FamilyDto.FamilyResponse(
                family.getId(), family.getName(), myRole, members,
                family.getPlanTier(), maxMembers, family.isLocked(), family.getCreatedAt());
    }
}