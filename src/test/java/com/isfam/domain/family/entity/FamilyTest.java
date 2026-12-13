package com.isfam.domain.family.entity;

import com.isfam.domain.membership.entity.PlanTier;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FamilyTest {

    @Test
    void defaultSpaceIsFree() {
        Family family = Family.createDefault("김상호의 가족", 10L, Family.CreatedReason.SIGNUP);

        assertThat(family.getPlanTier()).isEqualTo(PlanTier.FREE);
        assertThat(family.isFree()).isTrue();
        assertThat(family.isLocked()).isFalse();
    }

    /** 플랜을 바꿔도 같은 공간입니다 — 새로 만들지 않습니다(명세 2-1) */
    @Test
    void changePlanKeepsSameSpace() {
        Family family = Family.createDefault("김상호의 가족", 10L, Family.CreatedReason.SIGNUP);

        family.changePlan(PlanTier.BASIC);

        assertThat(family.isPaid()).isTrue();
        assertThat(family.getName()).isEqualTo("김상호의 가족");
        assertThat(family.getCreatedByUserId()).isEqualTo(10L);
    }

    /** 앱 입력 상한 20자 (명세 2-2) */
    @Test
    void defaultNameIsTruncatedTo20() {
        assertThat(Family.defaultNameOf("가나다라마바사아자차카타파하가나다라"))
                .hasSize(Family.DEFAULT_NAME_MAX_LENGTH);
        assertThat(Family.defaultNameOf("김상호")).isEqualTo("김상호의 가족");
        assertThat(Family.defaultNameOf("  ")).isEqualTo("우리의 가족");
    }
}