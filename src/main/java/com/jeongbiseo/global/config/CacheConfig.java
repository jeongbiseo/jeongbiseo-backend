package com.jeongbiseo.global.config;

import java.time.Duration;

import com.github.benmanes.caffeine.cache.Caffeine;

import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 애플리케이션 캐시 설정임(OPS-W001). 홈 진입 시 예상 총액 카드와 내역 두 엔드포인트가 같은 회원의 getEstimatedTotal을 각각 호출해
 * 후보 계산(select)이 중복 실행되는 것을 짧은 TTL 캐시로 1회로 합침. Caffeine을 백엔드로 쓰고 최종 결과 객체(최대 20건)만 담아 힙
 * 점유를 낮게 유지함(정렬 전 후보 리스트는 캐시하지 않음). 소비자(EstimatedAmountService)가 이 CacheManager로 직접
 * get·put하므로 선언적 캐싱(@EnableCaching)은 두지 않음.
 */
@Configuration
public class CacheConfig {

	/** 예상 총액 결과 캐시 이름임. 카드·내역 컨트롤러가 공유하는 getEstimatedTotal 결과를 담음. */
	public static final String ESTIMATED_TOTAL_CACHE = "estimatedTotal";

	// TTL은 홈 1회 진입(수초) 안의 중복 호출을 합치는 데 충분한 60초로 둠. 재적재 반영 지연 상한이기도 함.
	// maximumSize는 동시 활성 회원 상한 방어용임(엔트리당 결과 객체 최대 20건이라 메모리 부담이 작음).
	// 이름을 생성자에 주지 않고 dynamic 모드로 둠 — 이름을 주면 setCaffeine이 캐시를 재생성해 저장·조회 인스턴스가
	// 어긋나 캐시가 매번 미스가 됨(실측). dynamic 모드는 첫 요청 시 setCaffeine 스펙으로 캐시를 만들어 일관됨.
	@Bean
	public CacheManager cacheManager() {
		CaffeineCacheManager manager = new CaffeineCacheManager();
		manager.setCaffeine(Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(60)).maximumSize(500));
		return manager;
	}

}
