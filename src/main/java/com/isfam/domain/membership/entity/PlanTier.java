package com.isfam.domain.membership.entity;

import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

/**
 * 가족 공간의 요금제 (멤버십 기능명세 261212, 1장).
 *
 * <p><b>플랜은 공간에 붙습니다.</b> 결제한 사람 개인이 아니라 {@code families.plan_tier} 에 저장되고,
 * 공간에 들어간 사람은 그 공간의 플랜을 따릅니다.
 *
 * <p><b>정원·횟수 숫자를 여기 두지 않습니다.</b> 가격·정원·횟수가 아직 미확정이라
 * {@link com.isfam.domain.membership.config.PlanProperties} 설정값으로 뺐습니다.
 * 코드에서 정원이 필요하면 {@code planProperties.maxMembers(tier)} 를 부르세요.
 *
 * <p>DB 값은 대문자({@code FREE})이고 {@code db/membership-1.sql} 의
 * {@code ck_families_plan_tier} 가 값 목록을 강제합니다. 값을 추가하면 그 CHECK 도 같이 고쳐야 합니다.
 */
public enum PlanTier {
    FREE, BASIC, FAMILY, PLUS;

    @JsonValue
    public String toJson() {
        return name().toLowerCase(Locale.ROOT);
    }

    public boolean isPaid() {
        return this != FREE;
    }

    /** 요청 본문의 "basic" 같은 값. 모르는 값이면 IllegalArgumentException */
    public static PlanTier from(String value) {
        if (value == null) {
            throw new IllegalArgumentException("plan_tier 가 없습니다");
        }
        return PlanTier.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}