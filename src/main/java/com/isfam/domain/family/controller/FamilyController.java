package com.isfam.domain.family.controller;

import com.isfam.common.security.CurrentUser;
import com.isfam.domain.family.dto.FamilyDto;
import com.isfam.domain.family.service.FamilyService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 가족 공간.
 *
 * <p>전부 인증이 필요합니다. owner 권한(FAMILY_003)은 DB 를 봐야 판단되므로
 * SecurityConfig 가 아니라 FamilyService 에서 검사합니다.
 *
 * <p><b>POST /family 는 없앴습니다</b>(멤버십 261212, 명세 2-9). 모든 사용자가 가입할 때 FREE 공간을
 * 받으므로 만들 일이 없습니다. 앱의 "가족 공간 만들기"는 PUT /family(이름 변경) + 업그레이드입니다.
 */
@Tag(name = "family", description = "가족 공간 · 구성원")
@RestController
@RequestMapping("/family")
@RequiredArgsConstructor
public class FamilyController {

    private final FamilyService familyService;

    /** 항상 200. 플랜 요약(plan_tier · max_members · locked)이 함께 옵니다 */
    @Operation(summary = "내 공간 + 가족 목록")
    @GetMapping
    public FamilyDto.FamilyResponse getMyFamily(@CurrentUser Long userId) {
        return familyService.getMyFamily(userId);
    }

    @Operation(summary = "공간이름 수정")
    @PutMapping
    public FamilyDto.UpdateNameResponse rename(
            @CurrentUser Long userId,
            @Valid @RequestBody FamilyDto.UpdateNameRequest request) {
        return familyService.rename(userId, request.name());
    }

    /**
     * owner 전용. 본인 외 active 멤버가 남아 있으면 409 FAMILY_007.
     * <b>FREE 공간은 409 PLAN_006</b> — 삭제할 수 없습니다.
     * 유료 공간을 지우면 owner 에게 FREE 공간이 새로 생깁니다.
     */
    @Operation(summary = "공간 삭제")
    @DeleteMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@CurrentUser Long userId) {
        familyService.delete(userId);
    }

    /**
     * 나가기(본인 지정) / 내보내기(owner 가 타인 지정).
     *
     * <p>owner 는 개별 탈퇴가 안 됩니다(409 FAMILY_005) — 전원 내보낸 뒤 DELETE /family 입니다.
     * 나간·내보내진 사람에게는 FREE 공간이 새로 생깁니다.
     */
    @Operation(summary = "나가기/내보내기")
    @DeleteMapping("/members/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeMember(@CurrentUser Long currentUserId,
                             @PathVariable("userId") Long targetUserId) {
        familyService.removeMember(currentUserId, targetUserId);
    }

    /**
     * 멤버 별명 지정 · 해제.
     *
     * <p>내 화면에서만 보이는 라벨이라 owner 권한이 필요 없습니다. active 멤버면 누구나
     * 다른 active 멤버에게 붙일 수 있습니다.
     *
     * <p>alias 가 null 이거나 공백뿐이면 해제입니다 — 별도 DELETE 엔드포인트를 두지 않은 건
     * 앱의 "입력란 비우고 저장" 흐름이 그대로 해제가 되기 때문입니다.
     */
    @Operation(summary = "멤버 별명 지정·해제")
    @PutMapping("/members/{userId}/alias")
    public FamilyDto.UpdateAliasResponse updateAlias(
            @CurrentUser Long currentUserId,
            @PathVariable("userId") Long targetUserId,
            @Valid @RequestBody FamilyDto.UpdateAliasRequest request) {
        return familyService.updateAlias(currentUserId, targetUserId, request.alias());
    }
}