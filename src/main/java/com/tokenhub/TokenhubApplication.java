package com.tokenhub;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.resilience.annotation.EnableResilientMethods;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@MapperScan("com.tokenhub.mapper")
@EnableResilientMethods   // 让 @Retryable 生效
@EnableScheduling         // 让 @Scheduled 生效
public class TokenhubApplication {

    public static void main(String[] args) {
        SpringApplication.run(TokenhubApplication.class, args);
    }

}
