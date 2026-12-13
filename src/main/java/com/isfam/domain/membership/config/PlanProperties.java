package com.isfam.domain.membership.config;

import com.isfam.domain.membership.entity.PlanTier;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 플랜별 정원 · 월 분석 횟수 · Play 상품 매핑 (멤버십 기능명세 261212, 1-3).
 *
 * <p><b>가격은 여기 없습니다.</b> 가격은 Play Console 이 관리하고, 앱은 ProductDetails 의 표시 가격을
 * 그대로 보여줍니다. 서버가 아는 건 "어느 상품이 어느 플랜인가"와 플랜별 정원·횟수뿐입니다.
 *
 * <p><b>설정으로 뺀 이유</b>는 가격·정원·횟수가 아직 미확정이기 때문입니다(명세 9장 #15).
 * 숫자를 바꿀 때 코드를 다시 배포하지 않아도 되게 합니다.
 *
 * <p><b>정원·한도를 DB 에 저장하지 않습니다.</b> 항상 현재 {@code plan_tier} 로 여기서 계산합니다.
 * 그래서 업그레이드하면 정원·한도가 즉시 늘어나고, 설정값을 바꾸면 모든 공간에 바로 적용됩니다.
 * 설정값을 낮춰 기존 공간이 정원을 넘게 되면 기존 멤버는 그대로 두고 새 초대만 막힙니다.
 *
 * <pre>
 * isfam.plan.free.max-members=2
 * isfam.plan.free.monthly-quota=10
 * isfam.plan.basic.product-id=isfam_basic
 * isfam.plan.basic.base-plan-ids=monthly
 * isfam.plan.basic.max-members=2
 * isfam.plan.basic.monthly-quota=80
 * ...
 * </pre>
 *
 * <p>일부 키만 적어도 됩니다. 빠진 값은 플랜별 기본값(명세 1-1 표)으로 채웁니다.
 * <b>기동 시 검증</b>합니다 — 정원 ≥ 1, 횟수 ≥ 0, 유료 플랜은 product-id 필수, product-id 중복 금지.
 * 운영 중에 발견되면 결제한 사람이 엉뚱한 플랜을 받기 때문입니다({@code RetentionProperties} 와 같은 이유).
 */
@ConfigurationProperties(prefix = "isfam.plan")
public record PlanProperties(
        Tier free,
        Tier basic,
        Tier family,
        Tier plus
) {

    static final Tier DEFAULT_FREE = new Tier(2, 10, null, List.of());
    static final Tier DEFAULT_BASIC = new Tier(2, 80, "isfam_basic", List.of("monthly"));
    static final Tier DEFAULT_FAMILY = new Tier(4, 160, "isfam_family", List.of("monthly"));
    static final Tier DEFAULT_PLUS = new Tier(6, 240, "isfam_plus", List.of("monthly"));

    public PlanProperties {
        free = merge(free, DEFAULT_FREE);
        basic = merge(basic, DEFAULT_BASIC);
        family = merge(family, DEFAULT_FAMILY);
        plus = merge(plus, DEFAULT_PLUS);

        validate(PlanTier.FREE, free);
        validate(PlanTier.BASIC, basic);
        validate(PlanTier.FAMILY, family);
        validate(PlanTier.PLUS, plus);

        if (free.productId() != null && !free.productId().isBlank()) {
            throw new IllegalStateException(
                    "isfam.plan.free.product-id 는 비워야 합니다 — FREE 는 Play 상품이 없습니다");
        }

        Set<String> productIds = new HashSet<>();
        for (Tier tier : List.of(basic, family, plus)) {
            if (!productIds.add(tier.productId())) {
                throw new IllegalStateException(
                        "isfam.plan.*.product-id 가 중복됩니다: " + tier.productId()
                                + " — 한 상품이 두 플랜으로 매핑되면 결제자가 받을 플랜을 정할 수 없습니다");
            }
        }
    }

    public Tier of(PlanTier tier) {
        return switch (tier) {
            case FREE -> free;
            case BASIC -> basic;
            case FAMILY -> family;
            case PLUS -> plus;
        };
    }

    /** 정원 (FAMILY_006 판정) */
    public int maxMembers(PlanTier tier) {
        return of(tier).maxMembers();
    }

    /** 공간 합산 월 분석 횟수 (PLAN_002 판정) */
    public int monthlyQuota(PlanTier tier) {
        return of(tier).monthlyQuota();
    }

    /**
     * Play 상품 → 플랜. 6단계(결제)에서 구매 검증 · RTDN 처리가 씁니다.
     * 매핑 키는 (productId, basePlanId) 입니다(명세 1-4).
     */
    public Optional<PlanTier> findByProduct(String productId, String basePlanId) {
        for (PlanTier tier : List.of(PlanTier.BASIC, PlanTier.FAMILY, PlanTier.PLUS)) {
            Tier config = of(tier);
            if (config.productId().equals(productId) && config.basePlanIds().contains(basePlanId)) {
                return Optional.of(tier);
            }
        }
        return Optional.empty();
    }

    // ── 내부 ────────────────────────────────────────────────

    private static Tier merge(Tier configured, Tier fallback) {
        if (configured == null) {
            return fallback;
        }
        return new Tier(
                configured.maxMembers() != null ? configured.maxMembers() : fallback.maxMembers(),
                configured.monthlyQuota() != null ? configured.monthlyQuota() : fallback.monthlyQuota(),
                configured.productId() != null ? configured.productId() : fallback.productId(),
                configured.basePlanIds() != null && !configured.basePlanIds().isEmpty()
                        ? configured.basePlanIds() : fallback.basePlanIds());
    }

    private static void validate(PlanTier tier, Tier config) {
        String key = "isfam.plan." + tier.toJson();
        if (config.maxMembers() < 1) {
            throw new IllegalStateException(key + ".max-members 는 1 이상이어야 합니다: " + config.maxMembers());
        }
        if (config.monthlyQuota() < 0) {
            throw new IllegalStateException(key + ".monthly-quota 는 0 이상이어야 합니다: " + config.monthlyQuota());
        }
        if (tier.isPaid()) {
            if (config.productId() == null || config.productId().isBlank()) {
                throw new IllegalStateException(key + ".product-id 가 비어 있습니다");
            }
            if (config.basePlanIds().isEmpty()) {
                throw new IllegalStateException(key + ".base-plan-ids 가 비어 있습니다");
            }
        }
    }

    /**
     * 플랜 하나의 설정.
     *
     * @param maxMembers   정원 (owner 포함)
     * @param monthlyQuota 공간 합산 월 분석 횟수
     * @param productId    Play 구독 상품 ID. FREE 는 null
     * @param basePlanIds  이 상품에서 인정하는 base plan. 연간 요금제를 붙이면 여기에 추가합니다(명세 1-4)
     */
    public record Tier(
            Integer maxMembers,
            Integer monthlyQuota,
            String productId,
            List<String> basePlanIds
    ) {
        public Tier {
            basePlanIds = basePlanIds == null ? List.of() : List.copyOf(basePlanIds);
        }
    }
}