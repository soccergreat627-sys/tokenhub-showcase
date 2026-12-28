package com.tokenhub.mock;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * A fake model provider that speaks the OpenAI chat-completions protocol.
 * It exists so the gateway can be tested without spending money and with faults on demand.
 * Run: cd mock-upstream && ../mvnw spring-boot:run   (port 9001)
 */
@SpringBootApplication
public class MockUpstreamApplication {

    public static void main(String[] args) {
        SpringApplication.run(MockUpstreamApplication.class, args);
    }
}
