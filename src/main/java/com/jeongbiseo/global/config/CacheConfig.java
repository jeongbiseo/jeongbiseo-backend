package com.jeongbiseo.global.config;

import java.time.Duration;
import java.util.List;

import com.github.benmanes.caffeine.cache.Caffeine;

import org.springframework.cache.CacheManager;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 애플리케이션 캐시 설정임(OPS-W001). 홈 진입 시 예상 총액 카드와 내역 두 엔드포인트가 같은 회원의 getEstimatedTotal을 각각 호출해
 * 후보 계산(select)이 중복 실행되는 것을 짧은 TTL 캐시로 1회로 합침. Caffeine을 백엔드로 쓰고 최종 결과 객체(최대 20건)만 담아 힙
 * 점유를 낮게 유지함(정렬 전 후보 리스트는 캐시하지 않음). 소비자(EstimatedAmountService)가 이 CacheManager를 직접 받아
 * 원자적 로더로 읽으므로 선언적 캐싱(@EnableCaching)은 두지 않음.
 */
@Configuration
public class CacheConfig {

	/** 예상 총액 결과 캐시 이름임. 카드·내역 컨트롤러가 공유하는 getEstimatedTotal 결과를 담음. */
	public static final String ESTIMATED_TOTAL_CACHE = "estimatedTotal";

	// TTL은 홈 1회 진입(수초) 안의 중복 호출을 합치는 데 충분한 60초로 둠. 재적재 반영 지연 상한이기도 함.
	// maximumSize는 60초 창에 살아있는 서로 다른 컨텍스트 수의 상한임. 회원 19명 규모라 200이면 남고, 엔트리는 결과
	// 객체(최대 20건)와 키(프로필 값 더하기 기수령 ID 집합)임. 키의 기수령 ID 개수에 상한이 없어 maximumSize가 힙
	// 바이트 상한은 아니므로, 앱 컨테이너가 640MiB인 환경(2026-07-22 힙 OOM 이력)에서는 넉넉히 잡지 않음.
	// setCaffeine을 먼저 부르고 이름을 등록함 — 순서가 반대면 이미 만들어진 캐시를 재생성해 저장·조회 인스턴스가 어긋남.
	// 이름을 등록해 두면 오타 난 캐시 이름이 조용히 새 캐시로 생기지 않음(getCache가 null을 주고 소비자가 캐시 없이 계산).
	@Bean
	public CacheManager cacheManager() {
		CaffeineCacheManager manager = new CaffeineCacheManager();
		manager.setCaffeine(Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(60)).maximumSize(200));
		manager.setCacheNames(List.of(ESTIMATED_TOTAL_CACHE));
		return manager;
	}

}
