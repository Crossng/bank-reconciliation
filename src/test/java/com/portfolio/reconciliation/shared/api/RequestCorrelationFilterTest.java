package com.portfolio.reconciliation.shared.api;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class RequestCorrelationFilterTest {

    private final RequestCorrelationFilter filter = new RequestCorrelationFilter();

    @Test
    void preservesValidUpstreamRequestIdAndClearsMdcAfterRequest() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/batches");
        request.addHeader(RequestCorrelationFilter.HEADER, "req-2026-abc_123");
        var response = new MockHttpServletResponse();

        String[] observedInChain = new String[1];
        FilterChain chain = (req, res) -> observedInChain[0] = MDC.get(RequestCorrelationFilter.MDC_KEY);

        filter.doFilter(request, response, chain);

        assertThat(observedInChain[0]).isEqualTo("req-2026-abc_123");
        assertThat(response.getHeader(RequestCorrelationFilter.HEADER)).isEqualTo("req-2026-abc_123");
        assertThat(MDC.get(RequestCorrelationFilter.MDC_KEY)).isNull();
    }

    @Test
    void replacesMissingOrUnsafeRequestIdWithGeneratedUuid() throws Exception {
        var request = new MockHttpServletRequest("GET", "/api/batches");
        request.addHeader(RequestCorrelationFilter.HEADER, "bad\nid with spaces");
        var response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, res) -> {});

        String assigned = response.getHeader(RequestCorrelationFilter.HEADER);
        assertThat(assigned).isNotBlank().isNotEqualTo("bad\nid with spaces");
        assertThat(assigned).matches("[0-9a-f-]{36}");
        assertThat(MDC.get(RequestCorrelationFilter.MDC_KEY)).isNull();
    }
}
