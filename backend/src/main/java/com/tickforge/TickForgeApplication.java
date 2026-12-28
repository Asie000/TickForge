package com.tickforge;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class TickForgeApplication {
    public static void main(String[] args) {
        SpringApplication.run(TickForgeApplication.class, args);
    }
}
