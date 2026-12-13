package com.isfam.domain.family.service;

import com.isfam.domain.family.entity.Family;
import com.isfam.domain.family.entity.FamilyMembership;
import com.isfam.domain.family.repository.FamilyMemberAliasRepository;
import com.isfam.domain.family.repository.FamilyPassphraseRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * owner 혼자 남은 공간 정리 — 공간 삭제 규칙 P-34 를 한 곳에 모았습니다.
 *
 * <p>정리 대상: 공간 행(소프트 삭제 + 초대 코드 3종 null), owner 멤버십(removed),
 * 그 공간의 별명·우리 집 암호(물리 삭제).
 *
 * <p>쓰는 곳 — 세 경로가 같은 정리를 해야 해서 나눴습니다. 하나에서만 암호 삭제를 빠뜨리면
 * 그 경로로 정리된 공간의 정답이 근거 없이 남습니다.
 * <ul>
 *   <li>유료 공간 삭제 (FamilyService.delete)</li>
 *   <li>초대 수락 — 혼자인 FREE 공간을 정리하고 합류 (InvitationService.accept)</li>
 *   <li>회원 탈퇴 — 혼자인 FREE 공간 (WithdrawalService.withdraw)</li>
 * </ul>
 *
 * <p><b>이 메서드는 FREE 공간을 다시 만들지 않습니다.</b> 재생성이 필요한 경로(유료 공간 삭제)는
 * 호출부가 {@code FreeSpaceProvisioner} 를 따로 부릅니다.
 *
 * <p><b>끝나면 영속성 컨텍스트가 비워집니다.</b> 별명 벌크 삭제가 {@code clearAutomatically} 라,
 * 넘겨받은 엔티티와 호출부가 들고 있던 엔티티가 모두 준영속이 됩니다. 이후에 엔티티를 수정해야 하면
 * 다시 읽으세요. 반대로 넘겨받은 두 엔티티의 변경은 벌크 삭제의 {@code flushAutomatically} 가 먼저 반영합니다.
 */
@Component
@RequiredArgsConstructor
public class FamilySpaceCloser {

    private final FamilyMemberAliasRepository aliasRepository;
    private final FamilyPassphraseRepository passphraseRepository;

    /**
     * @param family          영속 상태의 살아 있는 공간
     * @param ownerMembership 영속 상태의 owner 멤버십. 본인 외 active 멤버가 0명인지는 호출부가 확인합니다
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void close(Family family, FamilyMembership ownerMembership, Instant now) {
        family.softDelete(now);
        ownerMembership.remove();

        // 위 두 변경이 먼저 flush 된 뒤 지워집니다(flushAutomatically)
        aliasRepository.deleteAllByFamilyId(family.getId());

        // 우리 집 암호도 공간과 함께 근거를 잃습니다
        passphraseRepository.deleteAllByFamilyId(family.getId());
    }
}