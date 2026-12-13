package com.isfam.domain.family.service;

import com.isfam.common.error.BusinessException;
import com.isfam.common.error.ErrorCode;
import com.isfam.domain.auth.entity.User;
import com.isfam.domain.auth.entity.UserAgreement;
import com.isfam.domain.auth.repository.UserAgreementRepository;
import com.isfam.domain.auth.repository.UserRepository;
import com.isfam.domain.family.dto.InvitationDto;
import com.isfam.domain.family.entity.Family;
import com.isfam.domain.family.entity.FamilyMembership;
import com.isfam.domain.family.repository.FamilyMemberAliasRepository;
import com.isfam.domain.family.repository.FamilyMembershipRepository;
import com.isfam.domain.family.repository.FamilyRepository;
import com.isfam.domain.membership.config.PlanProperties;
import com.isfam.domain.notification.entity.Notification;
import com.isfam.domain.notification.service.NotificationService;
import com.isfam.infra.push.event.FamilySyncEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;

/**
 * 초대 링크 발급·수락.
 *
 * <p>코드는 <b>공간당 1개, 재사용형</b>입니다. 한 링크로 온 가족이 각자 수락하며
 * "이미 사용된 코드" 검사는 없습니다. 코드가 죽는 경우는 세 가지뿐입니다 —
 * 회전(POST), 비활성화(DELETE), 72시간 만료.
 *
 * <p><b>GET 과 POST 의 차이가 이 도메인의 핵심입니다.</b> service-flow.md 12장이
 * "초대 화면 진입 시 POST 호출"을 자주 틀리는 지점으로 꼽습니다. 화면을 열 때마다 회전하면
 * 방금 카톡으로 보낸 링크가 죽어서, 받는 쪽에는 "만료된 초대예요"만 뜹니다.
 * 서버가 막을 수 있는 실수는 아니라 문서와 주석으로 계속 표시해 둡니다.
 *
 * <p><b>음성 공유 동의는 여기서 받지 않습니다.</b> 가입 때 받은 동의(user_agreements.VOICE_SHARING)로
 * 수락하는 순간 공유를 켭니다. 동의 이력도 가입 때 이미 남아 있어 여기서 새로 기록하지 않습니다.
 *
 * <p><b>멤버십 기능명세 261212 — 모든 사용자가 이미 공간을 가진 채로 수락합니다.</b>
 * 수락하는 사람의 현재 공간을 <b>같은 트랜잭션에서</b> 정리하거나 빠져나온 뒤 합류시킵니다(명세 2-5).
 * "먼저 나가고 수락"은 성립하지 않습니다 — 나가는 순간 FREE 공간이 다시 생기기 때문입니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InvitationService {

    private static final FamilyMembership.Status ACTIVE = FamilyMembership.Status.ACTIVE;

    private final FamilyRepository familyRepository;
    private final FamilyMembershipRepository membershipRepository;
    private final UserRepository userRepository;
    private final UserAgreementRepository userAgreementRepository;
    private final InviteCodeGenerator inviteCodeGenerator;
    private final NotificationService notificationService;
    private final ApplicationEventPublisher eventPublisher;
    private final FamilyMemberAliasRepository aliasRepository;
    private final FamilySpaceCloser spaceCloser;
    private final PlanProperties planProperties;
    private final Clock clock;

    /** 명세 [정책] 만료 72시간 */
    @Value("${isfam.invite.code-ttl-hours:72}")
    private long codeTtlHours;

    /** 딥링크 도메인. 운영/스테이징에서 달라지므로 하드코딩하지 않습니다 */
    @Value("${isfam.invite.link-format:https://isfam.app/i/%s}")
    private String linkFormat;

    @Value("${isfam.invite.qr-url-format:https://isfam.app/qr/%s.png}")
    private String qrUrlFormat;

    /** 초대 수락 시 지금 공간을 어떻게 떠나는가 (명세 2-5 표) */
    enum Departure {
        /** 지금 속한 공간이 없음 — 정상 흐름에서는 생기지 않는 방어 경로 */
        NONE,
        /** FREE 공간에 혼자(owner) — 그 공간을 정리하고 합류 */
        CLOSE_SOLO_FREE,
        /** FREE 공간의 멤버 — 나만 빠지고 합류. 공간은 owner 에게 남음 */
        LEAVE_FREE
    }

    // ── 초대 링크 조회 ──────────────────────────────────────

    /**
     * 초대 화면 진입 시 호출됩니다. <b>여기서는 절대 코드를 만들지 않습니다.</b>
     *
     * <p>코드가 없거나 만료·비활성이면 200 + 전 필드 null 입니다. 404 가 아닌 이유는
     * "공간은 있는데 링크가 없는 상태"가 정상 상태이기 때문입니다 — 앱은 이걸 받아
     * "초대 링크 만들기" 버튼을 띄웁니다.
     */
    @Transactional(readOnly = true)
    public InvitationDto.InviteCodeResponse getInviteCode(Long userId) {
        Instant now = clock.instant();

        FamilyMembership myMembership = findMyActiveMembership(userId);
        Family family = findAliveFamily(myMembership.getFamilyId());

        return family.hasActiveInviteCode(now)
                ? toInviteCodeResponse(family)
                : InvitationDto.InviteCodeResponse.inactive();
    }

    // ── 초대 링크 발급(회전) ────────────────────────────────

    /**
     * "링크 새로 만들기" 버튼 전용. 기존 코드를 즉시 무효화하고 새로 발급합니다.
     *
     * <p><b>owner 전용이 아닙니다.</b> 명세의 권한이 "status=active 멤버"입니다.
     *
     * <p><b>FREE 공간도 발급할 수 있습니다</b>(멤버십 261212 — FREE 정원 2명). 대신
     * <ul>
     *   <li>잠긴 공간이면 PLAN_003 (명세 7-2)</li>
     *   <li>정원이 이미 찼으면 FAMILY_006 — FREE 에서 3번째 사람을 부르려는 경우. 앱은 이걸 받아
     *       요금제 선택 화면으로 유도합니다(명세 2-3)</li>
     * </ul>
     */
    @Transactional
    public InvitationDto.InviteCodeResponse issueInviteCode(Long userId) {
        Instant now = clock.instant();

        FamilyMembership myMembership = findMyActiveMembership(userId);
        Family family = findAliveFamily(myMembership.getFamilyId());

        if (family.isLocked()) {
            throw new BusinessException(ErrorCode.PLAN_003);
        }

        long activeCount = membershipRepository.countByFamilyIdAndStatus(family.getId(), ACTIVE);
        if (activeCount >= planProperties.maxMembers(family.getPlanTier())) {
            throw new BusinessException(ErrorCode.FAMILY_006);
        }

        family.rotateInviteCode(
                inviteCodeGenerator.generate(), now, Duration.ofHours(codeTtlHours));

        return toInviteCodeResponse(family);
    }

    // ── 초대 링크 비활성화 ──────────────────────────────────

    /** owner 전용(FAMILY_003). families.invite_code=null 로 만들어 링크를 죽입니다 */
    @Transactional
    public void deactivateInviteCode(Long userId) {
        FamilyMembership myMembership = findMyActiveMembership(userId);
        requireOwner(myMembership);

        findAliveFamily(myMembership.getFamilyId()).deactivateInviteCode();
    }

    // ── 초대 미리보기 ───────────────────────────────────────

    /**
     * 딥링크 진입 직후, <b>로그인 전에</b> 호출됩니다.
     *
     * <p>없는 코드는 404, 만료·비활성은 410 으로 갈립니다(둘 다 INVITE_001).
     */
    @Transactional(readOnly = true)
    public InvitationDto.PreviewResponse preview(String rawCode) {
        Instant now = clock.instant();

        Family family = familyRepository
                .findByInviteCodeAndDeletedAtIsNull(InviteCodeGenerator.normalize(rawCode))
                .orElseThrow(() -> new BusinessException(ErrorCode.INVITE_001));

        requireActiveInviteCode(family, now);

        long memberCount = membershipRepository.countByFamilyIdAndStatus(family.getId(), ACTIVE);

        return new InvitationDto.PreviewResponse(
                family.getInviteCode(),
                family.getName(),
                (int) memberCount,
                family.getInviteCodeExpiresAt());
    }

    // ── 초대 수락 ───────────────────────────────────────────

    /**
     * 가입 또는 로그인을 마친 뒤 호출됩니다.
     *
     * <p><b>검사 순서</b> (명세 2-5)
     * <ol>
     *   <li>코드 유효성 (404 / 410 INVITE_001)</li>
     *   <li>이미 이 공간의 active 멤버인가 (409 INVITE_002)</li>
     *   <li>대상 공간이 잠금 상태인가 (409 PLAN_003)</li>
     *   <li>내 현재 공간에서 떠날 수 있는가 (409 FAMILY_004)
     *     <ul>
     *       <li>유료 공간(잠금 포함) 소속 → 막음. 먼저 나가거나(멤버) 공간을 정리(owner)해야 함</li>
     *       <li>FREE 공간 owner 인데 멤버가 있음 → 막음. 멤버를 먼저 내보내야 함</li>
     *     </ul>
     *   </li>
     *   <li>정원 (409 FAMILY_006) — 대상 공간의 <b>현재 플랜</b> 기준</li>
     *   <li>내 현재 공간 정리(혼자인 FREE) 또는 나만 빠지기(FREE 멤버) → 합류</li>
     * </ol>
     * 2 가 4 보다 먼저여야 합니다. 이미 이 공간 멤버인 사람에게 "지금 공간을 먼저 정리해 주세요"가
     * 나가면, 지금 있는 그 공간에 다시 들어가려고 나가라는 안내가 됩니다.
     *
     * <p><b>6 은 5 를 통과한 뒤에만 합니다.</b> 정원에 걸렸는데 내 공간이 이미 지워졌으면 안 되기 때문입니다.
     * 같은 트랜잭션이라 이후 단계가 실패해도 정리까지 함께 롤백됩니다.
     *
     * <p>수락 후 앱은 {@code GET /family/embeddings} 를 since 없이 전량 호출하고
     * {@code sync_trigger: "joined"} 로 기록합니다. family_id 가 바뀌므로 앱은 그 전에 로컬 임베딩을 전량 지웁니다(명세 8-1).
     */
    @Transactional
    public InvitationDto.AcceptResponse accept(Long userId, String rawCode) {
        Instant now = clock.instant();

        // ── 1. 대상 공간 · 내 공간을 id 오름차순으로 잠금 ──
        // 정원 검사(대상)와 정리·이탈(내 공간) 동안 다른 요청이 끼어들지 못하게 둘 다 잠급니다.
        // 순서를 id 로 고정하는 이유는 FamilyRepository.findAliveByIdForUpdate 주석 — 서로의 초대를
        // 동시에 수락하면 반대 순서로 잠가 데드락이 납니다.
        String code = InviteCodeGenerator.normalize(rawCode);
        Long targetFamilyId = familyRepository.findAliveIdByInviteCode(code)
                .orElseThrow(() -> new BusinessException(ErrorCode.INVITE_001));

        FamilyMembership current = membershipRepository.findByUserIdAndStatus(userId, ACTIVE).orElse(null);
        Long currentFamilyId = current == null ? null : current.getFamilyId();

        LockedFamilies locked = lockInIdOrder(targetFamilyId, currentFamilyId);
        Family target = locked.target();
        Family currentFamily = locked.current();

        // 잠그기 전에 코드가 회전·비활성화됐을 수 있습니다 — 잠근 뒤 값으로 다시 확인합니다
        if (!code.equals(target.getInviteCode())) {
            throw new BusinessException(ErrorCode.INVITE_001);
        }
        requireActiveInviteCode(target, now);

        // 아래에서 영속성 컨텍스트가 비워질 수 있어(별명 벌크 삭제) 필요한 값은 먼저 꺼내 둡니다
        String targetFamilyName = target.getName();
        int targetCapacity = planProperties.maxMembers(target.getPlanTier());

        // ── 2. 이미 이 공간 멤버 ─────────────────────────────
        boolean alreadyActiveHere = membershipRepository.findByFamilyIdAndUserId(targetFamilyId, userId)
                .map(FamilyMembership::isActive)
                .orElse(false);
        if (alreadyActiveHere) {
            throw new BusinessException(ErrorCode.INVITE_002);
        }

        // ── 3. 대상 공간 잠금 ────────────────────────────────
        if (target.isLocked()) {
            throw new BusinessException(ErrorCode.PLAN_003);
        }

        // ── 4. 내 현재 공간 ──────────────────────────────────
        Departure departure = decideDeparture(current, currentFamily);

        // ── 5. 정원 ──────────────────────────────────────────
        long activeCount = membershipRepository.countByFamilyIdAndStatus(targetFamilyId, ACTIVE);
        if (activeCount >= targetCapacity) {
            throw new BusinessException(ErrorCode.FAMILY_006);
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.AUTH_009));
        String displayName = user.getDisplayName();

        // ── 6. 지금 공간 떠나기 ──────────────────────────────
        switch (departure) {
            case NONE -> {
                // 방어 경로. 떠날 공간이 없으면 바로 합류합니다
            }
            case CLOSE_SOLO_FREE ->
                // 공간·owner 멤버십·별명·우리 집 암호 정리. FREE 공간을 다시 만들지 않습니다(명세 2-4)
                    spaceCloser.close(currentFamily, current, now);
            case LEAVE_FREE -> leaveFreeSpace(current, displayName, now);
        }

        // [구현 규칙] 정리 결과를 먼저 DB 에 반영한 뒤 새 멤버십을 저장합니다(명세 2-5).
        // Hibernate 는 flush 때 INSERT 를 UPDATE 보다 먼저 실행하므로, 이게 없으면 새 멤버십 INSERT 가
        // 아직 ACTIVE 로 남은 이전 멤버십과 함께 uq_membership_active_user 에 걸립니다.
        membershipRepository.flush();

        // ── 합류 ─────────────────────────────────────────────
        // 가입 때 받은 동의의 받는 사람이 "내가 참여하는 가족 공간의 현재 및 향후 구성원"이라,
        // 수락하는 순간 이 공간이 그 대상이 됩니다. 공유 시작 시각 = 참여 시각입니다.
        // 동의 행이 없으면 null 로 두고 배포하지 않습니다(EmbeddingSyncService 게이팅).
        Instant voiceSharingConsentedAt = userAgreementRepository
                .existsByUserIdAndAgreementTypeAndAgreedTrue(userId, UserAgreement.Type.VOICE_SHARING)
                ? now : null;

        // 위 정리에서 컨텍스트가 비워졌을 수 있어 여기서 다시 읽습니다.
        // status 를 안 보고 조회합니다 — 나갔던 사람이 다시 들어오는 경로가 여기입니다.
        FamilyMembership membership = membershipRepository.findByFamilyIdAndUserId(targetFamilyId, userId)
                .map(found -> {
                    found.rejoin(voiceSharingConsentedAt, now);
                    return found;
                })
                .orElseGet(() -> FamilyMembership.join(
                        targetFamilyId, userId, voiceSharingConsentedAt, now));

        try {
            membership = membershipRepository.saveAndFlush(membership);
        } catch (DataIntegrityViolationException e) {
            // 위 검사와 flush 사이에 다른 요청이 끼어든 경우.
            // 부분 유니크 인덱스(uq_membership_active_user)가 잡아줍니다.
            throw new BusinessException(ErrorCode.FAMILY_004);
        }

        // ── 동기화 대상 ─────────────────────────────────────
        // 방금 들어온 본인을 포함합니다. 기존 멤버는 새 멤버의 임베딩을, 새 멤버는
        // 가족 전원의 임베딩을 받아야 하므로 양쪽 다 깨워야 합니다.
        Set<Long> syncTargets = collectSyncTargets(targetFamilyId);

        // ── 알림함 ──────────────────────────────────────────
        // 본인은 제외합니다. 방금 수락 버튼을 누른 사람에게 "참여했어요" 알림은 소음입니다.
        Set<Long> notifyTargets = new HashSet<>(syncTargets);
        notifyTargets.remove(userId);
        notifyTargets.forEach(memberId ->
                notificationService.create(Notification.memberJoined(memberId, displayName)));

        // ── 동기화 푸시 ─────────────────────────────────────
        // 커밋 후에 발송됩니다. 여기서 FCM 을 직접 부르면 정원 검사를 위해 잡아둔
        // 공간 행 잠금이 네트워크 왕복 동안 유지됩니다.
        eventPublisher.publishEvent(new FamilySyncEvent(
                syncTargets, FamilySyncEvent.Reason.MEMBER_JOINED, targetFamilyId, now));

        log.debug("초대 수락 — 동기화 대상 {}건, 알림 {}건 (familyId={}, userId={}, 떠난 방식={})",
                syncTargets.size(), notifyTargets.size(), targetFamilyId, userId, departure);

        return new InvitationDto.AcceptResponse(
                targetFamilyId,
                targetFamilyName,
                userId,
                displayName,
                membership.getMemberRole(),
                membership.getStatus(),
                membership.getJoinedAt());
    }

    // ── 내부 ────────────────────────────────────────────────

    /** 잠근 대상 공간과 내 현재 공간. 내 공간이 없으면(방어 경로) current 는 null */
    record LockedFamilies(Family target, Family current) {
    }

    /**
     * 두 공간을 <b>id 오름차순</b>으로 잠급니다.
     *
     * <p>A 가 B 공간 초대를, B 가 A 공간 초대를 동시에 수락하면 각자 "대상 → 내 공간"으로 잠글 때 서로 반대
     * 순서가 되어 PostgreSQL 이 한쪽을 데드락으로 끊습니다(사용자에게 500). 어느 요청이든 작은 id 부터
     * 잠그면 두 번째 요청은 첫 번째가 끝날 때까지 기다리기만 합니다.
     *
     * <p>대상 공간이 그 사이 삭제됐으면 INVITE_001 입니다. 내 공간이 없으면 null 로 두고
     * {@link #decideDeparture} 가 방어 경로로 처리합니다.
     */
    LockedFamilies lockInIdOrder(Long targetFamilyId, Long currentFamilyId) {
        if (currentFamilyId == null || currentFamilyId.equals(targetFamilyId)) {
            Family target = lockTarget(targetFamilyId);
            return new LockedFamilies(target, currentFamilyId == null ? null : target);
        }

        if (currentFamilyId < targetFamilyId) {
            Family current = familyRepository.findAliveByIdForUpdate(currentFamilyId).orElse(null);
            return new LockedFamilies(lockTarget(targetFamilyId), current);
        }

        Family target = lockTarget(targetFamilyId);
        Family current = familyRepository.findAliveByIdForUpdate(currentFamilyId).orElse(null);
        return new LockedFamilies(target, current);
    }

    private Family lockTarget(Long targetFamilyId) {
        return familyRepository.findAliveByIdForUpdate(targetFamilyId)
                .orElseThrow(() -> new BusinessException(ErrorCode.INVITE_001));
    }

    /**
     * 명세 2-5 의 "내 현재 상태별 처리" 표.
     *
     * <p>유료 공간 판정에는 <b>잠긴 공간도 포함</b>됩니다 — 잠금 중에도 plan_tier 는 마지막 유료 플랜입니다(명세 7-1).
     * 잠긴 공간의 멤버는 먼저 나가면(FREE 공간 생성) 그 FREE 공간을 정리하며 합류할 수 있습니다.
     */
    Departure decideDeparture(FamilyMembership current, Family currentFamily) {
        if (current == null || currentFamily == null) {
            return Departure.NONE;
        }

        if (currentFamily.isPaid()) {
            throw new BusinessException(ErrorCode.FAMILY_004, current.isOwner()
                    ? "지금 가족 공간을 정리한 뒤에 참여할 수 있어요"
                    : "지금 가족 공간에서 나간 뒤에 참여할 수 있어요");
        }

        if (!current.isOwner()) {
            return Departure.LEAVE_FREE;
        }

        long activeCount = membershipRepository.countByFamilyIdAndStatus(currentFamily.getId(), ACTIVE);
        if (activeCount > 1) {
            throw new BusinessException(ErrorCode.FAMILY_004,
                    "지금 가족 공간의 구성원을 먼저 내보내 주세요");
        }
        return Departure.CLOSE_SOLO_FREE;
    }

    /**
     * FREE 공간의 멤버가 초대를 수락해 그 공간을 떠납니다. <b>FREE 공간을 다시 만들지 않습니다</b> —
     * 바로 새 공간에 합류하기 때문입니다(명세 2-4).
     *
     * <p>나가기(FamilyService.removeMember)와 같은 정리를 합니다 — 멤버십 left, 별명 양방향 삭제,
     * 남은 멤버에게 member_left 알림, 동기화 푸시. 동기화 대상은 상태 변경 <b>전에</b> 모읍니다.
     * 이게 빠지면 예전 공간의 owner 폰에 떠난 사람의 임베딩이 남습니다.
     *
     * <p>끝나면 별명 벌크 삭제로 영속성 컨텍스트가 비워집니다.
     */
    private void leaveFreeSpace(FamilyMembership current, String displayName, Instant now) {
        Long oldFamilyId = current.getFamilyId();
        Long userId = current.getUserId();

        Set<Long> oldSyncTargets = collectSyncTargets(oldFamilyId);

        current.leave();
        aliasRepository.deleteAllByFamilyIdAndUserId(oldFamilyId, userId);

        oldSyncTargets.stream()
                .filter(memberId -> !memberId.equals(userId))
                .forEach(memberId ->
                        notificationService.create(Notification.memberLeft(memberId, displayName)));

        eventPublisher.publishEvent(new FamilySyncEvent(
                oldSyncTargets, FamilySyncEvent.Reason.MEMBER_REMOVED, oldFamilyId, now));
    }

    /** 방금 들어온 본인까지 포함한 active 멤버 전원 */
    private Set<Long> collectSyncTargets(Long familyId) {
        Set<Long> targets = new HashSet<>();
        membershipRepository.findByFamilyIdAndStatusOrderByJoinedAtAsc(familyId, ACTIVE)
                .forEach(membership -> targets.add(membership.getUserId()));
        return targets;
    }

    /** 코드는 있는데 만료·비활성이면 410 입니다. 404 는 코드 자체를 못 찾은 경우 */
    private void requireActiveInviteCode(Family family, Instant now) {
        if (!family.hasActiveInviteCode(now)) {
            throw new BusinessException(ErrorCode.INVITE_001, HttpStatus.GONE);
        }
    }

    private FamilyMembership findMyActiveMembership(Long userId) {
        return membershipRepository.findByUserIdAndStatus(userId, ACTIVE)
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_002));
    }

    private Family findAliveFamily(Long familyId) {
        return familyRepository.findByIdAndDeletedAtIsNull(familyId)
                .orElseThrow(() -> new BusinessException(ErrorCode.FAMILY_002));
    }

    private void requireOwner(FamilyMembership membership) {
        if (!membership.isOwner()) {
            throw new BusinessException(ErrorCode.FAMILY_003);
        }
    }

    private InvitationDto.InviteCodeResponse toInviteCodeResponse(Family family) {
        String code = family.getInviteCode();
        return new InvitationDto.InviteCodeResponse(
                code,
                linkFormat.formatted(code),
                qrUrlFormat.formatted(code),
                family.getInviteCodeExpiresAt(),
                family.getInviteCodeRotatedAt());
    }
}