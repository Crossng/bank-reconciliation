package com.portfolio.reconciliation.shared.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLTransientConnectionException;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

class ApiExceptionHandlerTest {

    @Test
    void connectionTimeoutInsideTransactionErrorReturnsRetryableResponse() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new SampleEndpoint())
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        mvc.perform(get("/batch"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATABASE_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value("Check the current status before retrying when the service is available."));
    }

    @Test
    void malformedDateParameterReturnsConsistentInvalidInputCode() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new SampleEndpoint())
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        mvc.perform(get("/date").param("value", "not-a-date"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
    }

    @RestController
    static class SampleEndpoint {

        @GetMapping("/batch")
        String batch() {
            throw new CannotCreateTransactionException("Cannot open transaction",
                    new SQLTransientConnectionException("Connection acquisition timed out"));
        }

        @GetMapping("/date")
        String date(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate value) {
            return value.toString();
        }
    }
}
