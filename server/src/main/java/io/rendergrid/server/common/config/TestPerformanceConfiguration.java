package io.rendergrid.server.common.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** B의 후보 정렬과 계측은 test 프로필에서만 허용한다. 운영 기본 경로는 유지한다. */
@Configuration
public class TestPerformanceConfiguration implements WebMvcConfigurer {
    public TestPerformanceConfiguration(SchedulingProperties schedulingProperties, Environment environment) {
        boolean receiveOrder = schedulingProperties.workerSelection() == SchedulingProperties.WorkerSelection.RECEIVE_ORDER;
        if ((receiveOrder || TestPerformanceEvents.enabled()) && !environment.acceptsProfiles(Profiles.of("test"))) {
            throw new IllegalArgumentException("성능 비교용 정렬과 계측에는 test 프로필이 필요합니다.");
        }
        if (receiveOrder && (schedulingProperties.assignmentMode() != SchedulingProperties.Mode.CENTRAL_LONG_POLL
                || !environment.getProperty("rendergrid.worker.test-long-poll-enabled", Boolean.class, false))) {
            throw new IllegalArgumentException("요청 순서 비교는 TEST 중앙 Long Polling에서만 사용할 수 있습니다.");
        }
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        if (!TestPerformanceEvents.enabled()) return;
        registry.addInterceptor(new HandlerInterceptor() {
            @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (request.getAttribute("rendergrid.test.started") == null) {
                    request.setAttribute("rendergrid.test.started", System.nanoTime());
                    TestPerformanceEvents.record("http_begin", "method", request.getMethod(), "path", request.getRequestURI());
                }
                return true;
            }
            @Override public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception failure) {
                TestPerformanceEvents.record("http_end", "method", request.getMethod(), "path", request.getRequestURI(),
                        "status", response.getStatus(), "durationNanos", System.nanoTime() - (long) request.getAttribute("rendergrid.test.started"));
            }
        });
    }
}
