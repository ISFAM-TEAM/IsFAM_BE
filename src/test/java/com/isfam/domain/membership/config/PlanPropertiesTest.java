package com.isfam.domain.membership.config;

import com.isfam.domain.membership.entity.PlanTier;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 플랜 설정 — 기본값(명세 1-1 표)과 기동 시 검증(명세 1-3).
 */
class PlanPropertiesTest {

    @Test
    void defaultsMatchSpecTable() {
        PlanProperties properties = new PlanProperties(null, null, null, null);

        assertThat(properties.maxMembers(PlanTier.FREE)).isEqualTo(2);
        assertThat(properties.monthlyQuota(PlanTier.FREE)).isEqualTo(10);
        assertThat(properties.maxMembers(PlanTier.BASIC)).isEqualTo(2);
        assertThat(properties.monthlyQuota(PlanTier.BASIC)).isEqualTo(80);
        assertThat(properties.maxMembers(PlanTier.FAMILY)).isEqualTo(4);
        assertThat(properties.monthlyQuota(PlanTier.FAMILY)).isEqualTo(160);
        assertThat(properties.maxMembers(PlanTier.PLUS)).isEqualTo(6);
        assertThat(properties.monthlyQuota(PlanTier.PLUS)).isEqualTo(240);
    }

    /** 일부 키만 적으면 나머지는 그 플랜의 기본값입니다 */
    @Test
    void partialOverrideKeepsOtherDefaults() {
        PlanProperties properties = new PlanProperties(
                new PlanProperties.Tier(null, 20, null, null), null, null, null);

        assertThat(properties.maxMembers(PlanTier.FREE)).isEqualTo(2);
        assertThat(properties.monthlyQuota(PlanTier.FREE)).isEqualTo(20);
    }

    @Test
    void findsPlanByProductAndBasePlan() {
        PlanProperties properties = new PlanProperties(null, null, null, null);

        assertThat(properties.findByProduct("isfam_family", "monthly")).contains(PlanTier.FAMILY);
        assertThat(properties.findByProduct("isfam_family", "yearly")).isEmpty();
        assertThat(properties.findByProduct("unknown", "monthly")).isEmpty();
    }

    @Test
    void rejectsZeroCapacity() {
        assertThatThrownBy(() -> new PlanProperties(
                new PlanProperties.Tier(0, null, null, null), null, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("isfam.plan.free.max-members");
    }

    @Test
    void rejectsNegativeQuota() {
        assertThatThrownBy(() -> new PlanProperties(
                null, new PlanProperties.Tier(null, -1, null, null), null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("isfam.plan.basic.monthly-quota");
    }

    /** 한 상품이 두 플랜으로 매핑되면 결제자가 받을 플랜을 정할 수 없습니다 */
    @Test
    void rejectsDuplicateProductId() {
        assertThatThrownBy(() -> new PlanProperties(null, null,
                new PlanProperties.Tier(null, null, "isfam_basic", List.of("monthly")), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("중복");
    }

    @Test
    void rejectsProductIdOnFree() {
        assertThatThrownBy(() -> new PlanProperties(
                new PlanProperties.Tier(null, null, "isfam_free", null), null, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("isfam.plan.free.product-id");
    }
}