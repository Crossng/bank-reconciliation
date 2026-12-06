package com.portfolio.reconciliation.shared.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class ApiExceptionHandlerTest {

    @Test
    void connectionTimeoutInsideTransactionErrorReturnsRetryableResponse() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new UnavailableDatabase())
                .setControllerAdvice(new ApiExceptionHandler())
                .build();

        mvc.perform(get("/batch"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DATABASE_UNAVAILABLE"))
                .andExpect(jsonPath("$.detail").value("Check the current status before retrying when the service is available."));
    }

    @RestController
    static class UnavailableDatabase {

        @GetMapping("/batch")
        String batch() {
            throw new CannotCreateTransactionException("Cannot open transaction",
                    new SQLTransientConnectionException("Connection acquisition timed out"));
        }
    }
}
