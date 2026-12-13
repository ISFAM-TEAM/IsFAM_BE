package com.isfam.domain.family.repository;

import com.isfam.domain.family.entity.Family;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;

/**
 * 조회 조건에 항상 {@code deletedAt IS NULL} 이 붙습니다.
 * 빼면 삭제된 공간이 GET /family 에 다시 나타납니다.
 */
public interface FamilyRepository extends JpaRepository<Family, Long> {

    Optional<Family> findByIdAndDeletedAtIsNull(Long id);

    /**
     * 초대 수락에서 대상 공간과 내 공간을 잠급니다(멤버십 261212, 2-5).
     *
     * <p><b>두 공간을 잠글 때는 항상 id 오름차순입니다.</b> 요청마다 "대상 → 내 공간" 순서로 잠그면,
     * 서로의 초대를 동시에 수락하는 두 사람이 반대 순서로 잠가 교착(데드락)이 납니다.
     * 순서는 {@code InvitationService.lockInIdOrder} 가 정합니다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from Family f where f.id = :id and f.deletedAt is null")
    Optional<Family> findAliveByIdForUpdate(@Param("id") Long id);

    /**
     * 초대 코드 → 공간 id. <b>잠그지 않고, 엔티티도 올리지 않습니다.</b>
     *
     * <p>초대 수락은 이 id 로 잠금 순서를 정한 뒤 {@link #findAliveByIdForUpdate} 로 잠급니다.
     * 엔티티를 먼저 읽어 두면 잠금 조회가 영속성 컨텍스트의 옛 값을 돌려줄 수 있어 id 만 꺼냅니다.
     */
    @Query("select f.id from Family f where f.inviteCode = :inviteCode and f.deletedAt is null")
    Optional<Long> findAliveIdByInviteCode(@Param("inviteCode") String inviteCode);

    /**
     * 초대 코드 발급 시 중복 확인용.
     *
     * <p><b>{@code deletedAt} 조건이 없습니다.</b> unique 제약은 삭제 여부를 안 가리므로,
     * 살아 있는 공간만 보고 발급하면 삭제된 공간이 쥐고 있는 코드와 충돌합니다.
     * (삭제 시 코드를 비우기는 하지만, 그 이전 데이터가 남아 있을 수 있습니다)
     */
    boolean existsByInviteCode(String inviteCode);

    /** GET /invitations/{code} — 미리보기. 삭제된 공간의 코드는 없는 코드입니다 */
    Optional<Family> findByInviteCodeAndDeletedAtIsNull(String inviteCode);

    /**
     * POST /invitations/{code}/accept 전용.
     *
     * <p>행 잠금을 거는 이유는 <b>FAMILY_006(정원)</b> 때문입니다. 카운트와 insert 사이가
     * 열려 있으면 마지막 자리를 두 명이 동시에 통과해 정원을 넘습니다. 1인 1공간(FAMILY_004)은
     * 부분 유니크 인덱스가 막아주지만 정원은 막아주는 제약이 없어서 잠금이 유일한 방어입니다.
     *
     * <p>잠금 단위가 공간 하나라 같은 가족의 동시 수락만 직렬화됩니다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select f from Family f where f.inviteCode = :inviteCode and f.deletedAt is null")
    Optional<Family> findByInviteCodeForUpdate(@Param("inviteCode") String inviteCode);

    /**
     * 이번 주기에 "FREE 공간에서 빠져나와" 받은 공간이 이미 있는지 (명세 2-4).
     *
     * <p><b>{@code deletedAt} 조건이 없습니다.</b> 그 공간이 이미 정리됐어도(초대 수락으로 합류했다가
     * 다시 나온 경우) 이번 주기에 한 번 받았다는 사실은 남아야 합니다.
     */
    long countByCreatedByUserIdAndCreatedReasonAndCreatedAtGreaterThanEqual(
            Long createdByUserId, Family.CreatedReason createdReason, Instant since);
}