package com.isfam.domain.membership.repository;

import com.isfam.domain.membership.entity.AnalysisUsage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Optional;

/**
 * 분석 사용량. <b>쓰기는 전부 원자적 네이티브 쿼리</b>입니다(명세 5-6).
 *
 * <p>{@code clearAutomatically} 를 걸지 않았습니다 — 이 테이블의 엔티티를 영속성 컨텍스트에 들고
 * 수정하는 경로가 없고, 컨텍스트를 비우면 호출부(공간 생성 트랜잭션)가 들고 있는 엔티티가 준영속이 됩니다.
 */
public interface AnalysisUsageRepository extends JpaRepository<AnalysisUsage, Long> {

    Optional<AnalysisUsage> findByFamilyIdAndPeriodStart(Long familyId, Instant periodStart);

    /**
     * 이 주기 행이 없으면 만듭니다. 이미 있으면 아무것도 하지 않습니다(동시 요청 안전).
     *
     * @param initialUsed 보통 0. "이번 주기 0회" 공간이면 한도 값(명세 2-4)
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            insert into analysis_usages
                (family_id, period_start, period_end, used_count, created_at, updated_at)
            values (:familyId, :periodStart, :periodEnd, :initialUsed, :now, :now)
            on conflict (family_id, period_start) do nothing
            """, nativeQuery = true)
    int insertIfAbsent(@Param("familyId") Long familyId,
                       @Param("periodStart") Instant periodStart,
                       @Param("periodEnd") Instant periodEnd,
                       @Param("initialUsed") int initialUsed,
                       @Param("now") Instant now);

    /**
     * 한도 안에서만 1 올립니다. 0 이 돌아오면 이미 한도에 닿은 것입니다.
     *
     * <p>판별이 끝난 뒤 차감하는 구조라, 동시에 진행 중이던 요청은 여기서 0 을 받고 횟수에 반영되지
     * 않습니다 — 그만큼 한도를 조금 넘겨 분석해 준 셈입니다(명세 5-6, 추천: 허용).
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            update analysis_usages
               set used_count = used_count + 1,
                   updated_at = :now
             where family_id = :familyId
               and period_start = :periodStart
               and used_count < :limit
            """, nativeQuery = true)
    int incrementWithinLimit(@Param("familyId") Long familyId,
                             @Param("periodStart") Instant periodStart,
                             @Param("limit") int limit,
                             @Param("now") Instant now);
}