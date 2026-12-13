package com.isfam.domain.family.entity;

import com.isfam.common.entity.BaseTimeEntity;
import com.isfam.domain.membership.entity.PlanTier;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Duration;
import java.time.Instant;

/**
 * 가족 공간.
 *
 * <p><b>삭제는 소프트 삭제입니다.</b> 명세는 "families row 삭제"라고 쓰여 있지만
 * ERD 에 {@code family_memberships.family_id > families.id} 참조가 있고,
 * 같은 문장이 "owner 멤버십 status='removed'" 로 멤버십 row 를 남기라고 요구합니다.
 * 부모를 지우면서 자식을 남길 수는 없어서 {@code deleted_at} 을 추가했습니다.
 * 멤버십 이력이 그대로 남아야 Phase 5 의 {@code removed_user_ids} 계산이 안전합니다.
 *
 * <p>따라서 <b>모든 조회에 {@code deletedAt IS NULL} 이 붙어야 합니다.</b>
 * 빠뜨리면 삭제된 공간이 GET /family 에 다시 나타납니다.
 *
 * <p><b>멤버십 기능명세 261212 — 모든 사용자는 항상 공간 하나에 속합니다.</b>
 * 가입할 때 서버가 FREE 공간을 만들고({@link #createDefault}), 공간을 잃으면 그 자리에서 다시 만듭니다.
 * 앱이 공간을 만드는 경로(POST /family)는 없어졌습니다. 유료로 바꿔도 새 공간을 만들지 않고
 * 이 행의 {@link #planTier} 만 바꿉니다.
 *
 * <p><b>정원은 {@link #planTier} 로 계산합니다.</b> {@code max_members} 컬럼은 NOT NULL 이라
 * 매핑만 남겨 두었고 읽지 않습니다 — {@code PlanProperties.maxMembers(planTier)} 를 쓰세요.
 */
