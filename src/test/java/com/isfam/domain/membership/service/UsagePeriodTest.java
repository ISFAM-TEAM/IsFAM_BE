package com.isfam.domain.membership.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * FREE 분석 횟수 주기 — owner 가입일 기준 매월, 없는 날짜는 말일 (명세 5-3).
 *
 * <p>"지난 초기화일 + 1개월"로 짜면 2월 이후 28일로 고정되는데, 그 실수를 여기서 잡습니다.
 */
class UsagePeriodTest {

    @ParameterizedTest(name = "가입 {0} · 지금 {1} → {2} ~ {3}")
    @CsvSource({
            // 1/31 가입 — 2/28 → 3/31 → 4/30 (28일로 굳지 않음)
            "2027-01-31T15:00, 2027-02-27T23:59, 2027-01-31, 2027-02-28",
            "2027-01-31T15:00, 2027-02-28T00:00, 2027-02-28, 2027-03-31",
            "2027-01-31T15:00, 2027-03-30T10:00, 2027-02-28, 2027-03-31",
            "2027-01-31T15:00, 2027-03-31T00:00, 2027-03-31, 2027-04-30",
            "2027-01-31T15:00, 2027-04-30T00:00, 2027-04-30, 2027-05-31",
            // 윤년
            "2028-01-31T15:00, 2028-02-29T00:00, 2028-02-29, 2028-03-31",
            // 평범한 날짜 · 경계는 한국 시각 자정
            "2027-01-15T23:30, 2027-02-14T23:59, 2027-01-15, 2027-02-15",
            "2027-01-15T23:30, 2027-02-15T00:00, 2027-02-15, 2027-03-15",
            "2027-01-15T23:30, 2028-01-16T09:00, 2028-01-15, 2028-02-15"
    })
    void monthlyFromSignupDate(String signupKst, String nowKst, String start, String end) {
        UsagePeriod period = UsagePeriod.monthlyFrom(kst(signupKst), kst(nowKst));

        assertThat(period.start()).isEqualTo(midnightKst(start));
        assertThat(period.end()).isEqualTo(midnightKst(end));
        assertThat(period.contains(kst(nowKst))).isTrue();
    }

    /** 가입 시각이 UTC 로는 전날이어도(한국 새벽 가입) 한국 날짜가 기준입니다 */
    @Test
    void anchorIsKoreanDate() {
        // 한국 2027-03-01 00:30 = UTC 2027-02-28 15:30
        UsagePeriod period = UsagePeriod.monthlyFrom(kst("2027-03-01T00:30"), kst("2027-03-10T12:00"));

        assertThat(period.start()).isEqualTo(midnightKst("2027-03-01"));
        assertThat(period.end()).isEqualTo(midnightKst("2027-04-01"));
    }

    private static Instant kst(String localDateTime) {
        return LocalDateTime.parse(localDateTime.trim()).atZone(UsagePeriod.ZONE).toInstant();
    }

    private static Instant midnightKst(String date) {
        return LocalDate.parse(date.trim()).atStartOfDay(UsagePeriod.ZONE).toInstant();
    }
}