package com.jeongbiseo.domain.estimate.service;

import java.util.List;

import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.jeongbiseo.domain.estimate.EstimateCandidate;
import com.jeongbiseo.domain.estimate.EstimatedTotalCalculator;
import com.jeongbiseo.domain.estimate.EstimatedTotalResult;
import com.jeongbiseo.domain.recommendation.service.RecommendationQueryService;
import com.jeongbiseo.domain.recommendation.service.RecommendationQueryService.ApplicantContext;
import com.jeongbiseo.domain.recommendation.service.RecommendationService;
import com.jeongbiseo.global.apiPayload.code.EstimatedAmountErrorCode;
import com.jeongbiseo.global.apiPayload.exception.CustomException;
import com.jeongbiseo.global.config.CacheConfig;

/**
 * 예상 총액 조회 유즈케이스를 조립하는 애플리케이션 서비스임. 회원 프로필·기수령·기준일 산정은 RecommendationQueryService의 컨텍스트를
 * 재사용하고("이 변환 한 곳으로 좁힘" 유지), 후보 선정은 RecommendationService에 위임하며, 분류·합산만
 * EstimatedTotalCalculator에 맡김. 카드와 내역 두 엔드포인트가 이 하나의 결과를 서로 다른 DTO로 매핑함.
 */
@Service
public class EstimatedAmountService {

	// 총액 모집단은 추천 노출 상한과 의도적으로 동일함. MAX_LIMIT 변경 시 API명세서 19번의 "상위 20건 기준" 문구를
	// 동기화할 것(PLAN M5).
	private static final int POPULATION_LIMIT = RecommendationService.MAX_LIMIT;

	private final RecommendationQueryService recommendationQueryService;

	private final RecommendationService recommendationService;

	private final CacheManager cacheManager;

	// EstimatedTotalCalculator는 상태 없는 순수 도메인 계산기라 스프링 빈으로 등록하지 않고 여기서 직접 만듦
	// (RecommendationPolicy와 같은 관용).
	private final EstimatedTotalCalculator calculator = new EstimatedTotalCalculator();

	public EstimatedAmountService(RecommendationQueryService recommendationQueryService,
			RecommendationService recommendationService, CacheManager cacheManager) {
		this.recommendationQueryService = recommendationQueryService;
		this.recommendationService = recommendationService;
		this.cacheManager = cacheManager;
	}

	/**
	 * 회원의 예상 총액 계산 결과를 반환함. 온보딩 미완료면 RecommendationQueryService가 던지는 ONB404_1을 그대로 전파함.
	 * 계산 도중 예기치 못한 오류가 나면 AMT500_1로 감싸 던짐(추천 0건 아닌 서버 오류를 구분).
	 * @param memberId 조회 대상 회원
	 * @return 일시금·월 지급·별도 혜택 분류와 두 총액
	 */
	// 카드·내역 두 엔드포인트가 같은 회원의 이 메서드를 각각 호출해 후보 계산(select)이 중복되므로 짧은 TTL 캐시로 1회로
	// 합침(OPS-W001).
	// 캐시 키는 memberId가 아니라 ApplicantContext(프로필·기수령·기준일) 자체임. 둘 다 record라 equals·hashCode가
	// 값 기반이라 별도 키 타입이 필요 없고, 온보딩·기수령을 바꾸면 키가 달라져 낡은 결과를 보지 않음. 회원 신원이 키에 없어
	// 프로필·기수령·기준일이 같은 다른 회원과 결과를 공유하지만, 후보 계산이 memberId를 받지 않고 이 값들에만 의존하므로
	// 결과는 동일함.
	// get·계산·put으로 쪼개지 않고 캐시의 원자적 로더(get(key, Callable))를 씀 — 프론트가 카드·내역을 동시에 보내면
	// 쪼갠 방식은 둘 다 미스로 읽어 중복 계산이 그대로 남아 이 캐시의 목적이 무너짐(캐시 스탬피드). Caffeine은 같은 키의
	// 로더를 한 번만 돌리고 나머지 호출을 그 결과에 붙임.
	@Transactional(readOnly = true)
	public EstimatedTotalResult getEstimatedTotal(Long memberId) {
		try {
			ApplicantContext ctx = recommendationQueryService.resolveContext(memberId);
			Cache cache = this.cacheManager.getCache(CacheConfig.ESTIMATED_TOTAL_CACHE);
			if (cache == null) {
				return computeEstimatedTotal(ctx);
			}
			return cache.get(ctx, () -> computeEstimatedTotal(ctx));
		}
		catch (Cache.ValueRetrievalException e) {
			// 로더가 던진 예외는 이 타입으로 감싸여 나옴. 원인을 그대로 드러내 아래 catch가 평소처럼 분류하게 함.
			Throwable cause = e.getCause();
			if (cause instanceof CustomException custom) {
				throw custom;
			}
			throw new CustomException(EstimatedAmountErrorCode.ESTIMATED_AMOUNT_SERVER_ERROR, e);
		}
		catch (CustomException e) {
			throw e;
		}
		catch (RuntimeException e) {
			throw new CustomException(EstimatedAmountErrorCode.ESTIMATED_AMOUNT_SERVER_ERROR, e);
		}
	}

	// 캐시 미스일 때만 도는 실제 계산임(무거운 후보 조회가 여기 있음).
	private EstimatedTotalResult computeEstimatedTotal(ApplicantContext ctx) {
		List<EstimateCandidate> candidates = recommendationService.estimateCandidates(ctx.applicant(),
				ctx.receivedIds(), ctx.asOf(), POPULATION_LIMIT);
		return calculator.calculate(candidates);
	}

}