@Getter
@Entity
@Table(name = "families")
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Family extends BaseTimeEntity {

    /**
     * <b>더 이상 정원 판정에 쓰지 않습니다</b>(명세 1-3 구현 규칙). {@code max_members} 컬럼이
     * NOT NULL 이라 INSERT 할 때 채우는 용도로만 남겼습니다.
     */
    @Deprecated
    public static final int LEGACY_MAX_MEMBERS = 8;

    /** 앱 입력 상한과 같습니다(명세 2-2). 닉네임이 길면 잘립니다 */
    public static final int DEFAULT_NAME_MAX_LENGTH = 20;

    /**
     * 이 공간이 왜 생겼는가 (명세 2-4).
     *
     * <p>{@link #LEFT_FREE} 가 핵심입니다 — FREE 공간에서 빠져나와 받은 공간이 한 주기에 두 번째면
     * 분석 횟수를 0회로 줍니다. 10회를 다 쓴 FREE 공간에서 나가 새 공간으로 10회를 다시 받는 걸 막습니다.
     * 나머지 값은 그 판정에 쓰이지 않지만, 공간이 어떻게 생겼는지 추적할 수 있게 남깁니다.
     *
     * <p>DB CHECK 는 {@code db/membership-1.sql} 의 {@code ck_families_created_reason} 입니다.
     */
    public enum CreatedReason {
        /** 회원가입 */
        SIGNUP,
        /** 유료(잠금 포함) 공간에서 나가거나 강퇴됨 */
        LEFT_PAID,
        /** FREE 공간에서 나가거나 강퇴됨 — 주기당 1번만 10회 */
        LEFT_FREE,
        /** 다운그레이드로 내보내짐 (8단계) */
        REMOVED_BY_DOWNGRADE,
        /** owner 가 유료 공간을 삭제함 */
        PAID_SPACE_DELETED,
        /** 잠금 6개월 자동 정리 (7단계) */
        CLEANUP,
        /** 멤버십 이전에 POST /family 로 만든 공간 (마이그레이션이 채움) */
        LEGACY
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 50)
    private String name;

    /**
     * 공간을 만든 사람 = owner. <b>위임이 없으므로 바뀌지 않습니다</b>(명세 2-1).
     * FREE 공간의 분석 횟수 기준일(가입일)을 이 사람에게서 가져옵니다(명세 5-3).
     */
    @Column(name = "created_by_user_id", nullable = false)
    private Long createdByUserId;

    /** 읽지 않습니다 — {@link #LEGACY_MAX_MEMBERS} 참고 */
    @Deprecated
    @Column(name = "max_members", nullable = false)
    private int maxMembers;

    /**
     * 현재 적용 중인 플랜. 잠금 중에도 <b>마지막 유료 플랜을 그대로 둡니다</b>(명세 7-1) —
     * FREE 로 바꾸면 초대 수락에서 "유료 공간"으로 판정되지 않습니다.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "plan_tier", nullable = false, length = 10)
    private PlanTier planTier;

    /**
     * 잠금 시작 시각. null 이면 잠금 아님. 7단계(결제 보류·만료)에서 채웁니다.
     * 잠긴 공간은 분석·초대·위험 공유·우리 집 암호가 막힙니다(PLAN_003).
     */
    @Column(name = "locked_at")
    private Instant lockedAt;

    /** nullable — 마이그레이션 전 행 대비. 새로 만드는 공간은 항상 채웁니다 */
    @Enumerated(EnumType.STRING)
    @Column(name = "created_reason", length = 30)
    private CreatedReason createdReason;

    /**
     * 공간당 1개. null 이면 초대 비활성입니다.
     *
     * <p><b>재사용형입니다.</b> 한 링크로 온 가족이 각자 수락하므로 수락해도 소모되지 않고,
     * "이미 사용된 코드" 검사도 없습니다. 코드를 죽이는 경로는 회전(POST)과 비활성화(DELETE) 둘뿐입니다.
     *
     * <p>{@code unique} 는 발급 시 중복 회피의 최종 방어선입니다.
     * {@link com.isfam.domain.family.service.InviteCodeGenerator} 가 사전 조회로 걸러도
     * 동시 발급에서는 여기까지 와야 막힙니다.
     */
    @Column(name = "invite_code", unique = true, length = 16)
    private String inviteCode;

    /** 발급 후 72시간. null 이면 만료 판정 자체가 불가능하므로 코드도 없는 것으로 취급합니다 */
    @Column(name = "invite_code_expires_at")
    private Instant inviteCodeExpiresAt;

    @Column(name = "invite_code_rotated_at")
    private Instant inviteCodeRotatedAt;

    /** null 이면 살아 있는 공간. 명세의 "families row 삭제"를 이걸로 대신합니다 */
    @Column(name = "deleted_at")
    private Instant deletedAt;

    @SuppressWarnings("deprecation")
    private Family(String name, Long createdByUserId, CreatedReason createdReason) {
        this.name = name;
        this.createdByUserId = createdByUserId;
        this.maxMembers = LEGACY_MAX_MEMBERS;
        this.planTier = PlanTier.FREE;
        this.createdReason = createdReason;
    }

    /**
     * FREE 기본 공간. <b>서버만 부릅니다</b>({@code FreeSpaceProvisioner}).
     * 별도 타입 없이 families 한 행이고 플랜이 FREE 일 뿐입니다(명세 2-2).
     */
    public static Family createDefault(String name, Long ownerUserId, CreatedReason reason) {
        return new Family(name, ownerUserId, reason);
    }

    /** 닉네임 기반 기본 이름. 형식은 앱과 협의 중이라 한 곳에 모아 둡니다 */
    public static String defaultNameOf(String displayName) {
        String base = (displayName == null || displayName.isBlank() ? "우리" : displayName.trim()) + "의 가족";
        return base.length() <= DEFAULT_NAME_MAX_LENGTH ? base : base.substring(0, DEFAULT_NAME_MAX_LENGTH);
    }

    public void rename(String name) {
        this.name = name;
    }

    // ── 플랜 ────────────────────────────────────────────────

    /**
     * 플랜 변경. 새 공간을 만들지 않고 이 행만 바꿉니다(명세 2-1).
     * 멤버·별명·암호·초대 코드는 그대로입니다.
     */
    public void changePlan(PlanTier planTier) {
        this.planTier = planTier;
    }

    public boolean isFree() {
        return planTier == PlanTier.FREE;
    }

    /** 잠금 공간도 유료로 봅니다 — 초대 수락의 "유료 공간" 판정(명세 2-5, 7-1) */
    public boolean isPaid() {
        return planTier.isPaid();
    }

    public boolean isLocked() {
        return lockedAt != null;
    }

    // ── 초대 코드 ───────────────────────────────────────────

    /**
     * 새 코드로 교체합니다. 기존 코드는 이 시점에 즉시 죽습니다.
     *
     * <p>호출 경로는 <b>POST /family/invite-code 뿐</b>입니다. 초대 화면 진입(GET)에서
     * 부르면 화면을 열 때마다 링크가 회전해서 방금 공유한 링크가 죽습니다.
     */
    public void rotateInviteCode(String code, Instant now, Duration ttl) {
        this.inviteCode = code;
        this.inviteCodeRotatedAt = now;
        this.inviteCodeExpiresAt = now.plus(ttl);
    }

    /**
     * 초대 비활성화(DELETE /family/invite-code) · 공간 삭제 시 호출합니다.
     *
     * <p>rotated_at 까지 비우는 이유는 남겨둬도 읽는 쪽이 없어서입니다. 코드가 없는데
     * "마지막 회전 시각"만 남으면 GET 응답의 전 필드 null 규칙과 어긋나 보입니다.
     *
     * <p>소프트 삭제된 공간의 코드를 비우지 않으면 그 문자열이 unique 제약에 영구히
     * 묶여 재발급 후보에서 빠집니다.
     */
    public void deactivateInviteCode() {
        this.inviteCode = null;
        this.inviteCodeExpiresAt = null;
        this.inviteCodeRotatedAt = null;
    }

    /**
     * 지금 이 코드로 들어올 수 있는지. 만료 시각이 없으면 코드가 있어도 false 입니다.
     *
     * <p>만료된 코드를 DB 에서 지우지는 않습니다. 스케줄러 없이도 판정이 시각 비교만으로
     * 끝나고, 지워버리면 "만료된 초대예요"(410)와 "없는 코드"(404)를 구분할 수 없습니다.
     */
    public boolean hasActiveInviteCode(Instant now) {
        return inviteCode != null && inviteCodeExpiresAt != null && inviteCodeExpiresAt.isAfter(now);
    }

    // ── 삭제 ────────────────────────────────────────────────

    /**
     * 공간 삭제. 호출 전에 <b>본인 외 active 멤버가 0명</b>인지 확인돼 있어야 합니다(FAMILY_007).
     * owner 멤버십을 removed 로 바꾸는 건 호출부의 몫입니다 — {@code FamilySpaceCloser} 가 함께 처리합니다.
     *
     * <p>초대 코드도 함께 죽입니다. 안 죽이면 삭제된 공간의 링크로 들어온 사람이
     * {@code deletedAt IS NULL} 조건에 걸려 404 를 받는데, 앱 문구는 "만료된 초대"라
     * 결과적으로는 같지만 코드 문자열이 계속 점유됩니다.
     */
    public void softDelete(Instant now) {
        this.deletedAt = now;
        deactivateInviteCode();
    }

    public boolean isDeleted() {
        return deletedAt != null;
    }
}