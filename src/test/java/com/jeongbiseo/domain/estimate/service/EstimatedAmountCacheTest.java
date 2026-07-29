package com.jeongbiseo.domain.estimate.service;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.support.NoOpCacheManager;

import com.jeongbiseo.domain.common.enums.EmploymentStatus;
import com.jeongbiseo.domain.common.enums.IncomeBracket;
import com.jeongbiseo.domain.common.enums.PaymentType;
import com.jeongbiseo.domain.common.enums.TargetAudience;
import com.jeongbiseo.domain.estimate.EstimateCandidate;
import com.jeongbiseo.domain.recommendation.ApplicantProfile;
import com.jeongbiseo.domain.recommendation.service.RecommendationQueryService;
import com.jeongbiseo.domain.recommendation.service.RecommendationQueryService.ApplicantContext;
import com.jeongbiseo.domain.recommendation.service.RecommendationService;
import com.jeongbiseo.global.config.CacheConfig;
import com.jeongbiseo.infra.client.common.dto.AmountKind;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * EstimatedAmountService 캐시 동작 단위 테스트임(순수 JUnit 더하기 Mockito, 스프링 컨텍스트 없음 — 프로그래매틱 캐시라
 * 프록시가 필요 없음). 홈 진입 시 카드·내역이 같은 회원의 getEstimatedTotal을 각각 호출할 때, 캐시가 후보
 * 계산(estimateCandidates, 곧 무거운 select)을 1회로 합치는지(캐시 ON) 캐시가 없으면 매번 계산하는지(캐시 OFF)를 대조함. 이
 * 대조가 홈 진입 select 축소(카드·내역 2회에서 1회, 추천 2회를 더하면 전체 4회에서 3회)의 실측 근거임. JUnit이 테스트마다 인스턴스를 새로
 * 만들므로 필드 목도 매번 새로 생겨 verify 누적이 없음(스프링 컨텍스트 공유 목의 누적 함정을 피함).
 */
class EstimatedAmountCacheTest {

	private static final ApplicantContext CONTEXT = new ApplicantContext(
			new ApplicantProfile(27, "11620", EmploymentStatus.JOB_SEEKING, IncomeBracket.UNDER_200, 1), Set.of(),
			LocalDate.of(2026, 7, 17));

	// 온보딩을 고친 뒤의 컨텍스트임(취업 상태·소득 구간이 달라짐). 캐시 키가 값 기반이라 이 컨텍스트는 CONTEXT와 다른 키가 됨.
	private static final ApplicantContext CHANGED_CONTEXT = new ApplicantContext(
			new ApplicantProfile(27, "11620", EmploymentStatus.EMPLOYED, IncomeBracket.FROM_300_TO_400, 1), Set.of(),
			LocalDate.of(2026, 7, 17));

	private static final EstimateCandidate CANDIDATE = new EstimateCandidate(1L, "일시금 현금", PaymentType.CASH,
			TargetAudience.PERSONAL, AmountKind.SINGLE, 100L, 300L, null, false);

	private final RecommendationQueryService recommendationQueryService = mock(RecommendationQueryService.class);

	private final RecommendationService recommendationService = mock(RecommendationService.class);

	// 주어진 캐시 매니저로 서비스를 조립하고 정상 응답을 스텁함. 캐시 ON/OFF 대조를 위해 캐시 매니저만 바꿔 끼움.
	private EstimatedAmountService serviceWith(CacheManager cacheManager) {
		given(this.recommendationQueryService.resolveContext(anyLong())).willReturn(CONTEXT);
		given(this.recommendationService.estimateCandidates(any(), any(), any(), any())).willReturn(List.of(CANDIDATE));
		return new EstimatedAmountService(this.recommendationQueryService, this.recommendationService, cacheManager);
	}

	@Test
	void 캐시_ON이면_같은회원을_두번_조회해도_후보계산은_한번만_실행된다() {
		EstimatedAmountService service = serviceWith(new CaffeineCacheManager(CacheConfig.ESTIMATED_TOTAL_CACHE));

		service.getEstimatedTotal(1L);
		service.getEstimatedTotal(1L);

		// after: 카드·내역 두 호출이 캐시로 합쳐져 무거운 후보 계산은 1회.
		verify(this.recommendationService, times(1)).estimateCandidates(any(), any(), any(), any());
	}

	@Test
	void 캐시_OFF면_같은회원을_두번_조회할때_매번_계산한다() {
		EstimatedAmountService service = serviceWith(new NoOpCacheManager());

		service.getEstimatedTotal(1L);
		service.getEstimatedTotal(1L);

		// before: 캐시가 없으면 카드·내역이 각각 계산해 2회(캐시 도입 전 기준선).
		verify(this.recommendationService, times(2)).estimateCandidates(any(), any(), any(), any());
	}

	@Test
	void 캐시_ON이어도_다른회원은_각각_계산된다() {
		EstimatedAmountService service = serviceWith(new CaffeineCacheManager(CacheConfig.ESTIMATED_TOTAL_CACHE));
		// 회원마다 온보딩 컨텍스트가 다르므로 캐시 키도 갈림(기본 스텁을 회원별로 덮어씀).
		given(this.recommendationQueryService.resolveContext(1L)).willReturn(CONTEXT);
		given(this.recommendationQueryService.resolveContext(2L)).willReturn(CHANGED_CONTEXT);

		service.getEstimatedTotal(1L);
		service.getEstimatedTotal(2L);

		verify(this.recommendationService, times(2)).estimateCandidates(any(), any(), any(), any());
	}

	@Test
	void 같은회원이라도_온보딩이_바뀌면_캐시를_쓰지않고_다시_계산한다() {
		EstimatedAmountService service = serviceWith(new CaffeineCacheManager(CacheConfig.ESTIMATED_TOTAL_CACHE));
		// 첫 조회 뒤 회원이 온보딩을 고친 상황임. 키가 memberId면 TTL(60초) 동안 낡은 총액이 나오므로 이 테스트가 그 회귀를 막음.
		given(this.recommendationQueryService.resolveContext(1L)).willReturn(CONTEXT, CHANGED_CONTEXT);

		service.getEstimatedTotal(1L);
		service.getEstimatedTotal(1L);

		verify(this.recommendationService, times(2)).estimateCandidates(any(), any(), any(), any());
	}

}
