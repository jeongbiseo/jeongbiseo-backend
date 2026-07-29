package com.jeongbiseo.domain.estimate.service;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.support.NoOpCacheManager;

import com.jeongbiseo.domain.common.enums.EmploymentStatus;
import com.jeongbiseo.domain.common.enums.IncomeBracket;
import com.jeongbiseo.domain.common.enums.PaymentType;
import com.jeongbiseo.domain.common.enums.TargetAudience;
import com.jeongbiseo.domain.estimate.EstimateCandidate;
import com.jeongbiseo.domain.estimate.EstimatedTotalResult;
import com.jeongbiseo.domain.recommendation.ApplicantProfile;
import com.jeongbiseo.domain.recommendation.service.RecommendationQueryService;
import com.jeongbiseo.domain.recommendation.service.RecommendationQueryService.ApplicantContext;
import com.jeongbiseo.domain.recommendation.service.RecommendationService;
import com.jeongbiseo.global.apiPayload.code.EstimatedAmountErrorCode;
import com.jeongbiseo.global.apiPayload.code.OnboardingErrorCode;
import com.jeongbiseo.global.apiPayload.exception.CustomException;
import com.jeongbiseo.global.config.CacheConfig;
import com.jeongbiseo.infra.client.common.dto.AmountKind;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
	void 같은컨텍스트면_회원이_달라도_결과를_공유한다() {
		EstimatedAmountService service = serviceWith(new CaffeineCacheManager(CacheConfig.ESTIMATED_TOTAL_CACHE));
		// 캐시 키에 회원 신원이 없다는 설계를 고정함. 후보 계산이 memberId를 받지 않고 컨텍스트 값에만 의존하므로 결과가 같음.
		given(this.recommendationQueryService.resolveContext(1L)).willReturn(CONTEXT);
		given(this.recommendationQueryService.resolveContext(2L)).willReturn(CONTEXT);

		service.getEstimatedTotal(1L);
		service.getEstimatedTotal(2L);

		verify(this.recommendationService, times(1)).estimateCandidates(any(), any(), any(), any());
	}

	// 카드·내역이 동시에 도착하는 홈 진입을 재현함. get·계산·put으로 쪼갠 구현은 둘 다 미스로 읽어 계산이 2회 일어나므로
	// 이 테스트가 그 회귀(캐시 스탬피드)를 막음. 로더 안에서 래치를 걸어 두 요청이 확실히 겹치게 함.
	@Test
	void 같은키_동시요청이면_후보계산은_한번만_실행된다() throws Exception {
		EstimatedAmountService service = serviceWith(new CaffeineCacheManager(CacheConfig.ESTIMATED_TOTAL_CACHE));
		CountDownLatch bothArrived = new CountDownLatch(2);
		AtomicBoolean bothEnteredLoader = new AtomicBoolean();
		given(this.recommendationService.estimateCandidates(any(), any(), any(), any())).willAnswer(invocation -> {
			bothArrived.countDown();
			// 상대 요청이 캐시를 읽을 시간을 줌. 겹치지 않으면 이 테스트가 스탬피드를 못 잡음.
			bothEnteredLoader.set(bothArrived.await(2, TimeUnit.SECONDS));
			return List.of(CANDIDATE);
		});

		// 두 요청이 실제로 겹치게 시작 배리어를 둠. 없으면 첫 로더의 대기가 끝난 뒤 두 번째가 스케줄돼도 통과해 테스트가
		// 흔들림(CodeRabbit 리뷰 반영).
		CountDownLatch bothSubmitted = new CountDownLatch(2);
		CountDownLatch startTogether = new CountDownLatch(1);
		Callable<EstimatedTotalResult> request = () -> {
			bothSubmitted.countDown();
			if (!startTogether.await(5, TimeUnit.SECONDS)) {
				throw new IllegalStateException("시작 배리어가 열리지 않음");
			}
			return service.getEstimatedTotal(1L);
		};

		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<?> first = pool.submit(request);
			Future<?> second = pool.submit(request);
			assertThat(bothSubmitted.await(5, TimeUnit.SECONDS)).isTrue();
			startTogether.countDown();
			first.get(5, TimeUnit.SECONDS);
			second.get(5, TimeUnit.SECONDS);
		}
		finally {
			pool.shutdownNow();
		}

		// 래치가 끝내 열리지 않았다는 것은 두 번째 요청이 로더에 들어오지 않고 첫 로더의 결과에 붙었다는 뜻임(single-flight).
		assertThat(bothEnteredLoader.get()).isFalse();
		verify(this.recommendationService, times(1)).estimateCandidates(any(), any(), any(), any());
	}

	@Test
	void 캐시가_없으면_캐시없이_계산해_결과를_돌려준다() {
		CacheManager noCache = mock(CacheManager.class);
		given(noCache.getCache(CacheConfig.ESTIMATED_TOTAL_CACHE)).willReturn(null);
		EstimatedAmountService service = serviceWith(noCache);

		// 캐시 이름이 등록되지 않았거나 오타면 getCache가 null을 줌. 그 경우에도 기능은 살아 있어야 함.
		assertThat(service.getEstimatedTotal(1L).totalCount()).isEqualTo(1);
		verify(this.recommendationService, times(1)).estimateCandidates(any(), any(), any(), any());
	}

	@Test
	void 로더가_CustomException을_던지면_그대로_전파한다() {
		EstimatedAmountService service = serviceWith(new CaffeineCacheManager(CacheConfig.ESTIMATED_TOTAL_CACHE));
		CustomException onboardingMissing = new CustomException(OnboardingErrorCode.ONBOARDING_NOT_FOUND);
		given(this.recommendationService.estimateCandidates(any(), any(), any(), any())).willThrow(onboardingMissing);

		// 캐시 로더가 감싸는 ValueRetrievalException에 묻히면 온보딩 미완료가 500으로 둔갑함.
		assertThatThrownBy(() -> service.getEstimatedTotal(1L)).isSameAs(onboardingMissing);
	}

	@Test
	void 로더가_예기치_못한_오류를_던지면_서버오류로_감싼다() {
		EstimatedAmountService service = serviceWith(new CaffeineCacheManager(CacheConfig.ESTIMATED_TOTAL_CACHE));
		given(this.recommendationService.estimateCandidates(any(), any(), any(), any()))
			.willThrow(new IllegalStateException("boom"));

		assertThatThrownBy(() -> service.getEstimatedTotal(1L)).isInstanceOf(CustomException.class)
			.extracting(e -> ((CustomException) e).getErrorCode())
			.isEqualTo(EstimatedAmountErrorCode.ESTIMATED_AMOUNT_SERVER_ERROR);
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
