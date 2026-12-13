package com.isfam.domain.membership.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

/**
 * 분석 횟수 주기 [start, end).
 *
 * <p><b>FREE 는 owner 가입일 기준 매월</b>입니다(명세 5-3). 그 날짜가 없는 달은 말일입니다 —
 * 1/31 가입이면 2/28(윤년 29) → 3/31 → 4/30.
 *
 * <p><b>항상 "가입일 + N개월"로 계산합니다.</b> "지난 초기화일 + 1개월"로 이어 붙이면 2월에 28일로
 * 한 번 잘린 뒤 3월부터 계속 28일이 됩니다. {@link LocalDate#plusMonths} 가 말일을 처리해 줍니다.
 *
 * <p>날짜 경계는 <b>Asia/Seoul 자정</b>입니다. 서버 기본 시간대(UTC)에 기대면 한국 시각 오전 9시에
 * 횟수가 초기화돼 "오늘 초기화된다"는 안내와 어긋납니다.
 */
public record UsagePeriod(Instant start, Instant end) {

    public static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    public UsagePeriod {
        if (!end.isAfter(start)) {
            throw new IllegalArgumentException("주기 끝이 시작보다 앞입니다: " + start + " ~ " + end);
        }
    }

    /**
     * {@code anchorAt}(가입 시각)의 날짜를 기준으로 {@code now} 가 들어 있는 한 달.
     * {@code now} 가 가입일보다 앞이면(시계 오차) 첫 주기를 돌려줍니다.
     */
    public static UsagePeriod monthlyFrom(Instant anchorAt, Instant now) {
        LocalDate anchor = anchorAt.atZone(ZONE).toLocalDate();
        LocalDate today = now.atZone(ZONE).toLocalDate();

        long n = Math.max(0, ChronoUnit.MONTHS.between(anchor, today));
        // between 은 말일 보정을 하지 않아 ±1 어긋날 수 있습니다. plusMonths 기준으로 맞춥니다
        while (n > 0 && anchor.plusMonths(n).isAfter(today)) {
            n--;
        }
        while (!anchor.plusMonths(n + 1).isAfter(today)) {
            n++;
        }

        return new UsagePeriod(
                anchor.plusMonths(n).atStartOfDay(ZONE).toInstant(),
                anchor.plusMonths(n + 1).atStartOfDay(ZONE).toInstant());
    }

    public boolean contains(Instant instant) {
        return !instant.isBefore(start) && instant.isBefore(end);
    }
}