package com.example.agency;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Before;
import org.junit.Test;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;

/**
 * AgencyCallGuard 의 핵심 보호 동작 검증.
 *
 * <p>주의: 실제 외부기관 호출은 없고 FakeExternalAgencyClient 로 시뮬레이션한다.
 */
public class AgencyCallGuardTest {

    private AgencyCallGuard guard;
    private FakeExternalAgencyClient client;

    @Before
    public void setUp() {
        guard = new AgencyCallGuard();
        client = new FakeExternalAgencyClient();
    }

    private Callable<AgencyResponse> callOf(final String agencyCode) {
        return new Callable<AgencyResponse>() {
            @Override
            public AgencyResponse call() throws Exception {
                return client.call(new AgencyRequest(agencyCode, "test"));
            }
        };
    }

    /** 1) 반복 실패 시 CircuitBreaker 가 OPEN 되는지 검증. */
    @Test
    public void repeatedFailures_shouldOpenCircuit() {
        final String code = "AGENCY_ERROR";
        for (int i = 0; i < 10 && guard.getState(code) != CircuitBreaker.State.OPEN; i++) {
            try {
                guard.execute(code, callOf(code));
            } catch (Exception ignored) {
                // ERROR 시나리오라 실패가 정상.
            }
        }
        assertEquals("반복 실패 후 회로가 OPEN 이어야 한다",
                CircuitBreaker.State.OPEN, guard.getState(code));
    }

    /** 2) OPEN 상태에서는 실제 FakeExternalAgencyClient 호출이 수행되지 않아야 한다. */
    @Test
    public void whenOpen_shouldNotInvokeActualCall() {
        final String code = "AGENCY_ERROR";
        // 먼저 OPEN 으로 만든다.
        for (int i = 0; i < 10 && guard.getState(code) != CircuitBreaker.State.OPEN; i++) {
            try {
                guard.execute(code, callOf(code));
            } catch (Exception ignored) {
            }
        }
        assertEquals(CircuitBreaker.State.OPEN, guard.getState(code));

        int before = client.getInvocationCount(code);

        boolean rejected = false;
        try {
            guard.execute(code, callOf(code));
        } catch (AgencyCallRejectedException e) {
            rejected = true;
        } catch (Exception e) {
            // 여기로 오면 안 된다(실제 호출이 실행되어 예외가 난 것).
        }

        int after = client.getInvocationCount(code);
        assertTrue("OPEN 상태에서는 AgencyCallRejectedException 으로 빠르게 거절되어야 한다", rejected);
        assertEquals("OPEN 상태에서는 실제 외부기관 호출이 일어나면 안 된다", before, after);
    }

    /** 3) Bulkhead maxConcurrentCalls(3) 초과 시 빠르게 거절되는지 검증. */
    @Test
    public void bulkhead_shouldRejectExcessConcurrentCalls() throws Exception {
        final String code = "AGENCY_BULKHEAD"; // 시나리오 키워드 없음 -> NORMAL, 단 latch 로 직접 블로킹
        final int concurrency = 6; // 한도 3을 초과

        final CountDownLatch release = new CountDownLatch(1); // 점유 중인 호출을 붙잡아 둔다
        final CountDownLatch started = new CountDownLatch(3); // 3개가 슬롯을 잡고 진입할 때까지
        final AtomicInteger rejected = new AtomicInteger(0);
        final AtomicInteger entered = new AtomicInteger(0);

        ExecutorService es = Executors.newFixedThreadPool(concurrency);
        for (int i = 0; i < concurrency; i++) {
            es.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        guard.execute(code, new Callable<AgencyResponse>() {
                            @Override
                            public AgencyResponse call() throws Exception {
                                entered.incrementAndGet();
                                started.countDown();
                                release.await(); // 슬롯을 점유한 채 대기
                                return AgencyResponse.ok("done");
                            }
                        });
                    } catch (AgencyCallRejectedException e) {
                        rejected.incrementAndGet();
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        // 3개가 슬롯을 점유했고, 나머지는 maxWaitDuration(100ms) 후 거절되어야 한다.
        started.await(2, TimeUnit.SECONDS);
        Thread.sleep(400L); // 거절이 확정될 시간

        assertTrue("동시 호출 한도(3)를 넘은 호출은 거절되어야 한다. rejected=" + rejected.get(),
                rejected.get() >= 1);
        assertEquals("동시에 슬롯을 점유한 호출은 정확히 maxConcurrentCalls(3) 이어야 한다",
                3, entered.get());

        // 정리
        release.countDown();
        es.shutdown();
        es.awaitTermination(5, TimeUnit.SECONDS);
    }

    /** 4) slow call 누적으로 CircuitBreaker 가 OPEN 되는지 검증. */
    @Test
    public void slowCalls_shouldOpenCircuit() {
        final String code = "AGENCY_SLOW";
        for (int i = 0; i < 10 && guard.getState(code) != CircuitBreaker.State.OPEN; i++) {
            try {
                guard.execute(code, callOf(code));
            } catch (Exception ignored) {
            }
        }
        assertEquals("slow call 누적 후 회로가 OPEN 이어야 한다",
                CircuitBreaker.State.OPEN, guard.getState(code));
    }
}
