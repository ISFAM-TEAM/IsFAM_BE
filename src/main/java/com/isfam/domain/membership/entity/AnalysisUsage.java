package com.isfam.domain.membership.entity;

import com.isfam.common.entity.BaseTimeEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * 공간의 주기별 분석 사용량 (멤버십 기능명세 261212, 5장 · 8-4).
 *
 * <p><b>항상 공간 단위입니다.</b> FREE 2인 공간이면 둘이 합쳐 10회를 씁니다.
 * 멤버가 나가도 그 사람이 쓴 횟수는 이 행에 그대로 남습니다(명세 5-4).
 *
 * <p><b>초기화 배치가 없습니다.</b> 주기마다 새 행이 생기고({@code period_start} 가 키), 지난 행은
 * 그대로 남습니다. 자정에 일괄 UPDATE 하는 방식은 배치가 한 번 밀리면 전원이 0회로 묶입니다.
 *
 * <p><b>한도를 저장하지 않습니다.</b> 한도는 현재 플랜에서 계산합니다 — 그래서 업그레이드하면
 * 쓴 횟수는 그대로 두고 한도만 늘어납니다(명세 3-3).
 *
 * <p>쓰기는 전부 {@code AnalysisUsageRepository} 의 네이티브 쿼리입니다. 여러 기기가 동시에 차감하므로
 * 엔티티를 읽어 +1 하고 저장하면 갱신이 서로 덮어써집니다.
 *
 * <p>테이블 생성은 {@code db/membership-1.sql} 입니다.
 */
@Getter
@Entity
@Table(name = "analysis_usages", uniqueConstraints = {
        @UniqueConstraint(name = "uq_analysis_usage_family_period",
                columnNames = {"family_id", "period_start"})
})
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class AnalysisUsage extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "family_id", nullable = false)
    private Long familyId;

    @Column(name = "period_start", nullable = false)
    private Instant periodStart;

    @Column(name = "period_end", nullable = false)
    private Instant periodEnd;

    @Column(name = "used_count", nullable = false)
    private int usedCount;
}