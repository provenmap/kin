package com.provenmap.durableagents.sample;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * A support agent in a Spring Boot application. Ask it something:
 *
 * <pre>
 * curl -d "Where is order R-1042?" localhost:8080/support/customer-7
 * </pre>
 *
 * Stop the application, start it again, and the session "customer-7" still knows what was said.
 */
@SpringBootApplication
public class SupportApplication {

    public static void main(String[] args) {
        SpringApplication.run(SupportApplication.class, args);
    }
}
